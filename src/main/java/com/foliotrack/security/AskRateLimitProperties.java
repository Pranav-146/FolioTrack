package com.foliotrack.security;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

// foliotrack.ask-rate-limit.*: how many /api/me/ask requests one user may make per minute and per day
// (see AskRateLimiter), and how many distinct users each of its limiters may track at once (see RateLimiter)
@Validated
@ConfigurationProperties("foliotrack.ask-rate-limit")
public record AskRateLimitProperties(
        @Positive int perMinute,
        @Positive int perDay,
        @Positive int maxTrackedKeys) {
}
