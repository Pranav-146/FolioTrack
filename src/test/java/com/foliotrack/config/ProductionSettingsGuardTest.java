package com.foliotrack.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// Placeholder secrets are refused only in explicit production mode (FOLIOTRACK_PRODUCTION=true), so that
// `cp .env.example .env`, the one-command compose stack and the CI smoke test keep working as they are
class ProductionSettingsGuardTest {

    private static final String REAL_JWT = "q3J9x0Vb1cR7mT2pL8wZ4nK6hF5sD0aG";
    private static final String REAL = "a-real-generated-password-7Hq2";

    private static ProductionSettingsGuard guard(boolean production, String jwt, String admin, String app,
                                                 String migration, String readonly) {
        return new ProductionSettingsGuard(production, jwt, admin, app, migration, readonly);
    }

    @Test
    void outsideProductionModeTheExampleValuesAreAccepted() throws IOException {
        Map<String, String> example = envExample();

        assertThatCode(() -> guard(false, example.get("JWT_SECRET"), example.get("ADMIN_PASSWORD"),
                example.get("DB_APP_PASSWORD"), example.get("DB_MIGRATION_PASSWORD"),
                example.get("DB_READONLY_PASSWORD"))).doesNotThrowAnyException();
    }

    @Test
    void inProductionModeEveryExampleValueIsRefusedByNameNeverByValue() throws IOException {
        Map<String, String> example = envExample();

        assertThatThrownBy(() -> guard(true, example.get("JWT_SECRET"), example.get("ADMIN_PASSWORD"),
                example.get("DB_APP_PASSWORD"), example.get("DB_MIGRATION_PASSWORD"),
                example.get("DB_READONLY_PASSWORD")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET")
                .hasMessageContaining("ADMIN_PASSWORD")
                .hasMessageContaining("DB_APP_PASSWORD")
                .hasMessageContaining("DB_MIGRATION_PASSWORD")
                .hasMessageContaining("DB_READONLY_PASSWORD")
                .hasMessageNotContaining(example.get("JWT_SECRET"))
                .hasMessageNotContaining(example.get("DB_APP_PASSWORD"));
    }

    @Test
    void inProductionModeRealValuesAreAccepted() {
        assertThatCode(() -> guard(true, REAL_JWT, REAL, REAL + "1", REAL + "2", REAL + "3"))
                .doesNotThrowAnyException();
    }

    @Test
    void inProductionModeOnePlaceholderIsEnoughToRefuse() {
        assertThatThrownBy(() -> guard(true, REAL_JWT, REAL, REAL, "change-me-migration", REAL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DB_MIGRATION_PASSWORD")
                .hasMessageNotContaining("JWT_SECRET");
    }

    // Any value built on the example's "change-me" stem, whatever the case or suffix
    @ParameterizedTest
    @ValueSource(strings = {"change-me", "CHANGE-ME", "Change-Me-2027", "my-change-me-password", " change-me "})
    void variationsOfThePlaceholderAreRefused(String value) {
        assertThat(PlaceholderSecrets.isPlaceholder(value)).isTrue();
    }

    // No admin configured is a valid choice (and empty values are not placeholders)
    @Test
    void anUnsetAdminPasswordIsNotAPlaceholder() {
        assertThatCode(() -> guard(true, REAL_JWT, "", REAL, REAL, REAL)).doesNotThrowAnyException();
    }

    // Every secret in .env.example is in the list, so a new example value can't slip past the guard
    @Test
    void everySecretInEnvExampleIsAKnownPlaceholder() throws IOException {
        envExample().forEach((key, value) -> {
            if ((key.endsWith("PASSWORD") || key.endsWith("SECRET")) && !value.isEmpty()) {
                assertThat(PlaceholderSecrets.KNOWN).as(key).contains(value);
            }
        });
    }

    // The database container checks the same values with a shell script: keep the two lists equal
    @Test
    void theDatabaseCheckScriptKnowsTheSamePlaceholders() throws IOException {
        String script = Files.readString(Path.of("docker", "initdb", "05-foliotrack-production-check.sh"),
                StandardCharsets.UTF_8);

        for (String placeholder : PlaceholderSecrets.KNOWN) {
            assertThat(script).as(placeholder).contains("'" + placeholder + "'");
        }
    }

    private static Map<String, String> envExample() throws IOException {
        Map<String, String> values = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of(".env.example"), StandardCharsets.UTF_8)) {
            if (!line.startsWith("#") && line.contains("=")) {
                values.put(line.substring(0, line.indexOf('=')).trim(), line.substring(line.indexOf('=') + 1).trim());
            }
        }
        return values;
    }
}
