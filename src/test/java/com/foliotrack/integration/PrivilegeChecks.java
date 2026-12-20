package com.foliotrack.integration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static com.foliotrack.integration.FolioTrackDatabase.APP_PASSWORD;
import static com.foliotrack.integration.FolioTrackDatabase.APP_USER;
import static com.foliotrack.integration.FolioTrackDatabase.MIGRATION_USER;
import static com.foliotrack.integration.FolioTrackDatabase.READONLY_PASSWORD;
import static com.foliotrack.integration.FolioTrackDatabase.READONLY_USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The privilege model, asserted by DOING things as each login and checking what Postgres allows, not by reading
// catalog flags alone. Used for both paths (fresh volume and upgraded old volume), which must end up identical.
final class PrivilegeChecks {

    // SQLSTATEs: insufficient_privilege, read_only_sql_transaction
    private static final String DENIED = "42501";
    private static final String READ_ONLY = "25006";

    private PrivilegeChecks() {
    }

    // The runtime login: full DML on the app tables, nothing that changes the schema, no access to Flyway history
    static void assertRuntimeRoleIsLeastPrivilege(PostgreSQLContainer<?> db) throws SQLException {
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), APP_USER, APP_PASSWORD)) {
            // DML works (rolled back, so it leaves nothing behind); the insert also needs USAGE on the identity sequence
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("INSERT INTO instruments (symbol, name, current_price) VALUES ('ZZPROBE', 'Probe', 1.00)");
                s.execute("UPDATE instruments SET current_price = 2.00 WHERE symbol = 'ZZPROBE'");
                s.execute("SELECT id FROM users ORDER BY id LIMIT 1 FOR UPDATE");
                s.execute("DELETE FROM instruments WHERE symbol = 'ZZPROBE'");
            }
            c.rollback();
            c.setAutoCommit(true);

            assertDenied(c, "CREATE TABLE it_probe (id int)", DENIED);
            assertDenied(c, "ALTER TABLE users ADD COLUMN it_probe int", DENIED);
            assertDenied(c, "DROP TABLE holdings", DENIED);
            assertDenied(c, "TRUNCATE orders", DENIED);
            assertDenied(c, "CREATE INDEX it_probe_idx ON users (name)", DENIED);
            assertDenied(c, "DROP VIEW v_my_holdings", DENIED);
            assertDenied(c, "CREATE ROLE it_probe_role", DENIED);
            assertDenied(c, "SELECT count(*) FROM flyway_schema_history", DENIED);
            assertDenied(c, "DELETE FROM flyway_schema_history", DENIED);
            assertDenied(c, "SELECT set_config('app.user_id', '1', false)", DENIED);
        }
        Map<String, Object> attrs = roleAttributes(db, APP_USER);
        assertThat(attrs).containsEntry("rolsuper", false).containsEntry("rolcreaterole", false)
                .containsEntry("rolcreatedb", false).containsEntry("rolbypassrls", false);
    }

    // The ask feature's login: SELECT on the four views and nothing else. Its read-only default is only a second
    // layer: even after switching it off, privileges stop every write.
    static void assertReadOnlyRoleUnchanged(PostgreSQLContainer<?> db) throws SQLException {
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), READONLY_USER, READONLY_PASSWORD);
             Statement s = c.createStatement()) {
            s.execute("SELECT count(*) FROM v_my_account");
            s.execute("SELECT count(*) FROM v_my_holdings");
            s.execute("SELECT count(*) FROM v_my_orders");
            s.execute("SELECT count(*) FROM v_my_transactions");

            assertDenied(c, "SELECT * FROM users", DENIED);
            assertDenied(c, "SELECT * FROM orders", DENIED);
            assertDenied(c, "INSERT INTO instruments (symbol, name, current_price) VALUES ('ZZ', 'x', 1)", READ_ONLY, DENIED);
            assertDenied(c, "SELECT set_config('app.user_id', '1', false)", DENIED);

            s.execute("SET default_transaction_read_only = off");
            assertDenied(c, "UPDATE users SET cash_balance = 0", DENIED);
            assertDenied(c, "INSERT INTO instruments (symbol, name, current_price) VALUES ('ZZ', 'x', 1)", DENIED);
            assertDenied(c, "CREATE TABLE it_probe (id int)", DENIED);
        }
        JdbcTemplate su = FolioTrackDatabase.superuser(db);
        assertThat(su.queryForObject(
                "SELECT array_to_string(setconfig, ',') FROM pg_db_role_setting s JOIN pg_roles r ON r.oid = s.setrole "
                        + "WHERE r.rolname = ?", String.class, READONLY_USER))
                .contains("default_transaction_read_only=on").contains("statement_timeout=5s");
        assertThat(roleAttributes(db, READONLY_USER)).containsEntry("rolsuper", false)
                .containsEntry("rolcreaterole", false);
    }

    // Every table, view and sequence in public belongs to the migration role; it alone can change the schema
    static void assertMigrationRoleOwnsTheSchema(PostgreSQLContainer<?> db) {
        JdbcTemplate su = FolioTrackDatabase.superuser(db);
        List<String> notOwned = su.queryForList("""
                SELECT c.relname || ' (' || pg_get_userbyid(c.relowner) || ')'
                FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm', 'S')
                  AND pg_get_userbyid(c.relowner) <> ?""", String.class, MIGRATION_USER);
        assertThat(notOwned).isEmpty();
        assertThat(su.queryForObject("SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE n.nspname = 'public' AND c.relkind = 'r'", Integer.class)).isGreaterThanOrEqualTo(6);
        assertThat(roleAttributes(db, MIGRATION_USER)).containsEntry("rolsuper", false)
                .containsEntry("rolcreatedb", false);
    }

    // The privileged half of V3: PUBLIC must not be able to execute set_config in this database. Only the migration
    // role gets it back, because Flyway calls set_config('search_path', ...) when it connects.
    static void assertSetConfigRevoked(PostgreSQLContainer<?> db) {
        JdbcTemplate su = FolioTrackDatabase.superuser(db);
        assertThat(su.queryForObject("SELECT has_function_privilege('public', "
                + "'pg_catalog.set_config(text,text,boolean)', 'EXECUTE')", Boolean.class)).as("PUBLIC").isFalse();
        assertThat(su.queryForObject("SELECT has_function_privilege(?, "
                + "'pg_catalog.set_config(text,text,boolean)', 'EXECUTE')", Boolean.class, MIGRATION_USER))
                .as("migration role (Flyway needs it)").isTrue();
        for (String role : List.of(APP_USER, READONLY_USER)) {
            assertThat(su.queryForObject("SELECT has_function_privilege(?, "
                    + "'pg_catalog.set_config(text,text,boolean)', 'EXECUTE')", Boolean.class, role))
                    .as("%s can execute set_config", role).isFalse();
        }
    }

    // What V6..V9 added keeps the role model: the read-only role reads the views (the recreated v_my_holdings
    // included, with its new columns) and still no table, the new snapshot table included; the runtime role can write
    // snapshots (default privileges, no explicit GRANT) but not change them structurally; the views keep
    // security_barrier.
    static void assertPhase2ObjectsKeepTheRoleModel(PostgreSQLContainer<?> db) throws SQLException {
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), READONLY_USER, READONLY_PASSWORD);
             Statement s = c.createStatement()) {
            s.execute("SELECT symbol, quantity, avg_cost, cost_basis, unrealized_pnl FROM v_my_holdings");
            s.execute("SELECT order_id, realized_pnl FROM v_my_orders");
            s.execute("SELECT cash_balance, realized_pnl_total FROM v_my_account");
            s.execute("SELECT count(*) FROM v_my_transactions");
            assertDenied(c, "SELECT * FROM holdings", DENIED);
            assertDenied(c, "SELECT * FROM portfolio_snapshots", DENIED);
        }
        try (Connection c = DriverManager.getConnection(db.getJdbcUrl(), APP_USER, APP_PASSWORD)) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                // Needs INSERT on the table and USAGE on its identity sequence; rolled back below
                s.execute("INSERT INTO portfolio_snapshots (user_id, taken_at, cash, market_value, cost_basis, "
                        + "realized_pnl, total_value) SELECT id, now(), 1.00, 0, 0, 0, 1.00 FROM users LIMIT 1");
                s.execute("SELECT count(*) FROM portfolio_snapshots");
            }
            c.rollback();
            c.setAutoCommit(true);
            assertDenied(c, "DROP TABLE portfolio_snapshots", DENIED);
            assertDenied(c, "ALTER TABLE holdings DROP CONSTRAINT holdings_avg_cost_derived_check", DENIED);
            assertDenied(c, "DROP FUNCTION half_up_div(numeric, numeric, integer)", DENIED);
        }
        JdbcTemplate su = FolioTrackDatabase.superuser(db);
        assertThat(su.queryForList("SELECT relname FROM pg_class WHERE relkind = 'v' AND relname LIKE 'v\\_my\\_%' "
                + "AND coalesce(reloptions, '{}') @> ARRAY['security_barrier=true'] ORDER BY relname", String.class))
                .containsExactly("v_my_account", "v_my_holdings", "v_my_orders", "v_my_transactions");
    }

    static Map<String, Object> roleAttributes(PostgreSQLContainer<?> db, String role) {
        return FolioTrackDatabase.superuser(db).queryForMap(
                "SELECT rolsuper, rolcreaterole, rolcreatedb, rolbypassrls FROM pg_roles WHERE rolname = ?", role);
    }

    private static void assertDenied(Connection c, String sql, String... expectedStates) {
        assertThatThrownBy(() -> {
            try (Statement s = c.createStatement()) {
                s.execute(sql);
            }
        }).as(sql).isInstanceOfSatisfying(SQLException.class,
                e -> assertThat(e.getSQLState()).as("SQLSTATE for: %s (%s)", sql, e.getMessage()).isIn((Object[]) expectedStates));
    }
}
