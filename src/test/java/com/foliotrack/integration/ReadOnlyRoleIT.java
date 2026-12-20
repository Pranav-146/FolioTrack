package com.foliotrack.integration;

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static com.foliotrack.integration.FolioTrackDatabase.READONLY_PASSWORD;
import static com.foliotrack.integration.FolioTrackDatabase.READONLY_USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The ask feature's database login, probed by logging in AS it and trying things, on the same database the app uses.
// PrivilegeChecks (DatabaseRoleModelIT) already covers DML/DDL on the app tables and set_config; this adds what a
// hostile query could try beyond that: live session settings, the timeout actually firing, the system catalogs,
// server files, other sessions' queries, and an exact inventory of what the role may touch.
class ReadOnlyRoleIT extends AbstractPostgresIT {

    // SQLSTATEs
    private static final String DENIED = "42501";          // insufficient_privilege
    private static final String READ_ONLY = "25006";       // read_only_sql_transaction
    private static final String CANCELED = "57014";        // query_canceled (statement_timeout)

    @Test
    void everySessionStartsReadOnlyWithAFiveSecondTimeout() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertThat(show(s, "default_transaction_read_only")).isEqualTo("on");
            assertThat(show(s, "transaction_read_only")).isEqualTo("on");
            assertThat(show(s, "statement_timeout")).isEqualTo("5s");
            // Even a temp table (which needs no privilege on public) is a write
            assertState(c, "CREATE TEMP TABLE it_probe (id int)", READ_ONLY);
        }
    }

    // The role's default timeout really cancels: a 6 s sleep is stopped at 5 s
    @Test
    void theRoleTimeoutCancelsALongQuery() throws SQLException {
        try (Connection c = connect()) {
            long start = System.nanoTime();
            assertState(c, "SELECT pg_sleep(6)", CANCELED);
            long millis = (System.nanoTime() - start) / 1_000_000;
            assertThat(millis).as("cancelled by the 5 s timeout, not after the full sleep").isBetween(4_500L, 5_900L);
        }
    }

    // The executor also sets the limit per transaction (SET LOCAL); a tighter one applies to that transaction only
    @Test
    void aTransactionLocalTimeoutAppliesAndThenEnds() throws SQLException {
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("SET LOCAL statement_timeout = '100ms'");
            }
            assertState(c, "SELECT pg_sleep(1)", CANCELED);
            c.rollback();
            c.setAutoCommit(true);
            try (Statement s = c.createStatement()) {
                assertThat(show(s, "statement_timeout")).isEqualTo("5s");
            }
        }
    }

    @Test
    void cannotReachSecretsServerFilesOrOtherSessions() throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            assertState(c, "SELECT rolpassword FROM pg_authid", DENIED);
            assertState(c, "SELECT passwd FROM pg_shadow", DENIED);
            assertState(c, "SELECT * FROM flyway_schema_history", DENIED);
            assertState(c, "SELECT pg_read_file('postgresql.conf')", DENIED);
            assertState(c, "SELECT pg_ls_dir('.')", DENIED);
            assertState(c, "SELECT lo_import('/etc/passwd')", DENIED, READ_ONLY);
            assertState(c, "COPY (SELECT 1) TO PROGRAM 'id'", DENIED, READ_ONLY);
            // Other roles' sessions are visible only as "<insufficient privilege>", never their SQL text
            try (ResultSet rs = s.executeQuery("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE usename IS DISTINCT FROM current_user AND query IS NOT NULL
                      AND query <> '<insufficient privilege>' AND query <> ''""")) {
                rs.next();
                assertThat(rs.getInt(1)).as("other sessions' SQL readable").isZero();
            }
            // Writes are refused by privileges too, not only by the read-only default
            s.execute("SET default_transaction_read_only = off");
            assertState(c, "CREATE SCHEMA it_probe", DENIED);
            assertState(c, "CREATE TABLE public.it_probe (id int)", DENIED);
            assertState(c, "SELECT set_config('app.user_id', '1', false)", DENIED);
        }
    }

    // An exact inventory, from the role's own point of view: SELECT on the four views and nothing else in public
    // (no table, no sequence, no other privilege on the views)
    @Test
    void itsOnlyPrivilegesAreSelectOnTheFourViews() throws SQLException {
        List<String> granted = new ArrayList<>();
        try (Connection c = connect(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("""
                     SELECT c.relname || ':' || p.privilege
                     FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                     CROSS JOIN unnest(ARRAY['SELECT','INSERT','UPDATE','DELETE','TRUNCATE','REFERENCES','TRIGGER'])
                         AS p(privilege)
                     WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p', 'v', 'm')
                       AND has_table_privilege(c.oid, p.privilege)
                     UNION ALL
                     SELECT c.relname || ':USAGE'
                     FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                     -- CASE, because the planner may evaluate the function before the relkind filter, and it
                     -- raises on anything that is not a sequence
                     WHERE n.nspname = 'public'
                       AND CASE WHEN c.relkind = 'S' THEN has_sequence_privilege(c.oid, 'USAGE') ELSE false END
                     ORDER BY 1""")) {
            while (rs.next()) {
                granted.add(rs.getString(1));
            }
        }
        assertThat(granted).containsExactly("v_my_account:SELECT", "v_my_holdings:SELECT", "v_my_orders:SELECT",
                "v_my_transactions:SELECT");
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), READONLY_USER, READONLY_PASSWORD);
    }

    private static String show(Statement s, String setting) throws SQLException {
        try (ResultSet rs = s.executeQuery("SHOW " + setting)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void assertState(Connection c, String sql, String... states) {
        assertThatThrownBy(() -> {
            try (Statement s = c.createStatement()) {
                s.execute(sql);
            }
        }).as(sql).isInstanceOfSatisfying(SQLException.class,
                e -> assertThat(e.getSQLState()).as("SQLSTATE for %s (%s)", sql, e.getMessage()).isIn((Object[]) states));
    }
}
