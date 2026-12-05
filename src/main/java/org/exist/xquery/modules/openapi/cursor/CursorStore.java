/*
 * SPDX LGPL-2.1-or-later
 * Copyright (C) 2026 The eXist-db Authors
 */
package org.exist.xquery.modules.openapi.cursor;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.exist.source.Source;
import org.exist.security.Subject;
import org.exist.storage.XQueryPool;
import org.exist.xquery.CompiledXQuery;
import org.exist.xquery.XQueryContext;
import org.exist.xquery.value.Sequence;

import javax.annotation.Nullable;
import java.util.concurrent.TimeUnit;

/**
 * Server-side cursor store for query results.
 *
 * <p>Holds live {@link Sequence} references in a Caffeine cache, allowing
 * clients to paginate through query results without re-executing the query
 * or serializing the entire result set upfront.</p>
 *
 * <p>The store is a singleton shared across all XQuery contexts within the
 * same eXist-db instance. It is configured at module initialization time
 * via {@link #configure(long, long, long)}.</p>
 *
 * <h3>Eviction policies</h3>
 * <ul>
 *   <li><b>Time-based</b>: cursors expire after a configurable period of
 *       inactivity ({@code cursor.expireAfterAccess}, default 5 minutes)</li>
 *   <li><b>Count-based</b>: at most N concurrent cursors
 *       ({@code cursor.maximumSize}, default 100, LRU eviction)</li>
 *   <li><b>Weight-based</b>: optional total memory budget across all cursors
 *       ({@code cursor.maximumWeight}, default unlimited). Each cursor's
 *       weight is estimated as {@code itemCount × 1024} bytes.</li>
 * </ul>
 *
 * <p>When a cursor is evicted (by any policy) or explicitly closed, its
 * eval context cleanup tasks are run to release broker resources.</p>
 */
public final class CursorStore {

    private static final Logger logger = LogManager.getLogger(CursorStore.class);

    /** Estimated memory per result item for weight calculation (1 KB). */
    private static final long ESTIMATED_BYTES_PER_ITEM = 1024;

    private static final long DEFAULT_MAXIMUM_SIZE = 100;
    private static final long DEFAULT_EXPIRE_AFTER_ACCESS_MS = 300_000; // 5 min

    private static final CursorStore INSTANCE = new CursorStore();

    private volatile Cache<String, CursorEntry> store;
    private volatile long configuredMaximumSize = -1;
    private volatile long configuredExpireAfterAccessMs = -1;
    private volatile long configuredMaximumWeight = -1;

    private CursorStore() {
        // Initialize with defaults; configure() may replace this later
        store = buildCache(DEFAULT_MAXIMUM_SIZE, DEFAULT_EXPIRE_AFTER_ACCESS_MS, 0);
    }

    public static CursorStore getInstance() {
        return INSTANCE;
    }

    /**
     * Configure the cursor store. Called from {@link CursorModule} constructor,
     * which fires every time the module is loaded into an XQuery context — i.e.
     * potentially once per request that imports {@code cursor:}. The configuration
     * is therefore idempotent: subsequent calls with the same parameters are
     * no-ops, preserving live cursors across requests. A call with new parameters
     * replaces the cache (and necessarily invalidates existing cursors); in
     * practice this only happens at deployment / module-parameter update time.
     *
     * @param maximumSize max concurrent cursors (0 = unlimited count)
     * @param expireAfterAccessMs inactivity timeout in milliseconds
     * @param maximumWeight max total estimated memory in bytes (0 = unlimited)
     */
    public static synchronized void configure(final long maximumSize, final long expireAfterAccessMs,
                                  final long maximumWeight) {
        if (maximumSize == INSTANCE.configuredMaximumSize
                && expireAfterAccessMs == INSTANCE.configuredExpireAfterAccessMs
                && maximumWeight == INSTANCE.configuredMaximumWeight) {
            // Same parameters as last call — preserve the existing cache and its live cursors
            return;
        }
        if (INSTANCE.configuredMaximumSize >= 0) {
            // Reconfiguration with new parameters — log to surface unexpected re-init
            logger.info("Cursor store reconfigured: was ({}, {}ms, {}); now ({}, {}ms, {}); existing cursors will be invalidated",
                    INSTANCE.configuredMaximumSize, INSTANCE.configuredExpireAfterAccessMs,
                    INSTANCE.configuredMaximumWeight, maximumSize, expireAfterAccessMs, maximumWeight);
        }
        INSTANCE.store.invalidateAll();
        INSTANCE.store = buildCache(maximumSize, expireAfterAccessMs, maximumWeight);
        INSTANCE.configuredMaximumSize = maximumSize;
        INSTANCE.configuredExpireAfterAccessMs = expireAfterAccessMs;
        INSTANCE.configuredMaximumWeight = maximumWeight;
    }

    private static Cache<String, CursorEntry> buildCache(final long maximumSize,
                                                          final long expireAfterAccessMs,
                                                          final long maximumWeight) {
        final Caffeine<Object, Object> builder = Caffeine.newBuilder()
                .expireAfterAccess(expireAfterAccessMs, TimeUnit.MILLISECONDS)
                .removalListener((key, value, cause) -> {
                    logger.debug("Cursor {} evicted ({})", key, cause);
                    if (value instanceof CursorEntry entry) {
                        if (entry.evalContext() != null) {
                            entry.evalContext().runCleanupTasks();
                        }
                        // Return the compiled query to the XQueryPool so the next
                        // request with the same expression can skip parse+compile.
                        // Held with the cursor (not returned at exec time) because
                        // the cursor's stored Sequence depends on the context
                        // staying unmutated until fetches complete.
                        if (entry.source() != null && entry.compiled() != null) {
                            final XQueryPool pool = entry.evalContext().getBroker()
                                    .getBrokerPool().getXQueryPool();
                            pool.returnCompiledXQuery(entry.source(), entry.compiled());
                        }
                    }
                });

        if (maximumWeight > 0) {
            // Weight-based eviction: each cursor's weight = itemCount * estimated bytes per item
            builder.maximumWeight(maximumWeight)
                    .weigher((key, value) -> {
                        if (value instanceof CursorEntry entry) {
                            return (int) Math.min(
                                    (long) entry.itemCount() * ESTIMATED_BYTES_PER_ITEM,
                                    Integer.MAX_VALUE);
                        }
                        return 1;
                    });
        } else if (maximumSize > 0) {
            builder.maximumSize(maximumSize);
        }

        return builder.build();
    }

    /**
     * Store a result sequence and return the cursor ID.
     * The evalContext is kept alive so that node references in the sequence
     * remain valid across fetch requests. When {@code source} and
     * {@code compiled} are non-null, the compiled query is returned to the
     * shared {@link XQueryPool} when the cursor is evicted or closed.
     * The cursor belongs to {@code owner}: only that user and members of the
     * dba group can fetch from it or close it.
     */
    public String put(final String cursorId, final Subject owner, final Sequence result, final int itemCount,
                      final XQueryContext evalContext,
                      @Nullable final Source source,
                      @Nullable final CompiledXQuery compiled) {
        store.put(cursorId, new CursorEntry(owner.getName(), result, itemCount, evalContext, source, compiled));
        logger.debug("Cursor {} stored ({} items)", cursorId, itemCount);
        return cursorId;
    }

    /**
     * Retrieve a cursor for a user: the one who created it, or a member of the dba group.
     *
     * @param cursorId the cursor ID
     * @param subject the user who asks for the cursor
     * @return the cursor entry; null if there is none, if it has expired, or if it is a cursor
     *     of somebody else, which is not told apart
     */
    @Nullable
    public CursorEntry get(final String cursorId, final Subject subject) {
        final CursorEntry entry = store.getIfPresent(cursorId);
        if (entry == null || !entry.isAccessibleBy(subject)) {
            if (entry != null) {
                logger.debug("Cursor {} of '{}' refused to '{}'", cursorId, entry.owner(), subject.getName());
            }
            return null;
        }
        return entry;
    }

    /**
     * Explicitly remove a cursor (client-initiated close).
     *
     * @param cursorId the cursor ID
     * @param subject the user who closes the cursor: the one who created it, or a member of the
     *     dba group
     * @return true if the cursor existed and was removed, false if not found or not of that user
     */
    public boolean remove(final String cursorId, final Subject subject) {
        final boolean existed = get(cursorId, subject) != null;
        if (!existed) {
            // nothing to close, or not for this user to close
            return false;
        }
        store.invalidate(cursorId);
        logger.debug("Cursor {} closed (found={})", cursorId, existed);
        return existed;
    }

    /**
     * A cached cursor entry holding the result sequence, metadata,
     * the eval context (kept alive so node references remain valid),
     * and — when pooling is in use — the source and compiled query so
     * the cursor's eviction can return the compiled query to the
     * {@link XQueryPool} for reuse by subsequent identical requests.
     */
    public record CursorEntry(String owner, Sequence result, int itemCount, XQueryContext evalContext,
                              @Nullable Source source, @Nullable CompiledXQuery compiled) {

        /**
         * @param subject a user
         * @return true if the cursor is of that user, or the user is a member of the dba group
         */
        public boolean isAccessibleBy(final Subject subject) {
            return subject.hasDbaRole() || owner.equals(subject.getName());
        }
    }
}
