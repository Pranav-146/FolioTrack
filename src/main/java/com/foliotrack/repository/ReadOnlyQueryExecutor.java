package com.foliotrack.repository;

import com.foliotrack.config.ReadOnlyDataSourceConfig;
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
//    from this side even if the server setting were ever changed or ignored.
// The database adds the rest: this pool logs in as a role that can only SELECT the four v_my_* views, and
// set_config is revoked from it.
@Repository
public class ReadOnlyQueryExecutor {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final long statementTimeoutMillis;

    public ReadOnlyQueryExecutor(@Qualifier(ReadOnlyDataSourceConfig.READ_ONLY) DataSource readOnlyDataSource,
                                 @Value("${foliotrack.ask.statement-timeout:5s}") Duration statementTimeout,
                                 @Value("${foliotrack.ask.query-timeout:6s}") Duration queryTimeout) {
        this.statementTimeoutMillis = statementTimeout.toMillis();
        this.jdbcTemplate = new JdbcTemplate(readOnlyDataSource);
        // JDBC counts whole seconds. Slightly longer than the server timeout by default, so normally the server
        // cancels first (with its clearer error), and this only fires if that didn't happen.
        this.jdbcTemplate.setQueryTimeout((int) Math.max(1, queryTimeout.toSeconds()));
        // Its own transaction manager, created here rather than as a bean, so it can't replace the JPA one that
        // @Transactional uses everywhere else. readOnly makes the driver start the transaction READ ONLY.
        this.transactionTemplate = new TransactionTemplate(new DataSourceTransactionManager(readOnlyDataSource));
        this.transactionTemplate.setReadOnly(true);
    }

    /**
     * Runs the query with the v_my_* views scoped to userId. The setting is SET LOCAL, so it ends with the
     * transaction and can never leak to the next request that borrows this pooled connection.
     *
     * @throws QueryRejectedException (STACKED_STATEMENT) if the SQL contains ';', before anything is sent
     */
    public List<Map<String, Object>> run(long userId, String sql) {
        if (sql.indexOf(';') >= 0) {
            throw new QueryRejectedException(QueryRejectedException.Reason.STACKED_STATEMENT);
        }
        return transactionTemplate.execute(status -> {
            // SET can't take bind parameters. Both values are longs, so the text is only ever digits: no injection.
            jdbcTemplate.execute("SET LOCAL app.user_id = '" + userId + "'");
            // Also the role's default (V3); repeated here so the limit is visible where queries run
            jdbcTemplate.execute("SET LOCAL statement_timeout = '" + statementTimeoutMillis + "ms'");
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql);
            // Nothing should have changed, but never commit LLM-generated SQL
            status.setRollbackOnly();
            return rows;
        });
    }
}
