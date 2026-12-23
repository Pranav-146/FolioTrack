package com.foliotrack.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The ask deadline must end before the reverse proxy gives up on the request, or nginx answers 504 while the app is
// still working (and still spending LLM quota) on an answer nobody will receive
class AskLimitsPropertiesTest {

    private static AskLimitsProperties limits(Duration deadline, Duration proxyReadTimeout) {
        return new AskLimitsProperties(4, 500, deadline, proxyReadTimeout);
    }

    @Test
    void theDefaultsAreValid() {
        assertThatCode(() -> limits(Duration.ofSeconds(120), Duration.ofSeconds(150))).doesNotThrowAnyException();
    }

    @Test
    void aDeadlineThatLeavesNoMarginBeforeTheProxyTimeoutIsRefusedAtStartup() {
        assertThatThrownBy(() -> limits(Duration.ofSeconds(141), Duration.ofSeconds(150)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ASK_DEADLINE_SECONDS")
                .hasMessageContaining("150");
        assertThatCode(() -> limits(Duration.ofSeconds(140), Duration.ofSeconds(150))).doesNotThrowAnyException();
    }

    @Test
    void aDeadlineTooShortForAnyAnswerIsRefused() {
        assertThatThrownBy(() -> limits(Duration.ofSeconds(9), Duration.ofSeconds(150)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void missingDurationsAreRefused() {
        assertThatThrownBy(() -> limits(null, Duration.ofSeconds(150))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limits(Duration.ofSeconds(120), null)).isInstanceOf(IllegalArgumentException.class);
    }

    // The app can't read nginx's configuration, so the proxy timeout it checks against is configured beside the
    // deadline. This keeps the two defaults in step: application.yml's default must be nginx's real value.
    @Test
    void theConfiguredProxyTimeoutDefaultMatchesNginx() throws IOException {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties properties = yaml.getObject();
        String configured = properties.getProperty("foliotrack.ask-limits.proxy-read-timeout");
        Matcher defaultValue = Pattern.compile("\\$\\{[A-Z_]+:(\\d+)}s").matcher(configured);
        assertThat(defaultValue.matches()).as(configured).isTrue();

        String nginx = Files.readString(Path.of("frontend", "nginx", "default.conf"), StandardCharsets.UTF_8);
        Matcher askLocation = Pattern.compile("location = /api/me/ask \\{[^}]*proxy_read_timeout (\\d+)s;")
                .matcher(nginx);
        assertThat(askLocation.find()).isTrue();

        assertThat(askLocation.group(1)).isEqualTo(defaultValue.group(1));
    }
}
