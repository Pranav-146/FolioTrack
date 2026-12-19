package com.foliotrack.security;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.validation.ValidationAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

// Fail fast: a missing or weak JWT_SECRET must stop the application from starting, not surface on the first login.
// The context runner binds foliotrack.jwt.* exactly as the real app does, with validation on.
class JwtPropertiesTest {

    private static final String GOOD_SECRET = "a-test-secret-that-is-at-least-32-bytes";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
            .withUserConfiguration(Config.class)
            .withPropertyValues("foliotrack.jwt.ttl=30m", "foliotrack.jwt.issuer=foliotrack",
                    "foliotrack.jwt.audience=foliotrack-api");

    @Test
    void startsWithAStrongSecret() {
        runner.withPropertyValues("foliotrack.jwt.secret=" + GOOD_SECRET)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(JwtProperties.class).audience()).isEqualTo("foliotrack-api");
                });
    }

    @Test
    void refusesToStartWithoutASecret() {
        runner.run(context -> assertThat(context).hasFailed());
    }

    @Test
    void refusesToStartWithAShortSecretWithoutEchoingIt() {
        runner.withPropertyValues("foliotrack.jwt.secret=too-short")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .hasMessageContaining("at least 32 bytes")
                            .hasMessageNotContaining("too-short");
                });
    }

    @Test
    void refusesToStartWithoutAnAudience() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ValidationAutoConfiguration.class))
                .withUserConfiguration(Config.class)
                .withPropertyValues("foliotrack.jwt.secret=" + GOOD_SECRET, "foliotrack.jwt.ttl=30m",
                        "foliotrack.jwt.issuer=foliotrack")
                .run(context -> assertThat(context).hasFailed());
    }

    @Configuration
    @EnableConfigurationProperties(JwtProperties.class)
    static class Config {
    }
}
