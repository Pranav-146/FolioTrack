package com.foliotrack.security;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

// foliotrack.rate-limit.*: how many login/register attempts are allowed per window (see AuthRateLimiter)
@Validated
@ConfigurationProperties("foliotrack.rate-limit")
public record AuthRateLimitProperties(
        @NotNull Duration window,
        @Positive int loginPerIp,
        @Positive int loginPerEmail,
        @Positive int registerPerIp) {
}
