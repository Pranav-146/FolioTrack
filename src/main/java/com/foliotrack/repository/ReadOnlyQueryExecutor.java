package com.foliotrack.repository;

import com.foliotrack.config.ReadOnlyDataSourceConfig;
import com.foliotrack.exception.AskDeadlineExceededException;
import com.foliotrack.exception.QueryRejectedException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;

// Runs already-validated SQL from the ask feature on the read-only connection pool, scoped to one user.
//
// This class does not trust SqlValidator to have run. Its own defences, each tested with the validator bypassed
// (AskDatabaseGuardIT):
//  - no ';' at all. MEASURED: the PostgreSQL JDBC driver splits "a; b" on the client and runs both statements, for
//    plain and prepared statements alike. A stacked "SET app.user_id = <other user>" or "SET statement_timeout = 0"
//    would therefore take effect inside this transaction. Refusing every ';' blocks nothing legitimate (the
//    validator forbids it everywhere) and keeps the driver from ever seeing a second statement;
//  - a READ ONLY transaction that is always rolled back, so nothing can be written or kept;
//  - the session settings are SET LOCAL, so they end with the transaction and never reach the next request;
//  - two independent timeouts: the server's statement_timeout, and a client-side JDBC query timeout that cancels
//    from this side even if the server setting were ever changed or ignored. Both are cut down to what is left of
//    the ask's deadline, and neither is ever 0 (which would mean "no limit").
// The database adds the rest: this pool logs in as a role that can only SELECT the four v_my_* views, and
// set_config is revoked from it.
@Repository
public class ReadOnlyQueryExecutor {

    // Both timeouts read 0 as "no limit", so a budget below this is refused rather than ever becoming a 0
    static final Duration MIN_BUDGET = Duration.ofSeconds(1);

    private final DataSource readOnlyDataSource;
    private final TransactionTemplate transactionTemplate;
    private final Duration statementTimeout;
    private final Duration queryTimeout;

    public ReadOnlyQueryExecutor(@Qualifier(ReadOnlyDataSourceConfig.READ_ONLY) DataSource readOnlyDataSource,
                                 @Value("${foliotrack.ask.statement-timeout:5s}") Duration statementTimeout,
                                 @Value("${foliotrack.ask.query-timeout:6s}") Duration queryTimeout) {
        this.readOnlyDataSource = readOnlyDataSource;
        this.statementTimeout = statementTimeout;
        // JDBC counts whole seconds. Slightly longer than the server timeout by default, so normally the server
        // cancels first (with its clearer error), and this only fires if that didn't happen.
        this.queryTimeout = queryTimeout;
        // Its own transaction manager, created here rather than as a bean, so it can't replace the JPA one that
        // @Transactional uses everywhere else. readOnly makes the driver start the transaction READ ONLY.
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(readOnlyDataSource));
        this.transactionTemplate.setReadOnly(true);
    }

    /** Runs the query with only the configured timeouts (no ask deadline cuts them down): tests and direct use. */
    public List<Map<String, Object>> run(long userId, String sql) {
        return run(userId, sql, statementTimeout.compareTo(queryTimeout) >= 0 ? statementTimeout : queryTimeout);
    }

    /**
     * Runs the query with the v_my_* views scoped to userId. The setting is SET LOCAL, so it ends with the
     * transaction and can never leak to the next request that borrows this pooled connection.
     *
     * @param budget what is left of the ask's deadline: both timeouts become the smaller of their own setting and this
     * @throws QueryRejectedException (STACKED_STATEMENT) if the SQL contains ';', before anything is sent
     * @throws AskDeadlineExceededException if the budget is under one second, before anything is sent
     */
    public List<Map<String, Object>> run(long userId, String sql, Duration budget) {
        if (sql.indexOf(';') >= 0) {
            throw new QueryRejectedException(QueryRejectedException.Reason.STACKED_STATEMENT);
        }
        long statementMillis = statementTimeoutMillis(statementTimeout, budget);
        // A JdbcTemplate is a few fields around the DataSource; one per run carries this run's query timeout
        JdbcTemplate jdbcTemplate = new JdbcTemplate(readOnlyDataSource);
        jdbcTemplate.setQueryTimeout(jdbcTimeoutSeconds(queryTimeout, budget));
        return transactionTemplate.execute(status -> {
            // SET can't take bind parameters. Both values are longs, so the text is only ever digits: no injection.
            jdbcTemplate.execute("SET LOCAL app.user_id = '" + userId + "'");
            // Also the role's default (V3); repeated here so the limit is visible where queries run
            jdbcTemplate.execute("SET LOCAL statement_timeout = '" + statementMillis + "ms'");
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            // Nothing should have changed, but never commit LLM-generated SQL
            status.setRollbackOnly();
            return rows;
        });
    }

    // At least MIN_BUDGET, so never 0
    static long statementTimeoutMillis(Duration configured, Duration budget) {
        requireBudget(budget);
        return Math.min(configured.toMillis(), budget.toMillis());
    }

    // Whole seconds, rounded DOWN so the client-side cancel never fires after the deadline; at least 1, so never 0
    static int jdbcTimeoutSeconds(Duration configured, Duration budget) {
        requireBudget(budget);
        return (int) Math.max(1, Math.min(configured.toSeconds(), budget.toSeconds()));
    }

    private static void requireBudget(Duration budget) {
        if (budget == null || budget.compareTo(MIN_BUDGET) < 0) {
            throw new AskDeadlineExceededException();
        }
    }
}
