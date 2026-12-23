package com.foliotrack.service;

import com.foliotrack.security.AskCapacity;
import com.foliotrack.security.AskLimitsProperties;

import java.time.Clock;
import java.time.Duration;

// Global ask limits that never get in the way, for tests about something else (AskLimitsTest tests the limits)
final class AskTestLimits {

    static final AskLimitsProperties LIMITS =
            new AskLimitsProperties(1_000, 1_000_000, Duration.ofSeconds(120), Duration.ofSeconds(150));

    private AskTestLimits() {
    }

    static AskCapacity capacity() {
        return new AskCapacity(LIMITS, Clock.systemUTC());
    }
}
