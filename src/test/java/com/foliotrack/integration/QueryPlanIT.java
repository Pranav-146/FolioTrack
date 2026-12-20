package com.foliotrack.integration;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

// Query plans of the queries this phase added or depends on, on a seeded database (50,000 orders and 50,000 snapshots
// over 200 users, then VACUUM ANALYZE), so the planner chooses as it would with real volumes rather than "the table is
// tiny, scan it". The user the queries ask about is the heavy one: half of all rows are theirs, so a history window
// holds far more rows than the limit, which is the case the indexes are for. Each plan is printed and written to target/query-plans/phase2-explain.txt (quoted in the README), and the
// test fails if a hot query stops using its index.
class QueryPlanIT extends AbstractPostgresIT {

    private static final int USERS = 200;
    private static final int ROWS = 50_000;
    private static final Path REPORT = Path.of("target", "query-plans", "phase2-explain.txt");

    private static long userId;
    private static long instrumentId;
    private static long thinlyHeldInstrumentId;
    private static final String HOLDER_LOCK = "Price change: lock the instrument's holders (lockUsersHoldingInstrument)";

    // Called from the test, not @BeforeAll: a static @BeforeAll runs before the Spring context (and so Flyway) has
    // started, and this class may be the first to use the container
    private static void seed() {
        JdbcTemplate su = superuser();
        List<Long> ids = su.queryForList("""
                INSERT INTO users (name, email, cash_balance)
                SELECT 'Plan user ' || n, 'plan-' || n || '-' || gen_random_uuid() || '@example.com', 100000.00
                FROM generate_series(1, ?) AS n
                RETURNING id""", Long.class, USERS);
        ids.forEach(AbstractPostgresIT::trackUser);
        userId = ids.getFirst();
        instrumentId = su.queryForObject("SELECT id FROM instruments WHERE symbol = 'AAPL'", Long.class);

        // Orders spread over the users and a year, with valid combinations: FILLED SELLs carry realized P&L,
        // REJECTED orders a reason, every 10th order an idempotency key
        su.update("""
                INSERT INTO orders (user_id, instrument_id, side, quantity, price_at_execution, status, rejection_reason,
                                    created_at, realized_pnl, idempotency_key, request_hash)
                SELECT u.id, i.id, s.side, 1 + n % 9, 10.00 + n % 50, s.status,
                       CASE WHEN s.status = 'REJECTED' THEN 'Insufficient cash' END,
                       timestamptz '2026-01-01' + (n || ' minutes')::interval,
                       CASE WHEN s.status = 'FILLED' AND s.side = 'SELL' THEN (n % 21) - 10 END,
                       CASE WHEN n % 10 = 0 THEN 'plan-key-' || n END,
                       CASE WHEN n % 10 = 0 THEN md5(n::text) || md5(n::text) END
                FROM generate_series(1, ?) AS n
                CROSS JOIN LATERAL (SELECT CASE WHEN n % 2 = 0 THEN ?::bigint ELSE ?::bigint + n % ? END AS id) u
                CROSS JOIN LATERAL (SELECT id FROM instruments ORDER BY id OFFSET n % 10 LIMIT 1) i
                CROSS JOIN LATERAL (SELECT CASE WHEN n % 3 = 0 THEN 'SELL' ELSE 'BUY' END AS side,
                                           CASE WHEN n % 7 = 0 THEN 'REJECTED' ELSE 'FILLED' END AS status) s
                """, ROWS, userId, userId, USERS);
        su.update("""
                INSERT INTO portfolio_snapshots (user_id, taken_at, cash, market_value, cost_basis, realized_pnl, total_value)
                SELECT CASE WHEN n % 2 = 0 THEN ?::bigint ELSE ?::bigint + n % ? END,
                       timestamptz '2026-01-01' + (n || ' minutes')::interval,
                       90000.00, 10000.00 + n % 100, 9000.00, n % 50, 100000.00 + n % 100
                FROM generate_series(1, ?) AS n
                """, userId, userId, USERS, ROWS);
        // VACUUM too, not only ANALYZE: it sets the visibility map, without which no index-only scan is possible
        // (a long-running database is vacuumed by autovacuum; freshly bulk-loaded rows aren't yet)
        // Holdings: every user holds the 10 seeded instruments (2,000 rows), and 5 of them also hold one extra
        // instrument: the usual shape (many instruments, each held by a few users) for a price change's holder lookup
        thinlyHeldInstrumentId = su.queryForObject("""
                INSERT INTO instruments (symbol, name, current_price)
                VALUES ('P' || substr(md5(random()::text), 1, 9), 'Plan instrument', 50.00) RETURNING id""", Long.class);
        su.update("""
                INSERT INTO holdings (user_id, instrument_id, quantity, cost_basis, avg_cost)
                SELECT u.id, i.id, 10, 1000.00, 100.0000
                FROM unnest(?::bigint[]) AS u(id) CROSS JOIN instruments i WHERE i.id <> ?
                """, ids.toArray(Long[]::new), thinlyHeldInstrumentId);
        su.update("""
                INSERT INTO holdings (user_id, instrument_id, quantity, cost_basis, avg_cost)
                SELECT u.id, ?, 10, 1000.00, 100.0000 FROM unnest(?::bigint[]) AS u(id)
                """, thinlyHeldInstrumentId, ids.subList(0, 5).toArray(Long[]::new));
        // users too: the holder-lock plan joins it, and without fresh statistics the planner's row estimate for
        // users depends on when autovacuum last ran (other ITs register users first), so the plan could change
        su.execute("VACUUM ANALYZE users");
        su.execute("VACUUM ANALYZE holdings");
        su.execute("VACUUM ANALYZE orders");
        su.execute("VACUUM ANALYZE portfolio_snapshots");
    }

    @Test
    void hotQueriesUseTheirIndexes() throws IOException {
        seed();
        Map<String, String> plans = new LinkedHashMap<>();
        plans.put("Order history page (GET /api/me/orders)", explain("""
                SELECT o.*, i.symbol FROM orders o JOIN instruments i ON i.id = o.instrument_id
                WHERE o.user_id = %d ORDER BY o.created_at DESC, o.id DESC LIMIT 20 OFFSET 0""".formatted(userId)));
        plans.put("Snapshot history window (GET /api/me/portfolio/history)", explain("""
                SELECT * FROM portfolio_snapshots
                WHERE user_id = %d AND taken_at >= '2026-01-10' AND taken_at < '2026-02-10'
                ORDER BY taken_at DESC, id DESC LIMIT 501""".formatted(userId)));
        plans.put("Latest snapshot (duplicate check on every snapshot insert)", explain("""
                SELECT cash, market_value, cost_basis, realized_pnl FROM portfolio_snapshots
                WHERE user_id = %d ORDER BY taken_at DESC, id DESC LIMIT 1""".formatted(userId)));
        plans.put("Total realized P&L (portfolio and every snapshot)", explain("""
                SELECT COALESCE(SUM(realized_pnl), 0) FROM orders
                WHERE user_id = %d AND realized_pnl IS NOT NULL""".formatted(userId)));
        plans.put("Idempotency lookup (after the user lock)", explain("""
                SELECT * FROM orders WHERE user_id = %d AND idempotency_key = 'plan-key-%d'""".formatted(userId, USERS * 10)));
        plans.put(HOLDER_LOCK, explain("""
                SELECT u.id FROM users u
                WHERE u.id IN (SELECT h.user_id FROM holdings h WHERE h.instrument_id = %d)
                ORDER BY u.id FOR UPDATE""".formatted(thinlyHeldInstrumentId)));
        plans.put("V7 replay: the positions to replay (one-off migration)", explain("""
                SELECT DISTINCT user_id, instrument_id FROM orders WHERE status = 'FILLED' ORDER BY user_id, instrument_id"""));
        plans.put("V7 replay: one position's FILLED orders in time order (one-off migration)", explain("""
                SELECT id, side, quantity, price_at_execution FROM orders
                WHERE user_id = %d AND instrument_id = %d AND status = 'FILLED' ORDER BY created_at, id"""
                .formatted(userId, instrumentId)));

        StringBuilder report = new StringBuilder("Phase 2 query plans: PostgreSQL 16, ")
                .append(ROWS).append(" orders and ").append(ROWS).append(" snapshots over ").append(USERS)
                .append(" users (half of each belong to the user queried), 2005 holdings, after VACUUM ANALYZE\n");
        plans.forEach((name, plan) -> report.append("\n=== ").append(name).append(" ===\n").append(plan).append('\n'));
        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, report);
        System.out.println(report);

        // V1's (user_id, created_at DESC) index returns rows in created_at order; only rows sharing one timestamp
        // still need the id tie-break, which PostgreSQL does as an Incremental Sort of that small group
        assertThat(plans.get("Order history page (GET /api/me/orders)")).contains("idx_orders_user_created")
                .doesNotContain("Seq Scan");
        // V8's (user_id, taken_at DESC, id DESC) index matches the ORDER BY exactly: read the newest rows of the window
        // and stop at the limit, no sort at all, however many snapshots the window holds
        assertThat(plans.get("Snapshot history window (GET /api/me/portfolio/history)"))
                .contains("Index Scan using idx_portfolio_snapshots_user_taken").doesNotContain("Sort");
        assertThat(plans.get("Latest snapshot (duplicate check on every snapshot insert)"))
                .contains("Index Scan using idx_portfolio_snapshots_user_taken").doesNotContain("Sort");
        // V7's partial covering index: only this user's sells, answered from the index alone
        assertThat(plans.get("Total realized P&L (portfolio and every snapshot)"))
                .contains("Index Only Scan using idx_orders_user_realized_pnl");
        assertThat(plans.get("Idempotency lookup (after the user lock)")).contains("orders_user_idempotency_key_unique");
        // V8's holdings(instrument_id) index: read the 5 holders, not all 2,005 holdings
        assertThat(plans.get(HOLDER_LOCK)).contains("idx_holdings_instrument").doesNotContain("Seq Scan on holdings");
    }

    // ANALYZE runs the query for real timings; BUFFERS shows how many pages it touched
    private static String explain(String sql) {
        return String.join("\n", superuser().queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, String.class));
    }
}
