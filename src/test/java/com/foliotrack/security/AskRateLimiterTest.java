package com.foliotrack.security;

import com.foliotrack.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class AskRateLimiterTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-20T10:00:00Z"));
    // 3 asks per minute, 5 per day
    private final AskRateLimiter limiter = new AskRateLimiter(new AskRateLimitProperties(3, 5, 100), clock);

    @Test
    void allowsThePerMinuteBudgetThenAsksTheUserToWait() {
        for (int i = 0; i < 3; i++) {
            limiter.check(1L);
        }
        clock.advance(Duration.ofSeconds(20));

        RateLimitExceededException e = catchThrowableOfType(RateLimitExceededException.class, () -> limiter.check(1L));

        assertThat(e.getRetryAfter()).isEqualTo(Duration.ofSeconds(40));
    }

    @Test
    void theMinuteBudgetComesBackAfterTheWindow() {
        for (int i = 0; i < 3; i++) {
            limiter.check(1L);
        }
        clock.advance(Duration.ofMinutes(1));

        assertThatCode(() -> limiter.check(1L)).doesNotThrowAnyException();
    }

    // The daily cap holds even when every single minute stays under its own limit
    @Test
    void theDailyCapStopsSlowSteadyUse() {
        for (int i = 0; i < 5; i++) {
            limiter.check(1L);
            clock.advance(Duration.ofMinutes(10));
        }

        RateLimitExceededException e = catchThrowableOfType(RateLimitExceededException.class, () -> limiter.check(1L));

        // the day window started at the first ask, 50 minutes ago
        assertThat(e.getRetryAfter()).isEqualTo(Duration.ofHours(24).minusMinutes(50));
    }

    // Asks refused by the minute limit never reach the LLM, so they don't use up the daily budget
    @Test
    void asksRefusedByTheMinuteLimitDoNotCountAgainstTheDay() {
        for (int i = 0; i < 10; i++) {
            try {
                limiter.check(1L);
            } catch (RateLimitExceededException ignored) {
                // 3 allowed, 7 refused
            }
        }
        clock.advance(Duration.ofMinutes(1));

        assertThatCode(() -> limiter.check(1L)).doesNotThrowAnyException();
        assertThatCode(() -> limiter.check(1L)).doesNotThrowAnyException();
    }

    // Documented trade-off (README "Rate limits"): the per-day table counts users for 24 hours, so once it holds
    // maxTrackedKeys active users, a user who has not asked yet that day is refused until the oldest day window ends.
    // Users already tracked keep asking within their own budgets.
    @Test
    void aFullPerDayTableRefusesNewUsersForUpToADay() {
        AskRateLimiter small = new AskRateLimiter(new AskRateLimitProperties(3, 5, 2), clock);
        small.check(1L);
        small.check(2L);
        clock.advance(Duration.ofMinutes(2)); // the per-minute entries are over, the per-day ones are not

        RateLimitExceededException e = catchThrowableOfType(RateLimitExceededException.class, () -> small.check(3L));

        assertThat(e.getRetryAfter()).isEqualTo(Duration.ofHours(24).minusMinutes(2));
        assertThatCode(() -> small.check(1L)).doesNotThrowAnyException();
    }

    @Test
    void eachUserHasTheirOwnBudget() {
        for (int i = 0; i < 3; i++) {
            limiter.check(1L);
        }

        assertThatCode(() -> limiter.check(2L)).doesNotThrowAnyException();
    }
}
