package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

// The EXISTING-volume path. Rebuilds what the old setup left behind (POSTGRES_USER=foliotrack, a superuser, ran
// Flyway V1..V5 and the app; it owns everything; there is real data), runs the documented upgrade (the bootstrap
// script, as the superuser, twice to prove it is idempotent), then checks nothing was lost and the new role model
// holds, and finally boots the application with the new logins against the upgraded database.
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ExistingDatabaseUpgradeIT {

    private static final String[] DATA_TABLES = {"users", "instruments", "holdings", "orders", "transactions"};

    private static PostgreSQLContainer<?> db;
    private static List<Map<String, Object>> historyBefore;
    private static Map<String, String> dataBefore;
    private static Map<String, Long> maxIdsBefore;
    private static long oldUserId;

    @BeforeAll
    static void oldSetupWithDataThenUpgrade() throws Exception {
        db = FolioTrackDatabase.oldStyle();
        db.start();

        // Exactly what the old app did at startup: Flyway V1..V5 as the superuser. (The afterMigrate callback is
        // new in this phase, so the old setup never ran it.)
        Flyway.configure()
                .dataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword())
                .locations("classpath:db/migration")
                .placeholders(Map.of("readonly_password", FolioTrackDatabase.READONLY_PASSWORD))
                .target("5")
                .skipDefaultCallbacks(true)
                .load()
                .migrate();

        JdbcTemplate su = FolioTrackDatabase.superuser(db);
        oldUserId = su.queryForObject("""
                INSERT INTO users (name, email, cash_balance, password_hash, role)
                VALUES ('Old Timer', 'old-timer@example.com', 99317.50, '$2a$10$abcdefghijklmnopqrstuuWm2s1N3bE5ZQ7Yy0V2c4yQyQyQyQyQy', 'USER')
                RETURNING id""", Long.class);
        long aapl = su.queryForObject("SELECT id FROM instruments WHERE symbol = 'AAPL'", Long.class);
        su.update("INSERT INTO holdings (user_id, instrument_id, quantity, avg_cost) VALUES (?, ?, 3, 227.50)",
                oldUserId, aapl);
        long orderId = su.queryForObject("""
                INSERT INTO orders (user_id, instrument_id, side, quantity, price_at_execution, status)
                VALUES (?, ?, 'BUY', 3, 227.50, 'FILLED') RETURNING id""", Long.class, oldUserId, aapl);
        su.update("INSERT INTO orders (user_id, instrument_id, side, quantity, price_at_execution, status, rejection_reason) "
                + "VALUES (?, ?, 'SELL', 50, 227.50, 'REJECTED', 'Insufficient holdings')", oldUserId, aapl);
        su.update("INSERT INTO transactions (user_id, order_id, type, amount) VALUES (?, ?, 'BUY', 682.50)",
                oldUserId, orderId);

        // The old reality, so the test can't pass by accident: superuser-owned, no app/migration roles yet
        assertThat(su.queryForObject("SELECT pg_get_userbyid(relowner) FROM pg_class WHERE relname = 'users'",
                String.class)).isEqualTo("foliotrack");
        assertThat(su.queryForObject("SELECT count(*) FROM pg_roles WHERE rolname IN (?, ?)", Integer.class,
                FolioTrackDatabase.APP_USER, FolioTrackDatabase.MIGRATION_USER)).isZero();

        historyBefore = history(su);
        maxIdsBefore = maxIds(su);
        dataBefore = fingerprints(su);

        for (int run = 1; run <= 2; run++) {
            ExecResult result = FolioTrackDatabase.runBootstrapScript(db);
            assertThat(result.getExitCode()).as("run %d stderr: %s", run, result.getStderr()).isZero();
            assertThat(result.getStdout()).contains("FolioTrack roles ready");
            assertThat(result.getStderr()).doesNotContain("ERROR");
        }
    }

    @AfterAll
    static void stop() {
        db.stop();
    }

    @Test
    @Order(1)
    void dataIsIntact() {
        assertThat(fingerprints(FolioTrackDatabase.superuser(db))).isEqualTo(dataBefore);
    }

    @Test
    @Order(2)
    void flywayHistoryIsUnchanged() {
        assertThat(history(FolioTrackDatabase.superuser(db))).isEqualTo(historyBefore);
        assertThat(historyBefore).extracting(row -> row.get("installed_by")).containsOnly("foliotrack");
    }

    @Test
    @Order(3)
    void ownershipMovedToTheMigrationRole() {
        PrivilegeChecks.assertMigrationRoleOwnsTheSchema(db);
    }

    @Test
    @Order(4)
    void runtimeRoleIsLeastPrivilege() throws Exception {
        PrivilegeChecks.assertRuntimeRoleIsLeastPrivilege(db);
    }

    @Test
    @Order(5)
    void readOnlyRoleIsUnchanged() throws Exception {
        PrivilegeChecks.assertReadOnlyRoleUnchanged(db);
    }

    @Test
    @Order(6)
    void setConfigStaysRevoked() {
        PrivilegeChecks.assertSetConfigRevoked(db);
    }

    // The real application, with the three new logins, on the upgraded database: Flyway (as the migration role)
    // validates V1..V5 and applies V6.. on top (V7 reconstructs the old position's cost basis from its order history),
    // the runtime role serves requests, and the old data is still there, unchanged apart from the new columns.
    @Test
    @Order(7)
    void applicationBootsWithTheNewLoginsAndOldDataSurvives() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        HttpClient http = HttpClient.newHttpClient();
        try (ConfigurableApplicationContext app = ApplicationLauncher.start(FolioTrackDatabase.applicationProperties(db))) {
            String base = "http://localhost:" + ApplicationLauncher.port(app);

            assertThat(send(http, HttpRequest.newBuilder(URI.create(base + "/actuator/health")).build()).statusCode())
                    .isEqualTo(200);

            HttpResponse<String> registered = send(http, json(base + "/api/auth/register", null,
                    "{\"name\":\"New User\",\"email\":\"after-upgrade@example.com\",\"password\":\"correct-horse-battery\"}"));
            assertThat(registered.statusCode()).isEqualTo(201);
            String token = mapper.readTree(registered.body()).get("accessToken").asText();

            HttpResponse<String> order = send(http, json(base + "/api/me/orders", token,
                    "{\"symbol\":\"AAPL\",\"side\":\"BUY\",\"quantity\":2}", "upgrade-it-order-1"));
            assertThat(order.statusCode()).isEqualTo(201);
            assertThat(mapper.readTree(order.body()).get("status").asText()).isEqualTo("FILLED");

            JsonNode portfolio = mapper.readTree(send(http, HttpRequest.newBuilder(URI.create(base + "/api/me/portfolio"))
                    .header("Authorization", "Bearer " + token).build()).body());
            assertThat(portfolio.at("/holdings/0/symbol").asText()).isEqualTo("AAPL");
        }

        JdbcTemplate su = FolioTrackDatabase.superuser(db);
        // The old history is untouched (same rows, same checksums); the new migrations follow, run by the migration role
        List<Map<String, Object>> history = history(su);
        assertThat(history.subList(0, historyBefore.size())).isEqualTo(historyBefore);
        assertThat(history.subList(historyBefore.size(), history.size()))
                .extracting(row -> row.get("version"), row -> row.get("installed_by"), row -> row.get("success"))
                .containsExactly(
                        tuple("6", FolioTrackDatabase.MIGRATION_USER, true),
                        tuple("7", FolioTrackDatabase.MIGRATION_USER, true),
                        tuple("8", FolioTrackDatabase.MIGRATION_USER, true),
                        tuple("9", FolioTrackDatabase.MIGRATION_USER, true));
        // Every pre-existing value is unchanged, except the columns the new migrations add or re-derive
        assertThat(fingerprints(su)).isEqualTo(dataBefore);
        // Reconstructed from the old BUY 3 @ 227.50, not from the old avg_cost: basis 682.50, avg 227.5000
        assertThat(su.queryForMap("SELECT cost_basis, avg_cost FROM holdings WHERE user_id = ?", oldUserId))
                .containsEntry("cost_basis", new BigDecimal("682.50"))
                .containsEntry("avg_cost", new BigDecimal("227.5000"));
        assertThat(su.queryForObject("SELECT count(*) FROM orders WHERE user_id = ? AND realized_pnl IS NOT NULL",
                Integer.class, oldUserId)).isZero();
        // The upgraded database ends up with the same privileges as a fresh one, for the new objects too
        PrivilegeChecks.assertPhase2ObjectsKeepTheRoleModel(db);
        assertThat(su.queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Integer.class, oldUserId))
                .isEqualTo(2);
    }

    // ---------- helpers ----------

    private static List<Map<String, Object>> history(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT * FROM flyway_schema_history ORDER BY installed_rank");
    }

    private static Map<String, Long> maxIds(JdbcTemplate jdbc) {
        Map<String, Long> ids = new LinkedHashMap<>();
        for (String table : DATA_TABLES) {
            ids.put(table, jdbc.queryForObject("SELECT coalesce(max(id), 0) FROM " + table, Long.class));
        }
        return ids;
    }

    // md5 of every pre-upgrade row, column by column; rows created afterwards (id above the old max) are ignored.
    // Columns that V6.. add, or whose type V9 changes (avg_cost: 227.50 becomes 227.5000), are left out; the test
    // checks their values directly.
    private static Map<String, String> fingerprints(JdbcTemplate jdbc) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String table : DATA_TABLES) {
            result.put(table, jdbc.queryForObject("SELECT md5(coalesce(string_agg((to_jsonb(t) - ARRAY['avg_cost', "
                    + "'cost_basis', 'realized_pnl', 'idempotency_key', 'request_hash'])::text, '|' ORDER BY t.id), '')) "
                    + "FROM " + table + " t WHERE t.id <= ?", String.class, maxIdsBefore.get(table)));
        }
        return result;
    }

    private static HttpRequest json(String url, String token, String body) {
        return json(url, token, body, null);
    }

    private static HttpRequest json(String url, String token, String body, String idempotencyKey) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return request.build();
    }

    private static HttpResponse<String> send(HttpClient http, HttpRequest request) throws Exception {
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
