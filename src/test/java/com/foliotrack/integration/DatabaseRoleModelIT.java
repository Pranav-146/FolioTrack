package com.foliotrack.integration;

import org.junit.jupiter.api.Test;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.foliotrack.integration.FolioTrackDatabase.APP_PASSWORD;
import static com.foliotrack.integration.FolioTrackDatabase.APP_USER;
import static com.foliotrack.integration.FolioTrackDatabase.MIGRATION_PASSWORD;
import static com.foliotrack.integration.FolioTrackDatabase.MIGRATION_USER;
import static com.foliotrack.integration.FolioTrackDatabase.READONLY_PASSWORD;
import static com.foliotrack.integration.FolioTrackDatabase.READONLY_USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The FRESH-volume path end to end: the container ran docker/initdb/10-foliotrack-roles.sh on first start, Flyway
// applied every migration as the migration role, and the application (already running for this class) uses the runtime
// role. This checks the resulting privilege model.
class DatabaseRoleModelIT extends AbstractPostgresIT {

    @Test
    void flywayRanEveryMigrationAsTheMigrationRole() {
        List<Map<String, Object>> history = superuser().queryForList(
                "SELECT version, installed_by, success FROM flyway_schema_history WHERE version IS NOT NULL "
                        + "ORDER BY installed_rank");

        assertThat(history).extracting(row -> row.get("version")).containsExactly("1", "2", "3", "4", "5", "6", "7", "8", "9");
        assertThat(history).allSatisfy(row -> {
            assertThat(row.get("installed_by")).isEqualTo(MIGRATION_USER);
            assertThat(row.get("success")).isEqualTo(true);
        });
    }

    @Test
    void migrationRoleOwnsTheSchema() {
        PrivilegeChecks.assertMigrationRoleOwnsTheSchema(POSTGRES);
    }

    @Test
    void runtimeRoleCanChangeDataButNotTheSchema() throws SQLException {
        PrivilegeChecks.assertRuntimeRoleIsLeastPrivilege(POSTGRES);
    }

    @Test
    void readOnlyRoleIsUnchanged() throws SQLException {
        PrivilegeChecks.assertReadOnlyRoleUnchanged(POSTGRES);
    }

    // V3's own REVOKE was a silent no-op here (it ran as the migration role); the bootstrap's REVOKE is what holds
    @Test
    void setConfigIsNotExecutableByTheAppOrReadOnlyRole() {
        PrivilegeChecks.assertSetConfigRevoked(POSTGRES);
    }

    @Test
    void phase2TablesViewsAndFunctionKeepTheRoleModel() throws SQLException {
        PrivilegeChecks.assertPhase2ObjectsKeepTheRoleModel(POSTGRES);
    }

    // V9 dropped and recreated v_my_holdings. Its user filter must work exactly as before: the read-only role sees
    // only the user named by app.user_id (set with SET LOCAL, as AskService does), and nothing when it is unset.
    @Test
    void recreatedHoldingsViewStillShowsOnlyTheSelectedUsersRows() throws SQLException {
        TestUser owner = registerUser();
        TestUser other = registerUser();
        String symbol = createInstrument("3.00");
        filled(placeOrder(owner, symbol, "BUY", 3));
        filled(placeOrder(other, symbol, "BUY", 1));

        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), READONLY_USER, READONLY_PASSWORD)) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                assertThat(rows(s, "SELECT symbol FROM v_my_holdings")).as("app.user_id unset").isZero();
                s.execute("SET LOCAL app.user_id = '" + owner.id() + "'");
                try (ResultSet rs = s.executeQuery("SELECT symbol, quantity, cost_basis, avg_cost FROM v_my_holdings")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("symbol")).isEqualTo(symbol);
                    assertThat(rs.getInt("quantity")).isEqualTo(3);
                    assertThat(rs.getBigDecimal("cost_basis")).isEqualByComparingTo("9.00");
                    assertThat(rs.getBigDecimal("avg_cost")).isEqualTo(new BigDecimal("3.0000"));
                    assertThat(rs.next()).as("only the owner's one holding").isFalse();
                }
            }
            c.rollback();
        }
    }

    private static int rows(Statement statement, String sql) throws SQLException {
        int count = 0;
        try (ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                count++;
            }
        }
        return count;
    }

    // ALTER DEFAULT PRIVILEGES: a table a future migration creates is usable by the app with no extra GRANT
    @Test
    void tablesTheMigrationRoleCreatesLaterAreUsableByTheApp() {
        JdbcTemplate migration = FolioTrackDatabase.jdbc(POSTGRES, MIGRATION_USER, MIGRATION_PASSWORD);
        JdbcTemplate app = FolioTrackDatabase.jdbc(POSTGRES, APP_USER, APP_PASSWORD);
        migration.execute("CREATE TABLE it_future_table (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, note TEXT)");
        try {
            app.update("INSERT INTO it_future_table (note) VALUES ('written by the runtime role')");
            assertThat(app.queryForObject("SELECT count(*) FROM it_future_table", Integer.class)).isEqualTo(1);
            // Spring wraps the SQLException; Postgres' own message is on the cause
            assertThatThrownBy(() -> app.execute("ALTER TABLE it_future_table ADD COLUMN x int"))
                    .hasRootCauseMessage("ERROR: must be owner of table it_future_table");
        } finally {
            migration.execute("DROP TABLE it_future_table");
        }
    }

    // ---------- the application refuses a login that could change the schema ----------

    @Test
    void appRefusesToStartWithTheMigrationLogin() {
        Map<String, String> properties = new HashMap<>(FolioTrackDatabase.applicationProperties(POSTGRES));
        properties.put("spring.datasource.username", MIGRATION_USER);
        properties.put("spring.datasource.password", MIGRATION_PASSWORD);

        assertThatThrownBy(() -> ApplicationLauncher.start(properties).close())
                .satisfies(e -> assertThat(NestedExceptionUtils.getMostSpecificCause(e).getMessage())
                        .contains("'" + MIGRATION_USER + "'")
                        .contains("has CREATEROLE")
                        .contains("can CREATE in schema public")
                        .contains("owns tables"));
    }

    @Test
    void appRefusesToStartWithTheSuperuserLogin() {
        Map<String, String> properties = new HashMap<>(FolioTrackDatabase.applicationProperties(POSTGRES));
        properties.put("spring.datasource.username", POSTGRES.getUsername());
        properties.put("spring.datasource.password", POSTGRES.getPassword());

        assertThatThrownBy(() -> ApplicationLauncher.start(properties).close())
                .satisfies(e -> assertThat(NestedExceptionUtils.getMostSpecificCause(e).getMessage())
                        .contains("is a superuser"));
    }
}
