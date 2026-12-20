package com.foliotrack.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

// The Gemini timeouts come from LLM_CONNECT_TIMEOUT_SECONDS / LLM_READ_TIMEOUT_SECONDS through the real
// application.yml (ConfigDataApplicationContextInitializer loads it), so these tests cover the same placeholder and
// binding path the app uses. System properties stand in for env vars: Spring resolves ${...} from both the same way.
class LlmTimeoutPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Config.class);

    @Test
    void defaultsToFiveSecondsToConnectAndSixtyToRead() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            LlmTimeoutProperties timeouts = context.getBean(LlmTimeoutProperties.class);
            assertThat(timeouts.connectTimeout()).isEqualTo(Duration.ofSeconds(5));
            assertThat(timeouts.readTimeout()).isEqualTo(Duration.ofSeconds(60));
        });
    }

    @Test
    void bindsWholeSecondsFromTheEnvironment() {
        runner.withSystemProperties("LLM_CONNECT_TIMEOUT_SECONDS=3", "LLM_READ_TIMEOUT_SECONDS=90")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    LlmTimeoutProperties timeouts = context.getBean(LlmTimeoutProperties.class);
                    assertThat(timeouts.connectTimeout()).isEqualTo(Duration.ofSeconds(3));
                    assertThat(timeouts.readTimeout()).isEqualTo(Duration.ofSeconds(90));
                });
    }

    @Test
    void acceptsTheLargestAllowedReadTimeout() {
        runner.withSystemProperties("LLM_READ_TIMEOUT_SECONDS=120")
                .run(context -> assertThat(context.getBean(LlmTimeoutProperties.class).readTimeout())
                        .isEqualTo(Duration.ofSeconds(120)));
    }

    // Nonsense stops the app at startup, with a message that names the env var to fix
    @ParameterizedTest
    @CsvSource({
            "LLM_CONNECT_TIMEOUT_SECONDS, 0",
            "LLM_CONNECT_TIMEOUT_SECONDS, -5",
            "LLM_READ_TIMEOUT_SECONDS, 0",
            "LLM_READ_TIMEOUT_SECONDS, -1",
            "LLM_READ_TIMEOUT_SECONDS, 121",
            "LLM_READ_TIMEOUT_SECONDS, 3600"})
    void refusesToStartWithAnOutOfRangeTimeout(String variable, String value) {
        runner.withSystemProperties(variable + "=" + value)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining(variable).hasMessageContaining("got " + value + " s");
                });
    }

    // Not a whole number of seconds: the binder can't convert it, so startup fails too
    @ParameterizedTest
    @CsvSource({"LLM_READ_TIMEOUT_SECONDS, abc", "LLM_READ_TIMEOUT_SECONDS, 60s", "LLM_CONNECT_TIMEOUT_SECONDS, 1.5"})
    void refusesToStartWithAValueThatIsNotWholeSeconds(String variable, String value) {
        runner.withSystemProperties(variable + "=" + value)
                .run(context -> assertThat(context).hasFailed());
    }

    @Configuration
    @EnableConfigurationProperties(LlmTimeoutProperties.class)
    static class Config {
    }
}
