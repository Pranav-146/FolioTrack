package com.foliotrack.exception;

import java.time.Duration;

// Too many login or registration attempts from one client or for one email, or too many ask requests from one
// user. Becomes a 429 with Retry-After.
public class RateLimitExceededException extends RuntimeException {

    private final Duration retryAfter;

    public RateLimitExceededException(Duration retryAfter) {
        super("Too many attempts");
        this.retryAfter = retryAfter;
    }

    public Duration getRetryAfter() {
        return retryAfter;
    }
}
