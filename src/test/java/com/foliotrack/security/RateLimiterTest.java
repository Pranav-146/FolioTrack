package com.foliotrack.security;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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

    // --- Phase U8: a strict maximum of tracked keys -------------------------------------------------------------

    // Full of ACTIVE entries: a new key is refused (fail closed) instead of growing the table or evicting someone
    @Test
    void aFullTableOfActiveKeysRefusesNewKeysUntilTheOldestExpires() {
        RateLimiter small = new RateLimiter(3, WINDOW, clock, 2);
        small.tryAcquire("a");
        clock.advance(Duration.ofSeconds(10));
        small.tryAcquire("b");
        clock.advance(Duration.ofSeconds(5));

        assertThat(small.tryAcquire("c")).contains(Duration.ofSeconds(45));
        assertThat(small.trackedKeys()).isEqualTo(2);
    }

    @Test
    void anExpiredEntryMakesRoomForANewKey() {
        RateLimiter small = new RateLimiter(3, WINDOW, clock, 2);
        small.tryAcquire("a");
        clock.advance(Duration.ofSeconds(10));
        small.tryAcquire("b");
        clock.advance(Duration.ofSeconds(50)); // a's window is over, b's is not

        assertThat(small.tryAcquire("c")).isEmpty();
        assertThat(small.trackedKeys()).isEqualTo(2);
        // b was not evicted: its attempts still count
        small.tryAcquire("b");
        small.tryAcquire("b");
        assertThat(small.tryAcquire("b")).contains(Duration.ofSeconds(10));
    }

    // Refusing a new key must not reset or change the limits of the keys already tracked
    @Test
    void keysAlreadyTrackedKeepTheirCountsWhileTheTableIsFull() {
        RateLimiter small = new RateLimiter(3, WINDOW, clock, 2);
        small.tryAcquire("a");
        small.tryAcquire("b");
        for (int i = 0; i < 100; i++) {
            assertThat(small.tryAcquire("new-" + i)).isPresent();
        }

        assertThat(small.tryAcquire("a")).isEmpty();
        assertThat(small.tryAcquire("a")).isEmpty();
        assertThat(small.tryAcquire("a")).contains(WINDOW);
        assertThat(small.tryAcquire("b")).isEmpty();
        assertThat(small.trackedKeys()).isEqualTo(2);
    }

    @Test
    void manyThreadsInsertingDistinctKeysNeverExceedTheMaximum() throws Exception {
        int max = 500;
        int threads = 32;
        int keysPerThread = 1_000;
        RateLimiter bounded = new RateLimiter(3, WINDOW, clock, max);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger largestSeen = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int thread = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < keysPerThread; i++) {
                        if (bounded.tryAcquire(thread + "-" + i).isEmpty()) {
                            accepted.incrementAndGet();
                        }
                        largestSeen.accumulateAndGet(bounded.trackedKeys(), Math::max);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(largestSeen.get()).isLessThanOrEqualTo(max);
        assertThat(bounded.trackedKeys()).isEqualTo(max);
        assertThat(accepted.get()).isEqualTo(max);
    }

    // Concurrent callers on a real, moving clock: every Retry-After stays positive and the table stays bounded.
    // (If a time read outside the lock were inserted after a later one, the oldest-first order would break.)
    @Test
    void underConcurrencyWithAMovingClockRetryAfterIsAlwaysPositive() throws Exception {
        TickingClock ticking = new TickingClock(START);
        RateLimiter bounded = new RateLimiter(2, Duration.ofMillis(200), ticking, 50);
        AtomicInteger nonPositive = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                int thread = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 2_000; i++) {
                        bounded.tryAcquire("k" + ((thread * 31 + i) % 120)).ifPresent(wait -> {
                            if (wait.isNegative() || wait.isZero()) {
                                nonPositive.incrementAndGet();
                            }
                        });
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(nonPositive.get()).isZero();
        assertThat(bounded.trackedKeys()).isLessThanOrEqualTo(50);
    }

    // A wall clock can step backwards (NTP). The limiter's time never does: a key first seen after the step is timed
    // from the latest reading, so windows stay in start order (oldest first) and a window is never shortened.
    @Test
    void aClockThatStepsBackwardsDoesNotMoveTheLimitersTimeBack() {
        RateLimiter small = new RateLimiter(3, WINDOW, clock, 10);
        small.tryAcquire("a");
        clock.advance(Duration.ofSeconds(-30));
        acquireOn(small, "b", 3); // counted from START, the latest reading, not from START - 30 s
        clock.advance(Duration.ofSeconds(75)); // START + 45 s

        assertThat(small.tryAcquire("b")).contains(Duration.ofSeconds(15));
    }

    private static void acquireOn(RateLimiter limiter, String key, int times) {
        for (int i = 0; i < times; i++) {
            assertThat(limiter.tryAcquire(key)).isEmpty();
        }
    }

    // Each reading is 1 ms after the previous one, whichever thread reads it
    private static final class TickingClock extends Clock {
        private final AtomicLong millis;

        TickingClock(Instant start) {
            this.millis = new AtomicLong(start.toEpochMilli());
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.incrementAndGet());
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private void acquire(String key, int times) {
        for (int i = 0; i < times; i++) {
            assertThat(limiter.tryAcquire(key)).isEmpty();
        }
    }
}
