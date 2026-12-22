/*
 * SPDX LGPL-2.1-or-later
 * Copyright (C) 2026 The eXist-db Authors
 */
package org.exist.xquery.modules.openapi.cursor;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.exist.security.Subject;
import org.exist.storage.DBBroker;
import org.exist.util.Configuration;
import org.exist.xquery.ErrorCodes;
import org.exist.xquery.Expression;
import org.exist.xquery.XPathException;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Asks the database whether a user may submit an XQuery and have it executed.
 *
 * <p>Who may is configured for the whole database, with the {@code submission} attribute of
 * {@code <xquery>} in conf.xml, and answered by {@code org.exist.security.Submission}. The REST
 * server, the XML-RPC API and the WebSocket endpoint follow it, and so does this application: a
 * query which arrives here is submitted code like a query which arrives there.</p>
 *
 * <p>The class is looked up at run time. A database which does not have it cannot say who may
 * submit a query, and then nobody may: this application does not decide that on its own.</p>
 */
final class QuerySubmission {

    private static final Logger LOG = LogManager.getLogger(QuerySubmission.class);

    static final ErrorCodes.ErrorCode SUBMISSION_DENIED = new ErrorCodes.ErrorCode(
            CursorModule.qname("submission-denied"), "The user is not allowed to submit XQuery for execution");

    private static final String SUBMISSION_CLASS = "org.exist.security.Submission";

    private QuerySubmission() {
    }

    /**
     * The two methods of {@code org.exist.security.Submission} which are needed, or nothing if this
     * database does not have them.
     */
    private static final class Lookup {
        @Nullable static final MethodHandle XQUERY;
        @Nullable static final MethodHandle IS_ALLOWED;

        static {
            MethodHandle xquery = null;
            MethodHandle isAllowed = null;
            try {
                final Class<?> submission = Class.forName(SUBMISSION_CLASS);
                final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                xquery = lookup.findStatic(submission, "xquery", MethodType.methodType(submission, Configuration.class));
                isAllowed = lookup.findVirtual(submission, "isAllowed", MethodType.methodType(boolean.class, Subject.class));
            } catch (final ReflectiveOperationException | LinkageError e) {
                xquery = null;
                LOG.error("This version of eXist-db cannot say who may submit a query ({} is missing): "
                        + "no query will be executed. Update eXist-db.", SUBMISSION_CLASS, e);
            }
            XQUERY = xquery;
            IS_ALLOWED = isAllowed;
        }
    }

    /**
     * @return true if the database can say who may submit a query
     */
    static boolean isAvailable() {
        return Lookup.XQUERY != null && Lookup.IS_ALLOWED != null;
    }

    /**
     * @param broker the broker, whose current subject is the user who submits
     *
     * @return true if the database lets that user submit a query; false also if the database
     *     cannot say
     */
    static boolean isAllowed(final DBBroker broker) {
        if (!isAvailable()) {
            return false;
        }
        try {
            final Object setting = Lookup.XQUERY.invoke(broker.getConfiguration());
            return (boolean) Lookup.IS_ALLOWED.invoke(setting, broker.getCurrentSubject());
        } catch (final Exception | LinkageError e) {
            LOG.error("Could not ask the database who may submit a query: no query is executed", e);
            return false;
        } catch (final Throwable e) {
            // out of memory, stack overflow and the like are not an answer to who may submit
            throw sneak(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> RuntimeException sneak(final Throwable e) throws T {
        throw (T) e;
    }

    /**
     * @param expression the expression which is about to execute a submitted query
     * @param broker the broker, whose current subject is the user who submits
     *
     * @throws XPathException if the user may not submit a query
     */
    static void check(final Expression expression, final DBBroker broker) throws XPathException {
        if (!isAllowed(broker)) {
            final String user = broker.getCurrentSubject().getName();
            throw new XPathException(expression, SUBMISSION_DENIED,
                    "User '" + user + "' is not allowed to submit XQuery for execution");
        }
    }
}
