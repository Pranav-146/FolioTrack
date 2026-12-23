package com.foliotrack.security;

import com.foliotrack.exception.AskCapacityExceededException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

// The global limits on /api/me/ask, shared by every user (AskRateLimiter has the per-user ones):
//  - at most maxConcurrent asks run at once. An ask holds a request thread and an LLM connection for up to the
//    deadline (two minutes by default), so without this a burst of asks from many accounts could tie up the
//    server's threads and the provider quota at once;
//  - at most globalPerDay asks start per 24 hours, so the provider bill and quota have a ceiling whatever the number
//    of accounts.
// Over either: 503 with Retry-After. Nothing waits in a queue: a waiting request would hold a thread just the same.
//
// AskService takes the permit only after the per-user limits and the user check have passed, so an ask refused per
// user costs nothing here. A permit is taken BEFORE the daily budget, and given back if the budget refuses, so an ask
// refused because the system is busy costs no budget either. The permit is released in a finally block (Permit is
// AutoCloseable): after an answer, an exception or a timeout alike.
//
// In memory and per instance, like the other limiters.
@Component
public class AskCapacity {

    // A running ask takes about a minute; there is no point telling a client to retry much sooner
    public static final Duration BUSY_RETRY_AFTER = Duration.ofSeconds(10);
    private static final String BUSY = "The AI assistant is busy; please try again shortly";
    private static final String BUDGET_USED = "The AI assistant's daily capacity is used up; please try again later";
    private static final String GLOBAL_KEY = "all";

    private final Semaphore running;
    private final RateLimiter perDay;

    public AskCapacity(AskLimitsProperties properties, Clock clock) {
        this.running = new Semaphore(properties.maxConcurrent());
        // One key for everyone, so one tracked entry
        this.perDay = new RateLimiter("ask-global-per-day", properties.globalPerDay(), Duration.ofDays(1), clock, 1);
    }

    /** A held slot; close it exactly once, whatever happens (a second close does nothing). */
    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Takes one slot and one unit of the daily budget.
     *
     * @throws AskCapacityExceededException if the system is busy or the daily budget is used up
     */
    public Permit acquire() {
        if (!running.tryAcquire()) {
            throw new AskCapacityExceededException(BUSY, BUSY_RETRY_AFTER);
        }
        Permit permit = release();
        try {
            perDay.tryAcquire(GLOBAL_KEY).ifPresent(wait -> {
                throw new AskCapacityExceededException(BUDGET_USED, wait);
            });
        } catch (RuntimeException e) {
            permit.close();
            throw e;
        }
        return permit;
    }

    // How many more asks could start right now (tests, and a future metric)
    public int availablePermits() {
        return running.availablePermits();
    }

    private Permit release() {
        AtomicBoolean released = new AtomicBoolean();
        return () -> {
            if (released.compareAndSet(false, true)) {
                running.release();
            }
        };
    }
}
