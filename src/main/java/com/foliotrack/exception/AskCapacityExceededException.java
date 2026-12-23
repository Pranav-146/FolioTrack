package com.foliotrack.exception;

import java.time.Duration;

// /api/me/ask is at its global limit: too many asks are running right now, or the daily budget shared by all users
// is used up. Not the client's fault and not about this user, so 503 (not 429) with Retry-After.
public class AskCapacityExceededException extends RuntimeException {

    private final Duration retryAfter;

    public AskCapacityExceededException(String message, Duration retryAfter) {
        super(message);
        this.retryAfter = retryAfter;
    }

    public Duration getRetryAfter() {
        return retryAfter;
    }
}
