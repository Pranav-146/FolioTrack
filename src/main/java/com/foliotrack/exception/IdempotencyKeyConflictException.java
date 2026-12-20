package com.foliotrack.exception;

// The Idempotency-Key was already used by this user for a DIFFERENT order (another symbol, side or quantity).
// Replaying it can't be right (it isn't the same request) and executing it can't be either (the key would then name
// two orders), so the request is refused: 422 from the global handler, with nothing changed.
public class IdempotencyKeyConflictException extends RuntimeException {

    public IdempotencyKeyConflictException() {
        super("Idempotency-Key has already been used for a different order request; use a new key for a new order");
    }
}
