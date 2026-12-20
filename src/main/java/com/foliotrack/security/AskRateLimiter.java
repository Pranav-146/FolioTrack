package com.foliotrack.security;

import com.foliotrack.exception.RateLimitExceededException;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

// Per-user budget for /api/me/ask. Every ask costs up to two LLM calls (money, and a provider quota shared by all
// users) and a database query, so one user, or one stolen token, must not be able to use it all up.
//
// Two budgets, and an ask must fit both: a per-minute one that stops bursts and scripts, and a per-day one that
// stops slow, steady use that stays under the minute limit. Both are fixed windows (see RateLimiter); the "day" is
// 24 hours from the user's first ask in it, not a calendar day.
//
// Keyed by the user id from the token, never by IP: the endpoint needs a login anyway, and IPs are shared (NAT)
// or cheap to rotate. In-memory and per instance (see RateLimiter): suitable for this single-instance app only.
@Component
public class AskRateLimiter {

    private final RateLimiter perMinute;
    private final RateLimiter perDay;

    public AskRateLimiter(AskRateLimitProperties properties, Clock clock) {
        this.perMinute = new RateLimiter(properties.perMinute(), Duration.ofMinutes(1), clock);
        this.perDay = new RateLimiter(properties.perDay(), Duration.ofDays(1), clock);
    }

    /**
     * Counts one ask for the user.
     *
     * @throws RateLimitExceededException with how long to wait, if either budget is used up
     */
    public void check(long userId) {
        String key = Long.toString(userId);
        // Minute first: an ask refused here never reaches the LLM, so it doesn't use up the daily budget
        perMinute.tryAcquire(key).ifPresent(wait -> {
            throw new RateLimitExceededException(wait);
        });
        perDay.tryAcquire(key).ifPresent(wait -> {
            throw new RateLimitExceededException(wait);
        });
    }
}
