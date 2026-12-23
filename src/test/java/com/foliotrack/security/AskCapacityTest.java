package com.foliotrack.security;

import com.foliotrack.exception.AskCapacityExceededException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

// The global limits on /api/me/ask: how many run at once, and how many may start per day, over all users
class AskCapacityTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-23T10:00:00Z"));

    private AskCapacity capacity(int maxConcurrent, int globalPerDay) {
        return new AskCapacity(new AskLimitsProperties(maxConcurrent, globalPerDay, Duration.ofSeconds(120),
                Duration.ofSeconds(150)), clock);
    }

    @Test
    void refusesAnAskBeyondTheConcurrencyLimitWithARetryAfter() {
        AskCapacity capacity = capacity(2, 100);
        AskCapacity.Permit first = capacity.acquire();
        AskCapacity.Permit second = capacity.acquire();

        AskCapacityExceededException e = catchThrowableOfType(AskCapacityExceededException.class, capacity::acquire);

        assertThat(e.getRetryAfter()).isEqualTo(AskCapacity.BUSY_RETRY_AFTER);
        first.close();
        second.close();
    }

    @Test
    void aReleasedPermitCanBeUsedAgain() {
        AskCapacity capacity = capacity(1, 100);
        capacity.acquire().close();

        assertThatCode(() -> capacity.acquire().close()).doesNotThrowAnyException();
        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    // Closing twice (e.g. a finally after an explicit close) must not hand out an extra permit
    @Test
    void closingAPermitTwiceReleasesItOnce() {
        AskCapacity capacity = capacity(1, 100);
        AskCapacity.Permit permit = capacity.acquire();
        permit.close();
        permit.close();

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void theDailyBudgetIsSharedByEveryoneAndSaysWhenItComesBack() {
        AskCapacity capacity = capacity(4, 2);
        capacity.acquire().close();
        clock.advance(Duration.ofHours(1));
        capacity.acquire().close();

        AskCapacityExceededException e = catchThrowableOfType(AskCapacityExceededException.class, capacity::acquire);

        assertThat(e.getRetryAfter()).isEqualTo(Duration.ofHours(23));
        clock.advance(Duration.ofHours(23));
        assertThatCode(() -> capacity.acquire().close()).doesNotThrowAnyException();
    }

    // A refusal by the budget gives back the concurrency permit it took
    @Test
    void anAskRefusedByTheBudgetHoldsNoPermit() {
        AskCapacity capacity = capacity(1, 1);
        capacity.acquire().close();

        catchThrowableOfType(AskCapacityExceededException.class, capacity::acquire);

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    // An ask refused because the system is busy did not start, so it costs no budget
    @Test
    void anAskRefusedBecauseBusyCostsNoBudget() {
        AskCapacity capacity = capacity(1, 2);
        AskCapacity.Permit held = capacity.acquire();
        for (int i = 0; i < 10; i++) {
            catchThrowableOfType(AskCapacityExceededException.class, capacity::acquire);
        }
        held.close();

        assertThatCode(() -> capacity.acquire().close()).doesNotThrowAnyException();
    }

    @Test
    void manyThreadsNeverHoldMorePermitsThanTheLimit() throws Exception {
        AskCapacity capacity = capacity(3, 1_000_000);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger mostInside = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 500; i++) {
                        try (AskCapacity.Permit ignored = capacity.acquire()) {
                            mostInside.accumulateAndGet(inside.incrementAndGet(), Math::max);
                            Thread.onSpinWait();
                            inside.decrementAndGet();
                        } catch (AskCapacityExceededException busy) {
                            // refused: fine, it never got in
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(mostInside.get()).isLessThanOrEqualTo(3);
        assertThat(capacity.availablePermits()).isEqualTo(3);
    }
}
