/*
 * SPDX LGPL-2.1-or-later
 * Copyright (C) 2026 The eXist-db Authors
 */
package org.exist.xquery.modules.openapi.cursor;

import org.exist.xquery.BasicFunction;
import org.exist.xquery.FunctionSignature;
import org.exist.xquery.XPathException;
import org.exist.xquery.XQueryContext;
import org.exist.xquery.value.BooleanValue;
import org.exist.xquery.value.Sequence;
import org.exist.xquery.value.Type;

import static org.exist.xquery.FunctionDSL.*;

/**
 * Tells whether the current user may submit an XQuery and have it executed, see
 * {@link QuerySubmission}.
 *
 * <p>For code which executes a submitted query by other means than {@code cursor:eval()}, and
 * for a client which wants to know before it offers to run one.</p>
 */
public class SubmissionAllowed extends BasicFunction {

    private static final String FS_SUBMISSION_ALLOWED_NAME = "submission-allowed";
    private static final String FS_SUBMISSION_ALLOWED_DESCRIPTION = """
            Tells whether the current user may submit an XQuery and have it executed. \
            That is configured for the whole database, with the submission attribute of <xquery> in conf.xml. \
            False also if the database cannot say, because it predates that setting.""";

    public static final FunctionSignature[] FS_SUBMISSION_ALLOWED = functionSignatures(
            CursorModule.qname(FS_SUBMISSION_ALLOWED_NAME),
            FS_SUBMISSION_ALLOWED_DESCRIPTION,
            returns(Type.BOOLEAN, "true if the current user may submit a query"),
            arities(
                    arity()
            )
    );

    public SubmissionAllowed(final XQueryContext context, final FunctionSignature signature) {
        super(context, signature);
    }

    @Override
    public Sequence eval(final Sequence[] args, final Sequence contextSequence) throws XPathException {
        return BooleanValue.valueOf(QuerySubmission.isAllowed(context.getBroker()));
    }
}
