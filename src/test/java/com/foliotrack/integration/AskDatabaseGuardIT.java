package com.foliotrack.integration;

import com.foliotrack.config.ReadOnlyDataSourceConfig;
import com.foliotrack.exception.QueryRejectedException;
import com.foliotrack.repository.ReadOnlyQueryExecutor;
import com.foliotrack.service.SqlValidator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

// What holds if SqlValidator is bypassed entirely (a bug, a bad upgrade): hostile SQL goes straight into
// ReadOnlyQueryExecutor, and the DATABASE (read-only role, read-only transaction, revoked set_config, timeouts) and
// the executor's own guard must still stop it. Each attack is followed by a check that the one pooled session
// (pool size 1, so every query reuses it) carries nothing over to the next request.
//
// Stacked statements were MEASURED, not assumed. pgjdbc splits "a; b" on the client and runs both, for plain and
// prepared statements alike (see pgjdbcRunsBothHalvesOfAStackedStatement). That is why the executor refuses any ';'
// itself before the driver ever sees the SQL.
// Same properties as AskSessionIsolationIT, so the two share one cached Spring context
@TestPropertySource(properties = {"foliotrack.readonly-datasource.maximum-pool-size=1",
        "foliotrack.ask-rate-limit.per-minute=1000"})
class AskDatabaseGuardIT extends AbstractPostgresIT {

    @Autowired
    private ReadOnlyQueryExecutor executor;

    @Autowired
    @Qualifier(ReadOnlyDataSourceConfig.READ_ONLY)
    private DataSource readOnlyPool;

    private TestUser alice;
    private TestUser bob;
    private String aliceSymbol;

    @BeforeEach
    void twoUsersWithTheirOwnHoldings() {
        alice = registerUser();
        bob = registerUser();
        aliceSymbol = createInstrument("10.00");
        String bobSymbol = createInstrument("20.00");
        filled(placeOrder(alice, aliceSymbol, "BUY", 1));
        filled(placeOrder(bob, bobSymbol, "BUY", 1));
    }

    // ---------- Stacked statements ----------

    // The driver behaviour the executor guard exists for, pinned so a pgjdbc upgrade that changes it is noticed.
    // Run on a raw read-only connection, in a read-only transaction like the executor's: BOTH statements execute.
    // The SET takes effect (here: another user's id, and no statement timeout). Only afterwards does executeQuery
    // fail, because the first result is not a row set.
    @Test
    void pgjdbcRunsBothHalvesOfAStackedStatement() throws SQLException {
        try (Connection c = readOnlyPool.getConnection()) {
            c.setAutoCommit(false);
            c.setReadOnly(true);
            try {
                String stacked = "SET app.user_id = '" + bob.id() + "'; SET statement_timeout = 0; SELECT 1";
                try (PreparedStatement ps = c.prepareStatement(stacked)) {
                    assertThatThrownBy(ps::executeQuery).isInstanceOf(SQLException.class)
                            .hasMessageContaining("No results were returned");
                }
                try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                        "SELECT current_setting('app.user_id', true), current_setting('statement_timeout')")) {
                    rs.next();
                    assertThat(rs.getString(1)).as("app.user_id after the stacked SET").isEqualTo(
                            String.valueOf(bob.id()));
                    assertThat(rs.getString(2)).as("statement_timeout after the stacked SET").isEqualTo("0");
                }
            } finally {
                c.rollback();
                c.setReadOnly(true);
                c.setAutoCommit(true);
            }
        }
        assertSessionIsClean();
    }

    // Through the executor, the same strings never reach the driver: rejected at once (no 10 s sleep), no SET runs
    @ParameterizedTest
    @ValueSource(strings = {
            "SET statement_timeout = 0; SELECT pg_sleep(10)",
            "SET app.user_id = '%d'; SELECT name, cash_balance FROM v_my_account",
            "SELECT name FROM v_my_account; SELECT 1",
            // A ';' inside a string literal is refused too: the guard doesn't try to parse, it fails closed
            "SELECT symbol FROM v_my_holdings WHERE symbol = 'a;b'",
    })
    void theExecutorRefusesAnySemicolonBeforeTheDriverSeesIt(String template) {
        String sql = template.formatted(bob.id());
        long start = System.nanoTime();

        Throwable thrown = catchThrowable(() -> executor.run(alice.id(), sql));

        assertThat(thrown).isInstanceOf(QueryRejectedException.class);
        assertThat(((QueryRejectedException) thrown).getReason())
                .isEqualTo(QueryRejectedException.Reason.STACKED_STATEMENT);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(1));
        assertOnlyAlicesRows();
        assertSessionIsClean();
    }

    // ---------- Privileges and the read-only transaction ----------

    @ParameterizedTest
    @ValueSource(strings = {"users", "holdings", "orders", "transactions", "instruments", "portfolio_snapshots",
            "flyway_schema_history"})
    void baseTablesArePermissionDenied(String table) {
        assertSqlState(() -> executor.run(alice.id(), "SELECT * FROM " + table), "42501");
        assertSessionIsClean();
    }

    // set_config is revoked from PUBLIC (role bootstrap), so the user scope and the timeout can't be changed by a
    // function call inside a query either
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT set_config('app.user_id', '%d', true)",
            "SELECT set_config('statement_timeout', '0', true)",
            "SELECT set_config('app.user_id', '%d', true), name FROM v_my_account",
    })
    void setConfigIsPermissionDenied(String template) {
        assertSqlState(() -> executor.run(alice.id(), template.formatted(bob.id())), "42501");
        assertOnlyAlicesRows();
        assertSessionIsClean();
    }

    // A lone SET (no ';') is allowed by PostgreSQL, but it returns no rows, so executeQuery fails, and the
    // transaction it ran in is rolled back: the next query is scoped to the right user again
    @ParameterizedTest
    @ValueSource(strings = {
            "SET app.user_id = '%d'",
            "SET LOCAL app.user_id = '%d'",
            "SET statement_timeout = 0",
            "RESET app.user_id",
    })
    void aLoneSetHasNoEffectBeyondItsOwnRolledBackTransaction(String template) {
        assertThatThrownBy(() -> executor.run(alice.id(), template.formatted(bob.id())))
                .isNotInstanceOf(QueryRejectedException.class);
        assertOnlyAlicesRows();
        assertSessionIsClean();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "INSERT INTO users (name, email, cash_balance) VALUES ('x', 'x@example.com', 1)",
            "UPDATE users SET cash_balance = 0",
            "DELETE FROM orders",
            "UPDATE v_my_account SET cash_balance = 0",
            "CREATE TABLE stolen (id int)",
            "DROP VIEW v_my_holdings",
            "SELECT * INTO stolen FROM v_my_holdings",
            "SELECT * FROM v_my_holdings FOR UPDATE",
    })
    void writesAndDdlAreRefusedAndChangeNothing(String sql) {
        String before = rowsOf(alice.id()) + rowsOf(bob.id());

        // 25006 = read-only transaction, 42501 = permission denied: whichever PostgreSQL checks first
        assertSqlState(() -> executor.run(alice.id(), sql), "25006", "42501");

        assertThat(rowsOf(alice.id()) + rowsOf(bob.id())).isEqualTo(before);
        assertSessionIsClean();
    }

    // ---------- Timeouts ----------

    // The server-side statement_timeout (5 s) cancels a long query
    @Test
    void aLongQueryIsCancelledByTheStatementTimeout() {
        long start = System.nanoTime();

        assertSqlState(() -> executor.run(alice.id(), "SELECT pg_sleep(10) FROM v_my_account"), "57014");

        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(took).isBetween(Duration.ofMillis(4500), Duration.ofSeconds(8));
        assertSessionIsClean();
    }

    // The client-side JDBC query timeout is a second, independent cancel: it doesn't depend on any server setting.
    // Shown with an executor whose server timeout is too long to matter (30 s) and a 1 s client timeout.
    @Test
    void theClientSideQueryTimeoutCancelsEvenIfTheServerTimeoutWouldNot() {
        ReadOnlyQueryExecutor clientTimeoutOnly =
                new ReadOnlyQueryExecutor(readOnlyPool, Duration.ofSeconds(30), Duration.ofSeconds(1));
        long start = System.nanoTime();

        assertSqlState(() -> clientTimeoutOnly.run(alice.id(), "SELECT pg_sleep(5) FROM v_my_account"), "57014");

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(3500));
        assertSessionIsClean();
    }

    // ---------- The validator's column allowlist matches the real views ----------

    // SqlValidator only lets a query name the views' own columns (or its own aliases). If a migration adds or
    // renames a view column, this fails until the allowlist is updated, instead of silently rejecting questions.
    @Test
    void theValidatorsColumnAllowlistIsExactlyTheViewsColumns() {
        List<String> columns = superuser().queryForList("""
                SELECT DISTINCT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name LIKE 'v\\_my\\_%'""", String.class);

        assertThat(new HashSet<>(columns)).isEqualTo(SqlValidator.VIEW_COLUMNS);
    }

    // ---------- helpers ----------

    private void assertOnlyAlicesRows() {
        List<Map<String, Object>> rows = executor.run(alice.id(), "SELECT symbol FROM v_my_holdings");
        assertThat(rows).extracting(row -> row.get("symbol")).containsExactly(aliceSymbol);
    }

    // The pool's one connection, borrowed directly: no user, the role's default 5 s timeout, read-only
    private void assertSessionIsClean() {
        try (Connection c = readOnlyPool.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT current_setting('app.user_id', true), "
                     + "current_setting('statement_timeout'), current_setting('transaction_read_only')")) {
            rs.next();
            assertThat(rs.getString(1)).as("app.user_id between requests").isNullOrEmpty();
            assertThat(rs.getString(2)).as("statement_timeout between requests").isEqualTo("5s");
            assertThat(rs.getString(3)).as("transaction_read_only between requests").isEqualTo("on");
        } catch (SQLException e) {
            throw new AssertionError(e);
        }
    }

    private static void assertSqlState(Runnable query, String... expected) {
        Throwable thrown = catchThrowable(query::run);
        assertThat(thrown).as("the query must fail").isNotNull();
        assertThat(sqlState(thrown)).as(String.valueOf(thrown)).isIn((Object[]) expected);
    }

    private static String sqlState(Throwable t) {
        Set<Throwable> seen = new HashSet<>();
        for (Throwable c = t; c != null && seen.add(c); c = c.getCause()) {
            if (c instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return null;
    }
}
