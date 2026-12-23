package com.foliotrack.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

// foliotrack.llm.connect-timeout / read-timeout: how long GeminiLlmClient waits for one HTTP attempt.
// Set in whole seconds through LLM_CONNECT_TIMEOUT_SECONDS (default 5) and LLM_READ_TIMEOUT_SECONDS (default 60);
// application.yml turns them into Durations, so the defaults live there and nowhere else.
//
// Checked here, so a bad value stops the app at STARTUP instead of turning every ask into a 503:
//  - zero or negative would fail every call at once (or, for the JDK client, mean "no timeout" in some places);
//  - above 120 s one attempt alone could outlast the whole ask's deadline (ASK_DEADLINE_SECONDS, which bounds both
//    calls and their retries together; see AskLimitsProperties). Raising that ceiling is a deliberate decision, not
//    an env-var typo.
// No secret is involved, so the messages can show the rejected value.
@ConfigurationProperties("foliotrack.llm")
public record LlmTimeoutProperties(Duration connectTimeout, Duration readTimeout) {

    static final Duration MAX_READ_TIMEOUT = Duration.ofSeconds(120);

    public LlmTimeoutProperties {
        if (connectTimeout == null || connectTimeout.isNegative() || connectTimeout.isZero()) {
            throw new IllegalArgumentException("LLM_CONNECT_TIMEOUT_SECONDS must be a whole number of seconds above 0"
                    + " (got " + describe(connectTimeout) + ")");
        }
        if (readTimeout == null || readTimeout.isNegative() || readTimeout.isZero()
                || readTimeout.compareTo(MAX_READ_TIMEOUT) > 0) {
            throw new IllegalArgumentException("LLM_READ_TIMEOUT_SECONDS must be a whole number of seconds from 1 to "
                    + MAX_READ_TIMEOUT.toSeconds() + " (got " + describe(readTimeout) + ")");
        }
    }

    // "0 s" or "-5 s" reads better in a startup error than Duration's "PT0S"
    private static String describe(Duration value) {
        if (value == null) {
            return "nothing";
        }
        return value.toMillis() % 1000 == 0 ? value.toSeconds() + " s" : value.toMillis() + " ms";
    }
}
