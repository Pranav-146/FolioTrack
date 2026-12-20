package com.foliotrack.exception;

// A request whose parameters are individually valid but don't make sense together (e.g. a history window whose
// "from" is not before its "to"). Mapped to 400 by the global exception handler; the message is client-safe.
public class InvalidRequestException extends RuntimeException {

    public InvalidRequestException(String message) {
        super(message);
    }
}
