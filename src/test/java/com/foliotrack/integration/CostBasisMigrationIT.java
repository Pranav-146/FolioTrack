package com.foliotrack.integration;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// V7 rebuilds holdings.cost_basis and orders.realized_pnl from order history. Each test starts a database as it was
// before (V1..V5), writes a history straight into the tables, runs the new migrations, and compares the result with
// an ORACLE written here in plain BigDecimal, independently of both V7 and Holding.
// Migrations run as the superuser here: this is about the replay's arithmetic, not the role model.
class CostBasisMigrationIT {

    private static final Instant T0 = Instant.parse("2026-01-05T10:00:00Z");

    private record HistoryOrder(long id, long userId, long instrumentId, String side, int quantity, BigDecimal price,
                                String status, Instant createdAt) {
    }

    // ---------- the replay is exact ----------

    @Test
    void replayMatchesTheOracleToTheCent() {
        try (PostgreSQLContainer<?> db = FolioTrackDatabase.oldStyle()) {
            db.start();
            migrate(db, "5");
            JdbcTemplate su = FolioTrackDatabase.superuser(db);
            History history = new History(su);

            long u1 = history.user("u1");
            long u2 = history.user("u2");
            long u3 = history.user("u3");
            long p1 = history.instrument("P1", "40.00");
            long p2 = history.instrument("P2", "12.00");
            long p3 = history.instrument("P3", "9.00");

            // u1 / P1: prices that divide unevenly, several partial sales, a full sale, then a re-buy
            history.order(u1, p1, "BUY", 7, "33.33", "FILLED", 1);
            history.order(u1, p1, "BUY", 5, "12.47", "FILLED", 2);
            history.order(u1, p1, "SELL", 100, "31.00", "REJECTED", 3);   // ignored: moved nothing
            history.order(u1, p1, "SELL", 5, "30.00", "FILLED", 3);
            history.order(u1, p1, "SELL", 4, "31.11", "FILLED", 4);
            long fullSale = history.order(u1, p1, "SELL", 3, "29.99", "FILLED", 5);
            history.order(u1, p1, "BUY", 2, "50.01", "FILLED", 6);
            history.order(u1, p1, "SELL", 1, "60.00", "FILLED", 7);
            // u1 / P2: inserted out of time order (the SELL gets the lower id but happened later), then a BUY and a
            // SELL with the SAME timestamp, where only id order works (the other way round sells shares not yet held)
            history.order(u1, p2, "SELL", 2, "15.00", "FILLED", 9);
            history.order(u1, p2, "BUY", 3, "14.00", "FILLED", 8);
            history.order(u1, p2, "BUY", 10, "10.00", "FILLED", 10);
            history.order(u1, p2, "SELL", 10, "11.00", "FILLED", 10);
            // u2 / P1: 10.00 for 3 shares, sold one at a time: 3.33, then 6.67 / 2 = 3.335 -> 3.34 (a HALF_UP tie)
            history.order(u2, p1, "BUY", 1, "3.33", "FILLED", 1);
            history.order(u2, p1, "BUY", 1, "3.33", "FILLED", 2);
            history.order(u2, p1, "BUY", 1, "3.34", "FILLED", 3);
            long tieFirst = history.order(u2, p1, "SELL", 1, "5.00", "FILLED", 4);
            long tieSecond = history.order(u2, p1, "SELL", 1, "5.00", "FILLED", 5);
            // u2 / P3: a loss
            history.order(u2, p3, "BUY", 3, "10.00", "FILLED", 1);
            long loss = history.order(u2, p3, "SELL", 1, "9.00", "FILLED", 2);
            // u3: only a rejection, so no position at all
            history.order(u3, p3, "BUY", 999_999, "9.00", "REJECTED", 1);

            Oracle oracle = Oracle.replay(history.orders);
            // The holdings the old application left behind: right quantities, and a deliberately wrong avg_cost,
            // which proves the replay doesn't use it
            oracle.quantities.forEach((position, quantity) -> su.update(
                    "INSERT INTO holdings (user_id, instrument_id, quantity, avg_cost) VALUES (?, ?, ?, 1.00)",
                    position.get(0), position.get(1), quantity));

            migrate(db, "latest");

            // Hand-checked anchors, so the oracle itself is checked too
            assertThat(oracle.realized.get(fullSale)).isEqualByComparingTo("16.05");   // 89.97 - 73.92 (all that's left)
            assertThat(oracle.realized.get(tieFirst)).isEqualByComparingTo("1.67");    // 5.00 - 3.33
            assertThat(oracle.realized.get(tieSecond)).isEqualByComparingTo("1.66");   // 5.00 - 3.34
            assertThat(oracle.realized.get(loss)).isEqualByComparingTo("-1.00");
            assertThat(oracle.basis.get(List.of(u1, p1))).isEqualByComparingTo("50.01");
            assertThat(oracle.basis.get(List.of(u2, p1))).isEqualByComparingTo("3.33");

            // Every holding: the exact reconstructed basis, and avg_cost derived from it at 4 dp
            List<Map<String, Object>> holdings = su.queryForList(
                    "SELECT user_id, instrument_id, quantity, cost_basis, avg_cost FROM holdings ORDER BY id");
            assertThat(holdings).hasSize(oracle.quantities.size());
            for (Map<String, Object> holding : holdings) {
                List<Long> position = List.of((Long) holding.get("user_id"), (Long) holding.get("instrument_id"));
                BigDecimal basis = oracle.basis.get(position);
                assertThat((BigDecimal) holding.get("cost_basis")).as("basis %s", position).isEqualTo(basis);
                assertThat((BigDecimal) holding.get("avg_cost")).as("avg %s", position).isEqualTo(
                        basis.divide(BigDecimal.valueOf((Integer) holding.get("quantity")), 4, RoundingMode.HALF_UP));
            }
            // Every order: realized P&L on FILLED SELLs exactly as the oracle says, NULL everywhere else
            for (HistoryOrder order : history.orders) {
                BigDecimal stored = su.queryForObject("SELECT realized_pnl FROM orders WHERE id = ?", BigDecimal.class,
                        order.id());
                assertThat(stored).as("order %d", order.id()).isEqualTo(oracle.realized.get(order.id()));
            }
            // The constraints added after the replay accept the reconstructed data and stay in force
            assertThatThrownBy(() -> su.update("UPDATE holdings SET avg_cost = avg_cost + 0.0001 WHERE user_id = ?", u1))
                    .hasMessageContaining("holdings_avg_cost_derived_check");
            assertThatThrownBy(() -> su.update("UPDATE orders SET realized_pnl = 1 WHERE side = 'BUY' AND user_id = ?", u1))
                    .hasMessageContaining("orders_realized_pnl_check");
        }
    }

    // ---------- a history that disagrees with the stored state stops the migration ----------

    @Test
    void inconsistentHistoryFailsTheMigrationWithAClearMessageAndChangesNothing() {
        try (PostgreSQLContainer<?> db = FolioTrackDatabase.oldStyle()) {
            db.start();
            migrate(db, "5");
            JdbcTemplate su = FolioTrackDatabase.superuser(db);
            History history = new History(su);
            long user = history.user("corrupt");
            long instrument = history.instrument("P9", "10.00");
            long buy = history.order(user, instrument, "BUY", 3, "10.00", "FILLED", 1);
            // History says 3 shares; the holding says 2
            su.update("INSERT INTO holdings (user_id, instrument_id, quantity, avg_cost) VALUES (?, ?, 2, 10.00)",
                    user, instrument);

            assertThatThrownBy(() -> migrate(db, "latest"))
                    .isInstanceOf(FlywayException.class)
                    .hasMessageContaining("V7 replay mismatch: user %d instrument %d: history gives 3 shares but holdings has 2"
                            .formatted(user, instrument));
            // V7 ran in one transaction and rolled back completely: no new column, nothing recorded past V6
            assertThat(columnExists(su, "holdings", "cost_basis")).isFalse();
            assertThat(appliedVersion(su)).isEqualTo("6");

            // Fixed, the next problem is reported: a cash movement that doesn't match the order
            su.update("UPDATE holdings SET quantity = 3 WHERE user_id = ?", user);
            su.update("UPDATE transactions SET amount = 29.99 WHERE order_id = ?", buy);
            assertThatThrownBy(() -> migrate(db, "latest"))
                    .hasMessageContaining("FILLED BUY order %d should have moved 30.00 but has 1 transaction(s) (type BUY, amount 29.99)"
                            .formatted(buy));

            // Once the data is consistent, the same migration succeeds
            su.update("UPDATE transactions SET amount = 30.00 WHERE order_id = ?", buy);
            migrate(db, "latest");
            assertThat(su.queryForObject("SELECT cost_basis FROM holdings WHERE user_id = ?", BigDecimal.class, user))
                    .isEqualTo("30.00");
            assertThat(appliedVersion(su)).isEqualTo("9");
        }
    }

    @Test
    void sellingSharesTheHistoryNeverBoughtFailsTheMigration() {
        try (PostgreSQLContainer<?> db = FolioTrackDatabase.oldStyle()) {
            db.start();
            migrate(db, "5");
            JdbcTemplate su = FolioTrackDatabase.superuser(db);
            History history = new History(su);
            long user = history.user("oversold");
            long instrument = history.instrument("P8", "10.00");
            history.order(user, instrument, "BUY", 1, "10.00", "FILLED", 1);
            long sell = history.order(user, instrument, "SELL", 2, "10.00", "FILLED", 2);

            assertThatThrownBy(() -> migrate(db, "latest"))
                    .hasMessageContaining("V7 replay: order %d sells 2 shares of instrument %d but user %d held only 1"
                            .formatted(sell, instrument, user));
        }
    }

    // ---------- helpers ----------

    private static void migrate(PostgreSQLContainer<?> db, String target) {
        Flyway.configure()
                .dataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword())
                .locations("classpath:db/migration")
                .placeholders(Map.of("readonly_password", FolioTrackDatabase.READONLY_PASSWORD))
                .target(target)
                .skipDefaultCallbacks(true)
                .load()
                .migrate();
    }

    private static boolean columnExists(JdbcTemplate su, String table, String column) {
        return su.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name = ? AND column_name = ?",
                Integer.class, table, column) > 0;
    }

    private static String appliedVersion(JdbcTemplate su) {
        return su.queryForObject("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank DESC LIMIT 1",
                String.class);
    }

    // Writes rows the way the old application did: an order, and for a FILLED one its transaction
    private static final class History {
        private final JdbcTemplate su;
        private final List<HistoryOrder> orders = new ArrayList<>();

        History(JdbcTemplate su) {
            this.su = su;
        }

        long user(String name) {
            return su.queryForObject("INSERT INTO users (name, email, cash_balance) VALUES (?, ?, 100000.00) RETURNING id",
                    Long.class, name, name + "@history.test");
        }

        long instrument(String symbol, String price) {
            return su.queryForObject("INSERT INTO instruments (symbol, name, current_price) VALUES (?, ?, ?) RETURNING id",
                    Long.class, symbol, symbol, new BigDecimal(price));
        }

        // minute: when it happened, in minutes after T0 (so the insertion order can differ from the time order)
        long order(long userId, long instrumentId, String side, int quantity, String price, String status, int minute) {
            BigDecimal priceValue = new BigDecimal(price);
            Instant createdAt = T0.plusSeconds(60L * minute);
            long id = su.queryForObject("""
                    INSERT INTO orders (user_id, instrument_id, side, quantity, price_at_execution, status,
                                        rejection_reason, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id""", Long.class,
                    userId, instrumentId, side, quantity, priceValue, status,
                    status.equals("REJECTED") ? "Insufficient funds or shares" : null, Timestamp.from(createdAt));
            if (status.equals("FILLED")) {
                su.update("INSERT INTO transactions (user_id, order_id, type, amount, created_at) VALUES (?, ?, ?, ?, ?)",
                        userId, id, side, priceValue.multiply(BigDecimal.valueOf(quantity)), Timestamp.from(createdAt));
            }
            orders.add(new HistoryOrder(id, userId, instrumentId, side, quantity, priceValue, status, createdAt));
            return id;
        }
    }

    // The specification, implemented a second time on its own: replay each position's FILLED orders by
    // (created_at, id); buys add price x qty; a partial sale releases basis x sold / held rounded HALF_UP to cents;
    // a full sale releases everything; realized = proceeds - released.
    private static final class Oracle {
        final Map<List<Long>, Integer> quantities = new LinkedHashMap<>();
        final Map<List<Long>, BigDecimal> basis = new HashMap<>();
        final Map<Long, BigDecimal> realized = new HashMap<>();

        static Oracle replay(List<HistoryOrder> orders) {
            Oracle oracle = new Oracle();
            List<HistoryOrder> filled = orders.stream()
                    .filter(order -> order.status().equals("FILLED"))
                    .sorted(Comparator.comparing(HistoryOrder::createdAt).thenComparing(HistoryOrder::id))
                    .toList();
            Map<List<Long>, Integer> held = new HashMap<>();
            for (HistoryOrder order : filled) {
                List<Long> position = List.of(order.userId(), order.instrumentId());
                int shares = held.getOrDefault(position, 0);
                BigDecimal cost = oracle.basis.getOrDefault(position, BigDecimal.ZERO.setScale(2));
                BigDecimal amount = order.price().multiply(BigDecimal.valueOf(order.quantity()));
                if (order.side().equals("BUY")) {
                    held.put(position, shares + order.quantity());
                    oracle.basis.put(position, cost.add(amount));
                } else {
                    BigDecimal released = order.quantity() == shares ? cost
                            : cost.multiply(BigDecimal.valueOf(order.quantity()))
                                  .divide(BigDecimal.valueOf(shares), 2, RoundingMode.HALF_UP);
                    held.put(position, shares - order.quantity());
                    oracle.basis.put(position, cost.subtract(released));
                    oracle.realized.put(order.id(), amount.subtract(released));
                }
            }
            held.forEach((position, shares) -> {
                if (shares > 0) {
                    oracle.quantities.put(position, shares);
                }
            });
            return oracle;
        }
    }
}
