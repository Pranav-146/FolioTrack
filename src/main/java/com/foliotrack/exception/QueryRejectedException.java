package com.foliotrack.exception;

// The ask feature's generated SQL was refused: by SqlValidator or ReadOnlyQueryExecutor before running, by the
// database while running, or because its result was too large to pass on. Mapped to 422 by the global handler.
//
// Two audiences, kept apart on purpose:
//  - the client gets one of three fixed, generic messages (getMessage). It never learns which rule fired, which
//    table or function was named, or what the database said, so a rejection can't be used to map the defences;
//  - the logs get the Reason code (getReason), which says exactly which rule fired, without the SQL itself.
public class QueryRejectedException extends RuntimeException {

    private static final String NOT_SAFE = "The generated query was not safe to run; try rephrasing the question";
    private static final String NOT_RUN = "The generated query could not be run; try rephrasing the question";
    private static final String TOO_LARGE = "The answer needs more data than allowed; try asking a narrower question";

    public enum Reason {
        // SqlValidator, before parsing
        EMPTY(NOT_SAFE),
        TOO_LONG(NOT_SAFE),
        DISALLOWED_CHARACTER(NOT_SAFE),
        COMMENT_OR_SEMICOLON(NOT_SAFE),
        TOO_DEEPLY_NESTED(NOT_SAFE),
        NOT_A_SELECT(NOT_SAFE),
        // SqlValidator, on the parsed query
        UNPARSEABLE(NOT_SAFE),
        DISALLOWED_CONSTRUCT(NOT_SAFE),
        DISALLOWED_FUNCTION(NOT_SAFE),
        DISALLOWED_SOURCE(NOT_SAFE),
        DISALLOWED_IDENTIFIER(NOT_SAFE),
        TOO_COMPLEX(NOT_SAFE),
        // ReadOnlyQueryExecutor's own guard, independent of the validator
        STACKED_STATEMENT(NOT_SAFE),
        // The database refused or failed the query (logged by SQLSTATE only)
        DATABASE_ERROR(NOT_RUN),
        // AskService: even one row is over the result size cap
        RESULT_TOO_LARGE(TOO_LARGE);

        private final String clientMessage;

        Reason(String clientMessage) {
            this.clientMessage = clientMessage;
        }
    }

    private final Reason reason;

    public QueryRejectedException(Reason reason) {
        super(reason.clientMessage);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
