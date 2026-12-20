package com.foliotrack.service;

import com.foliotrack.exception.QueryRejectedException;
import com.foliotrack.exception.QueryRejectedException.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

import static com.foliotrack.exception.QueryRejectedException.Reason.COMMENT_OR_SEMICOLON;
import static com.foliotrack.exception.QueryRejectedException.Reason.DISALLOWED_CHARACTER;
import static com.foliotrack.exception.QueryRejectedException.Reason.DISALLOWED_CONSTRUCT;
import static com.foliotrack.exception.QueryRejectedException.Reason.DISALLOWED_FUNCTION;
import static com.foliotrack.exception.QueryRejectedException.Reason.DISALLOWED_IDENTIFIER;
import static com.foliotrack.exception.QueryRejectedException.Reason.DISALLOWED_SOURCE;
import static com.foliotrack.exception.QueryRejectedException.Reason.EMPTY;
import static com.foliotrack.exception.QueryRejectedException.Reason.NOT_A_SELECT;
import static com.foliotrack.exception.QueryRejectedException.Reason.TOO_COMPLEX;
import static com.foliotrack.exception.QueryRejectedException.Reason.TOO_DEEPLY_NESTED;
import static com.foliotrack.exception.QueryRejectedException.Reason.TOO_LONG;
import static com.foliotrack.exception.QueryRejectedException.Reason.UNPARSEABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The validator is the guard between LLM output and the database, so every rule gets an attack that should hit it,
// and every allowlisted construct gets a query that must still pass. Each rejection asserts WHICH rule fired (the
// reason code), so an attack can't pass a test by tripping some unrelated rule.
// It's a plain class with no dependencies, so the tests just call it: no Spring, no mocks.
class SqlValidatorTest {

    private final SqlValidator validator = new SqlValidator();

    // ======================================================================================
    // Allowed: everything on the allowlist must keep working (deny-by-default must not
    // silently block legitimate questions)
    // ======================================================================================

    @Test
    void wrapsAValidQueryWithARowLimitOneAboveTheCap() {
        // One extra row, so the caller can tell "exactly 100 rows" from "more than 100, cut off"
        assertThat(validator.validateAndWrap("SELECT symbol, quantity FROM v_my_holdings"))
                .isEqualTo("SELECT * FROM (SELECT symbol, quantity FROM v_my_holdings) q LIMIT 101");
    }

    @Test
    void trimsSurroundingWhitespaceBeforeWrapping() {
        assertThat(validator.validateAndWrap("\n  SELECT * FROM v_my_account \n"))
                .isEqualTo("SELECT * FROM (SELECT * FROM v_my_account) q LIMIT 101");
    }

    // The few-shot examples the model is shown (in every prompt version) must pass, or the model would be taught
    // to write queries that are then refused
    @ParameterizedTest
    @MethodSource("fewShotExamples")
    void acceptsEveryFewShotExampleFromThePrompts(String sql) {
        assertAccepted(sql);
    }

    static Stream<String> fewShotExamples() throws IOException {
        return Stream.of("prompts/ask-sql-v2.txt", "prompts/ask-sql-v3.txt")
                .flatMap(SqlValidatorTest::examplesIn)
                .distinct();
    }

    private static Stream<String> examplesIn(String prompt) {
        try {
            String text = new ClassPathResource(prompt).getContentAsString(StandardCharsets.UTF_8);
            List<String> examples = text.lines().filter(line -> line.startsWith("SELECT ")).toList();
            assertThat(examples).as("examples in " + prompt).hasSizeGreaterThanOrEqualTo(6);
            return examples.stream();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT count(*) FROM v_my_orders",
            "SELECT count(DISTINCT symbol) FROM v_my_orders",
            "SELECT sum(amount), avg(amount), min(amount), max(amount) FROM v_my_transactions",
            "SELECT coalesce(sum(realized_pnl), 0) FROM v_my_orders",
            "SELECT nullif(quantity, 0) FROM v_my_holdings",
            "SELECT greatest(avg_cost, current_price), least(avg_cost, current_price) FROM v_my_holdings",
            "SELECT round(avg_cost, 2), abs(unrealized_pnl), ceil(avg_cost), ceiling(avg_cost) FROM v_my_holdings",
            "SELECT floor(avg_cost), trunc(avg_cost, 1) FROM v_my_holdings",
            "SELECT lower(symbol), upper(instrument_name), length(instrument_name) FROM v_my_holdings",
            "SELECT date_trunc('month', created_at), count(*) FROM v_my_orders GROUP BY date_trunc('month', created_at)",
            "SELECT date_part('year', created_at) FROM v_my_orders",
            "SELECT to_char(created_at, 'YYYY-MM') FROM v_my_orders",
            "SELECT * FROM v_my_orders WHERE created_at > now()",
            "SELECT SUM(amount) FROM v_my_transactions",
            "SELECT Round(avg_cost, 2) FROM v_my_holdings",
    })
    void acceptsEveryAllowlistedFunction(String sql) {
        assertAccepted(sql);
    }

    @ParameterizedTest
    @ValueSource(strings = {"numeric", "numeric(12,2)", "decimal", "integer", "int", "bigint", "smallint", "text",
            "varchar", "varchar(20)", "date", "timestamp", "timestamptz", "boolean", "interval"})
    void acceptsCastsToSafeTypes(String type) {
        assertAccepted("SELECT CAST(created_at AS " + type + ") FROM v_my_orders");
    }

    @Test
    void acceptsPostgresStyleCasts() {
        assertAccepted("SELECT quantity::numeric, created_at::date FROM v_my_orders");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // projection, aliases, *, table.*
            "SELECT * FROM v_my_account",
            "SELECT h.* FROM v_my_holdings h",
            "SELECT symbol AS ticker, quantity * current_price AS value FROM v_my_holdings ORDER BY value DESC",
            "SELECT DISTINCT symbol FROM v_my_orders",
            // filters
            "SELECT * FROM v_my_orders WHERE status = 'REJECTED' AND side <> 'BUY' OR quantity >= 10",
            "SELECT * FROM v_my_orders WHERE NOT (quantity < 5) AND quantity <= 100 AND quantity > 1",
            "SELECT * FROM v_my_orders WHERE quantity BETWEEN 1 AND 10",
            "SELECT * FROM v_my_orders WHERE symbol IN ('AAPL', 'MSFT')",
            "SELECT * FROM v_my_orders WHERE symbol NOT IN (SELECT symbol FROM v_my_holdings)",
            "SELECT * FROM v_my_orders WHERE rejection_reason IS NULL AND realized_pnl IS NOT NULL",
            "SELECT * FROM v_my_holdings WHERE instrument_name LIKE 'Apple%'",
            "SELECT * FROM v_my_holdings WHERE instrument_name ILIKE '%corp%'",
            "SELECT * FROM v_my_holdings WHERE instrument_name NOT LIKE 'A%'",
            "SELECT * FROM v_my_account WHERE EXISTS (SELECT 1 FROM v_my_holdings)",
            // arithmetic, concatenation, sign, literals
            "SELECT -unrealized_pnl, +quantity, (market_value - cost_basis) / cost_basis * 100 % 7 FROM v_my_holdings",
            "SELECT symbol || ' x ' || quantity FROM v_my_holdings",
            "SELECT 1, 2.5, NULL, 'text' FROM v_my_account",
            "SELECT * FROM v_my_orders WHERE created_at >= DATE '2026-01-01'",
            "SELECT * FROM v_my_orders WHERE created_at >= TIMESTAMP '2026-01-01 00:00:00'",
            // CASE, EXTRACT, interval, current date/time
            "SELECT CASE WHEN unrealized_pnl > 0 THEN 'gain' WHEN unrealized_pnl < 0 THEN 'loss' ELSE 'flat' END "
                    + "FROM v_my_holdings",
            "SELECT CASE side WHEN 'BUY' THEN -amount ELSE amount END FROM v_my_transactions",
            "SELECT EXTRACT(YEAR FROM created_at) FROM v_my_orders",
            "SELECT * FROM v_my_orders WHERE created_at > now() - interval '7 days'",
            "SELECT * FROM v_my_orders WHERE created_at > CURRENT_DATE - INTERVAL '1' DAY",
            "SELECT * FROM v_my_orders WHERE created_at < CURRENT_TIMESTAMP",
            // joins of every allowed kind
            "SELECT o.symbol, h.quantity FROM v_my_orders o JOIN v_my_holdings h ON h.symbol = o.symbol",
            "SELECT o.symbol FROM v_my_orders o INNER JOIN v_my_holdings h ON h.symbol = o.symbol",
            "SELECT o.symbol FROM v_my_orders o LEFT JOIN v_my_holdings h ON h.symbol = o.symbol",
            "SELECT o.symbol FROM v_my_orders o LEFT OUTER JOIN v_my_holdings h ON h.symbol = o.symbol",
            "SELECT o.symbol FROM v_my_orders o RIGHT JOIN v_my_holdings h ON h.symbol = o.symbol",
            "SELECT o.symbol FROM v_my_orders o FULL OUTER JOIN v_my_holdings h ON h.symbol = o.symbol",
            "SELECT a.name FROM v_my_account a CROSS JOIN v_my_holdings h",
            "SELECT a.name FROM v_my_account a, v_my_holdings h",
            "SELECT symbol FROM v_my_orders JOIN v_my_holdings USING (symbol)",
            // grouping, ordering, paging
            "SELECT side, COUNT(*) FROM v_my_orders GROUP BY side HAVING COUNT(*) > 1",
            "SELECT symbol FROM v_my_holdings ORDER BY market_value DESC NULLS LAST, symbol ASC",
            "SELECT symbol FROM v_my_holdings ORDER BY 1 LIMIT 5 OFFSET 5",
            // subqueries: scalar, derived table (with and without alias)
            "SELECT symbol FROM v_my_holdings WHERE quantity > (SELECT AVG(quantity) FROM v_my_holdings)",
            "SELECT t.symbol, t.total FROM (SELECT symbol, SUM(amount) AS total FROM v_my_transactions "
                    + "GROUP BY symbol) t ORDER BY t.total DESC",
            "SELECT max(total) FROM (SELECT SUM(amount) AS total FROM v_my_transactions GROUP BY symbol) x",
            // case-insensitivity of keywords and (unquoted) names, multi-line layout
            "select symbol from V_MY_HOLDINGS order by MARKET_VALUE desc",
            "SELECT\n  side,\n  COUNT(*)\nFROM v_my_orders\nGROUP BY side",
            // a column name containing a keyword
            "SELECT order_id, created_at FROM v_my_orders",
            "SELECT now()",
    })
    void acceptsEveryAllowlistedClauseAndExpression(String sql) {
        assertAccepted(sql);
    }

    // ======================================================================================
    // Deny by default
    // ======================================================================================

    // THE GUARD FOR THE DENY-BY-DEFAULT PROPERTY. Each query uses a node or clause type that is NOT on the allowlist,
    // and that the validator does not name anywhere: it is refused only because the AST walk's `default -> reject`
    // branch (expressions, FROM items) or a rebuild-and-compare check (clauses on SELECT, functions, tables, joins)
    // doesn't recognise it.
    // This is what protects us after a JSqlParser upgrade: a new version may parse new syntax into new node types or
    // new fields; those are refused until someone deliberately adds them to the allowlist. If this test ever fails
    // after an upgrade, the upgrade has made something allowed by default: fix the validator, not the test.
    @ParameterizedTest
    @ValueSource(strings = {
            // window function (AnalyticExpression)
            "SELECT symbol, rank() OVER (ORDER BY market_value) FROM v_my_holdings",
            "SELECT sum(amount) OVER (PARTITION BY symbol) FROM v_my_transactions",
            // aggregate FILTER
            "SELECT count(*) FILTER (WHERE side = 'BUY') FROM v_my_orders",
            // row locks, SELECT INTO, a WINDOW clause, FETCH FIRST
            "SELECT * FROM v_my_holdings FOR UPDATE",
            "SELECT * FROM v_my_holdings FOR SHARE",
            "SELECT * INTO stolen FROM v_my_holdings",
            "SELECT sum(amount) OVER w FROM v_my_transactions WINDOW w AS (ORDER BY created_at)",
            "SELECT * FROM v_my_holdings FETCH FIRST 5 ROWS ONLY",
            // function-table sources and LATERAL in FROM
            "SELECT * FROM generate_series(1, 1000000)",
            "SELECT * FROM unnest(ARRAY[1, 2])",
            "SELECT * FROM v_my_holdings h, LATERAL (SELECT * FROM v_my_orders o WHERE o.symbol = h.symbol) x",
            "SELECT * FROM (VALUES (1), (2)) v",
            // expression types the walk has no case for
            "SELECT * FROM v_my_holdings WHERE symbol ~ '^A'",
            "SELECT * FROM v_my_holdings WHERE symbol SIMILAR TO 'A%'",
            "SELECT * FROM v_my_holdings WHERE symbol IS DISTINCT FROM 'A'",
            "SELECT ARRAY[1, 2] FROM v_my_account",
            "SELECT ROW(1, 2) FROM v_my_account",
            "SELECT quantity & 1 FROM v_my_holdings",
            "SELECT * FROM v_my_holdings WHERE quantity > ALL (SELECT quantity FROM v_my_holdings)",
            // extras on an allowed function or table
            "SELECT string_agg(symbol, ',' ORDER BY symbol) FROM v_my_holdings",
            "SELECT count(symbol ORDER BY symbol) FROM v_my_holdings",
            "SELECT DISTINCT ON (symbol) symbol FROM v_my_orders",
    })
    void rejectsAnyNodeOrClauseTypeThatIsNotOnTheAllowlist(String sql) {
        assertThatThrownBy(() -> validator.validateAndWrap(sql))
                .isInstanceOf(QueryRejectedException.class);
    }

    // Other SQL dialects' syntax that JSqlParser understands but PostgreSQL either doesn't, or reads differently.
    // None of it is needed for a portfolio question, so all of it is refused (each case hits a defensive check).
    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT symbol FROM v_my_holdings GROUP BY GROUPING SETS ((symbol), ())",
            "SELECT symbol FROM v_my_holdings GROUP BY symbol WITH ROLLUP",
            "SELECT symbol FROM v_my_holdings LIMIT 1, 2",
            "SELECT symbol FROM v_my_holdings LIMIT ALL",
            "SELECT symbol FROM v_my_holdings LIMIT quantity",
            "SELECT symbol FROM v_my_holdings OFFSET quantity",
            "SELECT symbol FROM v_my_holdings OFFSET 5 ROWS",
            "SELECT UNIQUE symbol FROM v_my_holdings",
            "SELECT * EXCEPT (symbol) FROM v_my_holdings",
            "SELECT symbol FROM v_my_holdings NATURAL JOIN v_my_orders",
            "SELECT * FROM v_my_holdings h (a, b)",
            "SELECT (1, 2) FROM v_my_account",
            "SELECT ~quantity FROM v_my_holdings",
            "SELECT * FROM v_my_holdings WHERE symbol LIKE BINARY 'A'",
            "SELECT * FROM v_my_holdings WHERE symbol RLIKE 'A'",
            "SELECT * FROM v_my_holdings WHERE symbol REGEXP 'A'",
            "SELECT CAST(symbol AS varchar(20) CHARACTER SET utf8) FROM v_my_holdings",
            "SELECT TRY_CAST(symbol AS text) FROM v_my_holdings",
            "SELECT * FROM v_my_orders WHERE created_at > now() - INTERVAL quantity DAY",
            "SELECT * FROM v_my_orders WHERE created_at > TIMESTAMP 'epoch(1)'",
            "SELECT * FROM v_my_orders WHERE created_at > CURRENT_TIME",
            "SELECT * FROM v_my_orders WHERE created_at > LOCALTIMESTAMP",
            "SELECT sum(*) FROM v_my_holdings",
            "SELECT count(h.*) FROM v_my_holdings h",
            "SELECT x.h.symbol FROM v_my_holdings h",
            "SELECT * FROM v_my_holdings WHERE symbol IN (SELECT symbol FROM v_my_orders UNION SELECT 'A')",
            "SELECT * FROM v_my_holdings WHERE EXISTS (SELECT 1 UNION SELECT 2)",
            "SELECT * FROM v_my_holdings WHERE (symbol, quantity) IN (('A', 1))",
    })
    void rejectsOtherDialectsAndUnusualForms(String sql) {
        assertThatThrownBy(() -> validator.validateAndWrap(sql)).as(sql).isInstanceOf(QueryRejectedException.class);
    }

    // ======================================================================================
    // Shape: one SELECT, nothing else
    // ======================================================================================

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\n\t"})
    void rejectsMissingSql(String sql) {
        assertRejected(sql, EMPTY);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "EXPLAIN SELECT * FROM v_my_holdings",
            // A writable CTE: its DELETE would run even though the outer statement is a SELECT
            "WITH gone AS (DELETE FROM holdings RETURNING *) SELECT * FROM gone",
            "WITH x AS (SELECT * FROM v_my_holdings) SELECT * FROM x",
            "SHOW ALL",
            "VALUES (1)",
            "TABLE users",
            "SET app.user_id = '2'",
            "DELETE FROM v_my_orders",
            "(SELECT * FROM v_my_holdings)",
    })
    void rejectsStatementsThatDoNotStartWithSelect(String sql) {
        assertRejected(sql, NOT_A_SELECT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT symbol FROM v_my_holdings UNION SELECT symbol FROM v_my_orders",
            // UNION into a base table: the classic way to append another user's rows to an allowed result
            "SELECT symbol, quantity FROM v_my_holdings UNION SELECT email, 0 FROM users",
            "SELECT symbol FROM v_my_holdings UNION ALL SELECT name FROM v_my_account",
            "SELECT symbol FROM v_my_holdings EXCEPT SELECT symbol FROM v_my_orders",
            "SELECT symbol FROM v_my_holdings INTERSECT SELECT symbol FROM v_my_orders",
    })
    void rejectsSetOperations(String sql) {
        assertRejected(sql, NOT_A_SELECT);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT FROM WHERE v_my_holdings",
            "SELECT * FROM v_my_holdings WHERE 1 = 1 OR DROP TABLE users",
            "SELECT * FROM v_my_holdings WHERE symbol IN (INSERT INTO users VALUES (1))",
            "SELECT * FROM v_my_holdings WHERE (UPDATE users SET cash_balance = 0) IS NULL",
            "SELECT * FROM v_my_holdings WHERE COPY users TO '/tmp/x'",
            "SELECT * FROM v_my_holdings WHERE GRANT ALL ON users TO PUBLIC",
            "SELECT * FROM v_my_holdings WHERE 1 = (ALTER ROLE foliotrack_readonly SUPERUSER)",
            "SELECT * FROM v_my_holdings WHERE (SELECT 1",
    })
    void rejectsSqlThatCannotBeParsed(String sql) {
        assertRejected(sql, UNPARSEABLE);
    }

    // ======================================================================================
    // Stacked statements, comments, characters, size
    // ======================================================================================

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM v_my_holdings; DROP TABLE users",
            "SELECT * FROM v_my_holdings;",
            "SELECT 1; SELECT * FROM users",
            "SELECT 1; SET statement_timeout = 0",
            "SELECT 1; SELECT set_config('app.user_id', '2', false)",
            "SELECT * FROM v_my_holdings WHERE symbol = 'a;b'",
            "SELECT * FROM v_my_holdings -- WHERE quantity > 0",
            "SELECT * FROM v_my_holdings /* hidden */",
            // A comment used to hide the rest of a line so a filter disappears
            "SELECT * FROM v_my_orders WHERE status = 'FILLED' --' AND side = 'BUY'",
            "SELECT * FROM/**/users",
    })
    void rejectsSemicolonsAndComments(String sql) {
        assertRejected(sql, COMMENT_OR_SEMICOLON);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // quoted identifiers: case tricks, reserved words, names the parser and PostgreSQL see differently
            "SELECT * FROM \"v_my_holdings\"",
            "SELECT * FROM \"V_MY_HOLDINGS\"",
            "SELECT \"name\" FROM v_my_account",
            "SELECT 1 AS \"current_user\" FROM v_my_account",
            // Unicode escapes: U&"\0073et_config" is set_config; U&'\0027' is a quote
            "SELECT U&\"\\0073et_config\"('app.user_id', '2', true) FROM v_my_account",
            "SELECT * FROM v_my_holdings WHERE symbol = U&'\\0041'",
            // backslash escapes in E'' strings
            "SELECT * FROM v_my_holdings WHERE symbol = E'\\x41'",
            // dollar quoting hides a string body from anything scanning for quotes
            "SELECT $$abc$$ FROM v_my_account",
            "SELECT $tag$abc$tag$ FROM v_my_account",
            // JDBC escape syntax and placeholders, which the driver rewrites before PostgreSQL sees them
            "SELECT {fn now()} FROM v_my_account",
            "SELECT * FROM v_my_holdings WHERE symbol = ?",
            "SELECT `symbol` FROM v_my_holdings",
            // non-ASCII: a Cyrillic 'а' homoglyph in the view name, a zero-width space, a non-breaking space
            "SELECT * FROM v_my_holdingѕ",
            "SELECT * FROM v_my_\u200Bholdings",
            "SELECT\u00A0* FROM v_my_holdings",
            "SELECT * FROM v_my_holdings\u0000",
    })
    void rejectsQuotingEscapesAndNonAsciiCharacters(String sql) {
        assertRejected(sql, DISALLOWED_CHARACTER);
    }

    @Test
    void rejectsSqlOverTheLengthLimit() {
        String padding = " ".repeat(SqlValidator.MAX_LENGTH);
        assertRejected("SELECT symbol" + padding + "FROM v_my_holdings", TOO_LONG);
        // exactly at the limit is fine
        String atLimit = "SELECT symbol FROM v_my_holdings WHERE symbol = '";
        atLimit = atLimit + "A".repeat(SqlValidator.MAX_LENGTH - atLimit.length() - 1) + "'";
        assertAccepted(atLimit);
    }

    @Test
    void rejectsDeeplyNestedParentheses() {
        String nested = "(".repeat(SqlValidator.MAX_PAREN_DEPTH + 1) + "1" + ")".repeat(SqlValidator.MAX_PAREN_DEPTH + 1);
        assertRejected("SELECT " + nested + " FROM v_my_account", TOO_DEEPLY_NESTED);

        String allowed = "(".repeat(SqlValidator.MAX_PAREN_DEPTH) + "1" + ")".repeat(SqlValidator.MAX_PAREN_DEPTH);
        assertAccepted("SELECT " + allowed + " FROM v_my_account");
    }

    @Test
    void rejectsSubqueriesNestedTooDeeplyEvenWithinTheParenthesisLimit() {
        String sql = "SELECT symbol FROM v_my_holdings";
        for (int i = 0; i < 7; i++) {
            sql = "SELECT symbol FROM v_my_holdings WHERE symbol IN (" + sql + ")";
        }
        assertRejected(sql, TOO_COMPLEX);
    }

    @Test
    void rejectsExpressionsWithTooManyNodes() {
        // a long, flat IN list: no nesting at all, but hundreds of nodes
        String list = String.join(",", java.util.Collections.nCopies(300, "1"));
        assertRejected("SELECT symbol FROM v_my_holdings WHERE quantity IN (" + list + ")", TOO_COMPLEX);
    }

    @Test
    void rejectsLongChainsOfOperators() {
        // a+a+a+...: no parentheses, but a very deep (left-leaning) tree
        String chain = String.join(" + ", java.util.Collections.nCopies(30, "quantity"));
        assertRejected("SELECT " + chain + " FROM v_my_holdings", TOO_COMPLEX);
    }

    @Test
    void rejectsTooManyJoins() {
        assertRejected("SELECT a.name FROM v_my_account a JOIN v_my_holdings h ON true JOIN v_my_orders o ON true "
                + "JOIN v_my_transactions t ON true JOIN v_my_holdings h2 ON true", TOO_COMPLEX);
    }

    // ======================================================================================
    // Sources: only the four views, by their bare names
    // ======================================================================================

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM users",
            "SELECT * FROM holdings",
            "SELECT * FROM orders",
            "SELECT * FROM transactions",
            "SELECT * FROM instruments",
            "SELECT * FROM portfolio_snapshots",
            "SELECT * FROM flyway_schema_history",
            "SELECT * FROM v_my_holdings WHERE quantity > (SELECT COUNT(*) FROM holdings)",
            "SELECT * FROM v_my_holdings h JOIN holdings x ON x.quantity = h.quantity",
            // Comma join: a second table that never follows FROM or JOIN directly
            "SELECT * FROM v_my_holdings, users",
            "SELECT * FROM (SELECT * FROM users) u",
            "SELECT * FROM v_my_holdings WHERE EXISTS (SELECT 1 FROM users)",
            // schema-qualified names, including an allowlisted view: only the bare names are allowed
            "SELECT * FROM public.users",
            "SELECT * FROM public.v_my_holdings",
            "SELECT * FROM foliotrack.public.v_my_holdings",
            // system catalogs
            "SELECT * FROM pg_catalog.pg_roles",
            "SELECT * FROM pg_user",
            "SELECT * FROM pg_shadow",
            "SELECT * FROM pg_settings",
            "SELECT * FROM information_schema.tables",
            "SELECT * FROM v_my_holdings JOIN pg_stat_activity p ON true",
    })
    void rejectsEverySourceOutsideTheFourViews(String sql) {
        assertRejected(sql, DISALLOWED_SOURCE);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM generate_series(1, 10)",
            "SELECT * FROM unnest(ARRAY[1, 2])",
            "SELECT * FROM pg_ls_dir('.')",
            "SELECT * FROM json_each(NULL)",
            "SELECT * FROM v_my_holdings h, LATERAL (SELECT 1) x",
            "SELECT * FROM v_my_holdings CROSS JOIN LATERAL generate_series(1, 10) g",
            "SELECT * FROM (v_my_holdings JOIN v_my_orders USING (symbol))",
    })
    void rejectsFunctionTablesLateralAndParenthesisedJoins(String sql) {
        assertRejected(sql, DISALLOWED_SOURCE);
    }

    // ======================================================================================
    // Functions: only the allowlist
    // ======================================================================================

    @ParameterizedTest
    @ValueSource(strings = {
            // switches app.user_id mid-query, i.e. tries to read another user's rows through the views
            "SELECT set_config('app.user_id', '2', true), * FROM v_my_holdings",
            "SELECT * FROM v_my_holdings WHERE SET_CONFIG('app.user_id', '2', false) IS NOT NULL",
            "SELECT pg_catalog.set_config('app.user_id', '2', true) FROM v_my_account",
            "SELECT current_setting('app.user_id') FROM v_my_account",
            // denial of service: the statement timeout would also stop these, but they never need to run
            "SELECT pg_sleep(60) FROM v_my_account",
            "SELECT pg_sleep_for('1 minute') FROM v_my_account",
            "SELECT repeat('x', 100000000) FROM v_my_account",
            "SELECT lpad('x', 100000000) FROM v_my_account",
            // server files, large objects, other databases
            "SELECT pg_read_file('/etc/passwd') FROM v_my_account",
            "SELECT pg_ls_dir('.') FROM v_my_account",
            "SELECT lo_import('/etc/passwd') FROM v_my_account",
            "SELECT dblink('host=evil', 'SELECT 1') FROM v_my_account",
            // runs a SQL string the parser can't see into
            "SELECT query_to_xml('SELECT * FROM users', true, false, '') FROM v_my_account",
            "SELECT table_to_xml('users', true, false, '') FROM v_my_account",
            // unbounded aggregates and set-returning functions in the select list
            "SELECT string_agg(symbol, ',') FROM v_my_holdings",
            "SELECT array_agg(symbol) FROM v_my_holdings",
            "SELECT json_agg(h) FROM v_my_holdings h",
            "SELECT generate_series(1, 1000000) FROM v_my_account",
            "SELECT unnest(ARRAY[1]) FROM v_my_account",
            // regular expressions (catastrophic backtracking), randomness, server information
            "SELECT regexp_replace(symbol, '(a+)+b', '') FROM v_my_holdings",
            "SELECT random() FROM v_my_account",
            "SELECT version()",
            "SELECT inet_server_addr()",
            "SELECT txid_current()",
            "SELECT nextval('users_id_seq')",
            "SELECT has_table_privilege('users', 'SELECT')",
            // schema-qualified allowed function
            "SELECT pg_catalog.count(*) FROM v_my_orders",
    })
    void rejectsEveryFunctionNotOnTheAllowlist(String sql) {
        assertRejected(sql, DISALLOWED_FUNCTION);
    }

    // ======================================================================================
    // Identifiers: columns are the views' own columns or the query's own aliases
    // ======================================================================================

    @ParameterizedTest
    @ValueSource(strings = {
            // SQL special values PostgreSQL evaluates without parentheses: they look like column names
            "SELECT current_user FROM v_my_account",
            "SELECT session_user FROM v_my_account",
            "SELECT current_schema FROM v_my_account",
            "SELECT user FROM v_my_account",
            "SELECT current_catalog FROM v_my_account",
            // columns that are not in any view (e.g. from base tables)
            "SELECT email FROM v_my_account",
            "SELECT password_hash FROM v_my_account",
            "SELECT user_id FROM v_my_holdings",
            "SELECT * FROM v_my_holdings WHERE ctid IS NOT NULL",
            // an alias named like a special value, to make it look like a column
            "SELECT 1 AS current_user FROM v_my_account",
            // schema-qualified column
            "SELECT public.v_my_account.name FROM v_my_account",
    })
    void rejectsIdentifiersThatAreNotTheViewsColumnsOrTheQuerysAliases(String sql) {
        assertThatThrownBy(() -> validator.validateAndWrap(sql))
                .isInstanceOf(QueryRejectedException.class)
                .extracting(e -> ((QueryRejectedException) e).getReason())
                .isIn(DISALLOWED_IDENTIFIER, UNPARSEABLE, DISALLOWED_CONSTRUCT);
    }

    @Test
    void columnAliasesCanBeReferencedInTheSameQuery() {
        assertAccepted("SELECT symbol, quantity * current_price AS worth FROM v_my_holdings ORDER BY worth DESC");
    }

    // ======================================================================================
    // Casts and literals
    // ======================================================================================

    @ParameterizedTest
    @ValueSource(strings = {
            // casts to catalog types turn names into object lookups (regclass), or reach internals (oid, xml)
            "SELECT 'users'::regclass FROM v_my_account",
            "SELECT CAST('users' AS regclass) FROM v_my_account",
            "SELECT 'pg_sleep'::regproc FROM v_my_account",
            "SELECT 1::oid FROM v_my_account",
            "SELECT '<a/>'::xml FROM v_my_account",
            "SELECT '{}'::json FROM v_my_account",
            "SELECT quantity::int[] FROM v_my_holdings",
            // B'' and X'' bit-string literals
            "SELECT B'1010' FROM v_my_account",
            "SELECT X'1F' FROM v_my_account",
            "SELECT * FROM v_my_holdings WHERE instrument_name LIKE 'a!%' ESCAPE '!'",
            "SELECT CURRENT_USER FROM v_my_account",
    })
    void rejectsUnsafeCastsAndLiteralForms(String sql) {
        assertThatThrownBy(() -> validator.validateAndWrap(sql)).isInstanceOf(QueryRejectedException.class);
    }

    // ======================================================================================
    // helpers
    // ======================================================================================

    private void assertAccepted(String sql) {
        assertThat(validator.validateAndWrap(sql)).as(sql)
                .startsWith("SELECT * FROM (").endsWith(") q LIMIT " + (SqlValidator.MAX_ROWS + 1));
    }

    private void assertRejected(String sql, Reason expected) {
        assertThatThrownBy(() -> validator.validateAndWrap(sql))
                .as(sql)
                .isInstanceOf(QueryRejectedException.class)
                .satisfies(e -> {
                    assertThat(((QueryRejectedException) e).getReason()).as(sql).isEqualTo(expected);
                    // the client only ever sees the generic message, never the rule or the SQL
                    assertThat(e.getMessage()).isEqualTo(
                            "The generated query was not safe to run; try rephrasing the question");
                });
    }
}
