package com.foliotrack.security;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

// Fixed-window limiter driven by a MutableClock: every case is exact, nothing sleeps
class RateLimiterTest {

    private static final Instant START = Instant.parse("2026-12-19T10:00:00Z");
    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final MutableClock clock = new MutableClock(START);
    private final RateLimiter limiter = new RateLimiter(3, WINDOW, clock);

    @Test
    void allowsUpToTheLimitWithinOneWindow() {
        assertThat(limiter.tryAcquire("k")).isEmpty();
        assertThat(limiter.tryAcquire("k")).isEmpty();
        assertThat(limiter.tryAcquire("k")).isEmpty();
    }

    @Test
    void rejectsTheNextAttemptAndSaysWhenTheWindowEnds() {
        acquire("k", 3);
        clock.advance(Duration.ofSeconds(20));

        assertThat(limiter.tryAcquire("k")).contains(Duration.ofSeconds(40));
    }

    // Rejected attempts don't push the window out: retrying in a loop can't lock a user out forever
    @Test
    void rejectedAttemptsDoNotExtendTheWindow() {
        acquire("k", 3);
        clock.advance(Duration.ofSeconds(30));
        limiter.tryAcquire("k");
        limiter.tryAcquire("k");

        assertThat(limiter.tryAcquire("k")).contains(Duration.ofSeconds(30));
    }

    @Test
    void aNewWindowStartsOnceTheOldOneHasPassed() {
        acquire("k", 3);
        clock.advance(WINDOW);

        assertThat(limiter.tryAcquire("k")).isEmpty();
    }

    @Test
    void keysAreCountedSeparately() {
        acquire("a", 3);

        assertThat(limiter.tryAcquire("a")).isPresent();
        assertThat(limiter.tryAcquire("b")).isEmpty();
    }

    // The map would otherwise grow by one entry per distinct key forever (e.g. a stream of random emails)
    @Test
    void expiredKeysAreEvictedOnceTheMapIsFull() {
        RateLimiter small = new RateLimiter(3, WINDOW, clock, 2);
        small.tryAcquire("a");
        small.tryAcquire("b");
        clock.advance(WINDOW);

        small.tryAcquire("c");

        assertThat(small.trackedKeys()).isEqualTo(1);
    }

    private void acquire(String key, int times) {
        for (int i = 0; i < times; i++) {
            assertThat(limiter.tryAcquire(key)).isEmpty();
        }
    }
}
