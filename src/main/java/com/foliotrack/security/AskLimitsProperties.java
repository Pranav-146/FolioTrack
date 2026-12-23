package com.foliotrack.security;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

// foliotrack.ask-limits.*: the limits on /api/me/ask shared by ALL users (the per-user ones are AskRateLimitProperties)
//  - max-concurrent: asks running at once. Each holds a request thread for up to the deadline.
//  - global-per-day: asks that may start in 24 hours, over all users (each costs up to two LLM calls).
//  - deadline: the most one ask may take, end to end: both LLM calls, their retries and the query.
//  - proxy-read-timeout: how long the reverse proxy waits for /api/me/ask (nginx's proxy_read_timeout). The app can't
//    read nginx's configuration, so the value is configured here and checked against the deadline at startup; a test
//    keeps its default equal to frontend/nginx/default.conf.
//
// Checked at STARTUP, like LlmTimeoutProperties, so a bad value stops the app instead of failing asks later.
@Validated
@ConfigurationProperties("foliotrack.ask-limits")
public record AskLimitsProperties(
        @Positive int maxConcurrent,
        @Positive int globalPerDay,
        Duration deadline,
        Duration proxyReadTimeout) {

    // An ask's two LLM calls took 23-42 s each in real use: below this nothing would ever be answered
    static final Duration MIN_DEADLINE = Duration.ofSeconds(10);
    // Time between nginx starting its timer and the deadline starting in AskService (connection, filters, auth),
    // and for writing the error response once the deadline has passed. Generous: a few seconds would do.
    static final Duration PROXY_MARGIN = Duration.ofSeconds(10);

    public AskLimitsProperties {
        if (deadline == null || proxyReadTimeout == null) {
            throw new IllegalArgumentException("ASK_DEADLINE_SECONDS and ASK_PROXY_READ_TIMEOUT_SECONDS must be set");
        }
        if (deadline.compareTo(MIN_DEADLINE) < 0) {
            throw new IllegalArgumentException("ASK_DEADLINE_SECONDS must be at least " + MIN_DEADLINE.toSeconds()
                    + " (got " + deadline.toSeconds() + ")");
        }
        if (deadline.plus(PROXY_MARGIN).compareTo(proxyReadTimeout) > 0) {
            throw new IllegalArgumentException("ASK_DEADLINE_SECONDS (" + deadline.toSeconds() + ") must be at least "
                    + PROXY_MARGIN.toSeconds() + " s below the proxy's read timeout (ASK_PROXY_READ_TIMEOUT_SECONDS, "
                    + proxyReadTimeout.toSeconds() + " s), or the proxy gives up before the app answers");
        }
    }
}
