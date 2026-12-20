package com.foliotrack.integration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

// One place that knows how a FolioTrack database is set up in tests: the image, the three logins, the role
// bootstrap script (the same file docker compose mounts) and the properties the app needs to use them.
// Passwords are random per JVM, never committed values.
final class FolioTrackDatabase {

    static final String IMAGE = "postgres:16-alpine";
    static final String DATABASE = "foliotrack";
    static final String MIGRATION_USER = "foliotrack_migration";
    static final String APP_USER = "foliotrack_app";
    static final String READONLY_USER = "foliotrack_readonly";
    static final String MIGRATION_PASSWORD = "mig-" + UUID.randomUUID();
    static final String APP_PASSWORD = "app-" + UUID.randomUUID();
    static final String READONLY_PASSWORD = "ro-" + UUID.randomUUID();
    static final String JWT_SECRET = "integration-test-jwt-secret-" + UUID.randomUUID();
    static final String ADMIN_EMAIL = "it-admin@foliotrack.test";
    static final String ADMIN_PASSWORD = "it-admin-password-123";

    static final String BOOTSTRAP_SCRIPT = "docker/initdb/10-foliotrack-roles.sh";
    private static final String SCRIPT_IN_CONTAINER = "/docker-entrypoint-initdb.d/10-foliotrack-roles.sh";

    private FolioTrackDatabase() {
    }

    // A fresh volume, exactly like `docker compose up` on an empty pgdata: the image runs the bootstrap script
    // from /docker-entrypoint-initdb.d as the superuser before the server accepts connections.
    static PostgreSQLContainer<?> freshWithRoleBootstrap() {
        return withRoleEnv(new PostgreSQLContainer<>(IMAGE)
                .withDatabaseName(DATABASE)
                .withUsername("it_superuser")
                .withPassword("su-" + UUID.randomUUID())
                .withCopyFileToContainer(MountableFile.forHostPath(BOOTSTRAP_SCRIPT, 0755), SCRIPT_IN_CONTAINER));
    }

    // The OLD setup: POSTGRES_USER=foliotrack is the bootstrap superuser and nothing else exists yet
    static PostgreSQLContainer<?> oldStyle() {
        return withRoleEnv(new PostgreSQLContainer<>(IMAGE)
                .withDatabaseName(DATABASE)
                .withUsername("foliotrack")
                .withPassword("su-" + UUID.randomUUID()));
    }

    // The compose file passes these to the db container; the script reads them
    private static PostgreSQLContainer<?> withRoleEnv(PostgreSQLContainer<?> container) {
        return container
                .withEnv("DB_MIGRATION_USER", MIGRATION_USER).withEnv("DB_MIGRATION_PASSWORD", MIGRATION_PASSWORD)
                .withEnv("DB_APP_USER", APP_USER).withEnv("DB_APP_PASSWORD", APP_PASSWORD)
                .withEnv("DB_READONLY_USER", READONLY_USER).withEnv("DB_READONLY_PASSWORD", READONLY_PASSWORD);
    }

    // The upgrade path for an existing volume: the documented `docker compose exec db sh <script>`
    static ExecResult runBootstrapScript(PostgreSQLContainer<?> container) throws IOException, InterruptedException {
        container.copyFileToContainer(MountableFile.forHostPath(BOOTSTRAP_SCRIPT, 0755), SCRIPT_IN_CONTAINER);
        return container.execInContainer("sh", SCRIPT_IN_CONTAINER);
    }

    // Everything the application needs to run against this container with the three separate logins.
    // Explicit values for every secret, so a developer's local .env (which the app also imports) can't leak in.
    static Map<String, String> applicationProperties(PostgreSQLContainer<?> container) {
        Map<String, String> properties = new HashMap<>();
        properties.put("spring.datasource.url", container.getJdbcUrl());
        properties.put("spring.datasource.username", APP_USER);
        properties.put("spring.datasource.password", APP_PASSWORD);
        properties.put("spring.flyway.user", MIGRATION_USER);
        properties.put("spring.flyway.password", MIGRATION_PASSWORD);
        properties.put("spring.flyway.placeholders.readonly_password", READONLY_PASSWORD);
        properties.put("spring.flyway.placeholders.app_user", APP_USER);
        properties.put("foliotrack.readonly-datasource.jdbc-url", container.getJdbcUrl());
        properties.put("foliotrack.readonly-datasource.username", READONLY_USER);
        properties.put("foliotrack.readonly-datasource.password", READONLY_PASSWORD);
        properties.put("foliotrack.jwt.secret", JWT_SECRET);
        properties.put("foliotrack.admin.email", ADMIN_EMAIL);
        properties.put("foliotrack.admin.password", ADMIN_PASSWORD);
        properties.put("foliotrack.llm.api-key", "");
        // Tests register many users from 127.0.0.1; the limiter itself is unit-tested
        properties.put("foliotrack.rate-limit.login-per-ip", "10000");
        properties.put("foliotrack.rate-limit.login-per-email", "10000");
        properties.put("foliotrack.rate-limit.register-per-ip", "10000");
        return properties;
    }

    static JdbcTemplate jdbc(PostgreSQLContainer<?> container, String user, String password) {
        return new JdbcTemplate(new DriverManagerDataSource(container.getJdbcUrl(), user, password));
    }

    static JdbcTemplate superuser(PostgreSQLContainer<?> container) {
        return jdbc(container, container.getUsername(), container.getPassword());
    }
}
