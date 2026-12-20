package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.foliotrack.repository.PortfolioSnapshotRepository;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

// Portfolio snapshots on real PostgreSQL: one per real event and none otherwise, each equal to the portfolio at that
// moment, and price changes racing orders for the same users without deadlocks or inconsistent snapshots.
class PortfolioSnapshotIT extends AbstractPostgresIT {

    private static final BigDecimal STARTING_CASH = new BigDecimal("100000.00");

    @Autowired
    private PortfolioSnapshotRepository snapshotRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void oneSnapshotPerEventThatChangesThePortfolioAndNoneOtherwise() {
        String admin = adminToken();
        String held = createInstrument("10.00");
        String other = createInstrument("20.00");

        TestUser user = registerUser();
        assertSnapshotCount(user, 1);                           // opening balance at registration
        assertLatestSnapshotMatchesThePortfolio(user);

        filled(placeOrder(user, held, "BUY", 10));
        assertSnapshotCount(user, 2);
        assertLatestSnapshotMatchesThePortfolio(user);

        assertThat(json(placeOrder(user, held, "SELL", 100)).get("status").asText()).isEqualTo("REJECTED");
        assertSnapshotCount(user, 2);                           // rejected: nothing changed

        assertThat(setPrice(admin, held, "12.00").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertSnapshotCount(user, 3);                           // the held instrument moved
        assertLatestSnapshotMatchesThePortfolio(user);

        setPrice(admin, held, "12.00");
        assertSnapshotCount(user, 3);                           // same price: no movement

        setPrice(admin, other, "21.00");
        assertSnapshotCount(user, 3);                           // not held by this user

        JsonNode sale = filled(placeOrder(user, held, "SELL", 4));
        assertThat(sale.get("realizedPnl").decimalValue()).isEqualByComparingTo("8.00"); // 4 x 12.00 - 4 x 10.00
        assertSnapshotCount(user, 4);
        Map<String, Object> latest = snapshotsOf(user.id()).getLast();
        assertThat((BigDecimal) latest.get("realized_pnl")).isEqualByComparingTo("8.00");
        assertThat((BigDecimal) latest.get("cost_basis")).isEqualByComparingTo("60.00");
        assertThat((BigDecimal) latest.get("market_value")).isEqualByComparingTo("72.00");
        assertLatestSnapshotMatchesThePortfolio(user);
    }

    @Test
    void priceChangeSnapshotsEachHolderExactlyOnceAndNobodyElse() {
        String instrument = createInstrument("5.00");
        String unrelated = createInstrument("5.00");
        TestUser holderA = registerUser();
        TestUser holderB = registerUser();
        TestUser bystander = registerUser();
        filled(placeOrder(holderA, instrument, "BUY", 3));
        filled(placeOrder(holderB, instrument, "BUY", 7));
        filled(placeOrder(bystander, unrelated, "BUY", 1));

        assertThat(setPrice(adminToken(), instrument, "6.50").getStatusCode()).isEqualTo(HttpStatus.OK);

        assertSnapshotCount(holderA, 3);
        assertSnapshotCount(holderB, 3);
        assertSnapshotCount(bystander, 2);
        assertLatestSnapshotMatchesThePortfolio(holderA);
        assertLatestSnapshotMatchesThePortfolio(holderB);
        assertThat((BigDecimal) snapshotsOf(holderB.id()).getLast().get("market_value")).isEqualByComparingTo("45.50");
    }

    // The duplicate guard in the INSERT itself: recording a state equal to the latest snapshot adds nothing
    @Test
    void recordingAnUnchangedPortfolioAddsNoDuplicate() {
        TestUser user = registerUser();

        Integer inserted = transactionTemplate.execute(status -> snapshotRepository.recordFor(List.of(user.id())));
        Integer again = transactionTemplate.execute(status -> snapshotRepository.recordFor(List.of(user.id())));

        assertThat(inserted).isZero();
        assertThat(again).isZero();
        assertSnapshotCount(user, 1);
    }

    // Price changes and orders for the SAME users at the same time, released together. With the lock order
    // (instrument, then users by id) nothing can deadlock: PostgreSQL would abort one side with 40P01 and that
    // request would fail with a 500. Every request must succeed, and every snapshot must be a real state: for
    // buy/sell-only users, cash + cost basis - realized P&L is always exactly the starting cash.
    // Newcomers buy into the instruments DURING the price changes: without the instrument lock (FOR SHARE in the
    // order, FOR NO KEY UPDATE in the price change) a price change could miss a holder whose order hadn't
    // committed yet, leaving that holder's latest snapshot at the old price.
    @RepeatedTest(5)
    void concurrentPriceChangesAndOrdersForTheSameUsersNeverDeadlock(RepetitionInfo repetition) throws Exception {
        String admin = adminToken();
        String a = createInstrument("10.00");
        String b = createInstrument("20.00");
        List<TestUser> holders = List.of(registerUser(), registerUser(), registerUser());
        for (TestUser user : holders) {
            filled(placeOrder(user, a, "BUY", 20));
            filled(placeOrder(user, b, "BUY", 20));
        }
        List<TestUser> newcomers = List.of(registerUser(), registerUser(), registerUser(), registerUser());

        List<Callable<ResponseEntity<String>>> work = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String price = "%d.%02d".formatted(10 + i, repetition.getCurrentRepetition());
            work.add(() -> setPrice(admin, a, price));
            work.add(() -> setPrice(admin, b, price));
        }
        for (TestUser user : holders) {
            for (int i = 0; i < 4; i++) {
                String symbol = i % 2 == 0 ? a : b;
                String side = i < 2 ? "SELL" : "BUY";
                work.add(() -> placeOrder(user, symbol, side, 1));
            }
        }
        for (TestUser user : newcomers) {
            work.add(() -> placeOrder(user, a, "BUY", 2));
            work.add(() -> placeOrder(user, b, "BUY", 3));
        }
        List<TestUser> users = new ArrayList<>(holders);
        users.addAll(newcomers);

        List<ResponseEntity<String>> responses = allAtOnce(work);

        for (ResponseEntity<String> response : responses) {
            assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
        }
        for (TestUser user : users) {
            assertLatestSnapshotMatchesThePortfolio(user);
            for (Map<String, Object> snapshot : snapshotsOf(user.id())) {
                BigDecimal cash = (BigDecimal) snapshot.get("cash");
                BigDecimal costBasis = (BigDecimal) snapshot.get("cost_basis");
                BigDecimal realized = (BigDecimal) snapshot.get("realized_pnl");
                assertThat(cash.add(costBasis).subtract(realized)).as("snapshot %s", snapshot)
                        .isEqualByComparingTo(STARTING_CASH);
            }
            assertNoConsecutiveDuplicates(user);
        }
    }

    // The race the instrument lock exists for, made deterministic. A newcomer's BUY is parked (by a test-only
    // trigger waiting on an advisory lock the test holds) at its snapshot INSERT: cash, holding and order are
    // written but not committed. Now the price moves.
    //   - With the lock order, the order holds the instrument FOR SHARE, so the price change waits; once the order
    //     commits, the price change sees the newcomer as a holder and snapshots them at the new price.
    //   - Without it, the price change can't see the uncommitted holding, commits without the newcomer, and the
    //     newcomer's latest snapshot keeps the old price for good.
    // Waiting is by condition (pg_locks / pg_stat_activity), never by time.
    @Test
    void priceChangeWaitsForAnInFlightOrderSoItsNewHolderGetsTheNewPrice() throws Exception {
        String admin = adminToken();
        String symbol = createInstrument("10.00");
        TestUser newcomer = registerUser();
        long advisoryKey = 900_000L + newcomer.id();
        String trigger = "it_park_" + newcomer.id();
        superuser().execute("""
                CREATE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_advisory_xact_lock(%2$d);
                    RETURN NEW;
                END $$;
                CREATE TRIGGER %1$s BEFORE INSERT ON portfolio_snapshots
                    FOR EACH ROW WHEN (NEW.user_id = %3$d) EXECUTE FUNCTION %1$s();
                """.formatted(trigger, advisoryKey, newcomer.id()));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection gate = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            gate.createStatement().execute("SELECT pg_advisory_lock(" + advisoryKey + ")");

            Future<ResponseEntity<String>> order = pool.submit(() -> placeOrder(newcomer, symbol, "BUY", 5));
            awaitCondition("the order is parked at its snapshot", () -> superuser().queryForObject(
                    "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted AND objid = ?",
                    Integer.class, advisoryKey) == 1);

            Future<ResponseEntity<String>> priceChange = pool.submit(() -> setPrice(admin, symbol, "11.00"));
            awaitCondition("the price change has either finished or is waiting for a lock", () -> priceChange.isDone()
                    || superuser().queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                    + "AND query LIKE '%FOR NO KEY UPDATE%'", Integer.class) == 1);
            boolean priceChangeFinishedFirst = priceChange.isDone();

            gate.createStatement().execute("SELECT pg_advisory_unlock(" + advisoryKey + ")");
            filled(order.get(60, TimeUnit.SECONDS));
            assertThat(priceChange.get(60, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);

            assertThat(priceChangeFinishedFirst).as("the price change must wait for the in-flight order").isFalse();
            assertLatestSnapshotMatchesThePortfolio(newcomer);
            assertThat((BigDecimal) snapshotsOf(newcomer.id()).getLast().get("market_value")).isEqualByComparingTo("55.00");
        } finally {
            pool.shutdownNow();
            superuser().execute("DROP TRIGGER %1$s ON portfolio_snapshots; DROP FUNCTION %1$s();".formatted(trigger));
        }
    }

    // ---------- GET /api/me/portfolio/history ----------

    @Test
    void historyReturnsTheMostRecentPointsOldestFirstWithinTheLimit() {
        TestUser user = registerUser();
        String instrument = createInstrument("1.00");
        for (int i = 0; i < 5; i++) {
            filled(placeOrder(user, instrument, "BUY", 1));
        }
        List<Map<String, Object>> all = snapshotsOf(user.id());
        assertThat(all).hasSize(6);

        JsonNode everything = json(get("/api/me/portfolio/history", user.token()));
        assertThat(everything.get("truncated").asBoolean()).isFalse();
        assertThat(takenAt(everything)).containsExactlyElementsOf(all.stream().map(PortfolioSnapshotIT::takenAt).toList());
        assertThat(everything.at("/points/0/cash").decimalValue()).isEqualByComparingTo(STARTING_CASH);
        assertThat(everything.at("/points/5/costBasis").decimalValue()).isEqualByComparingTo("5.00");

        JsonNode latestThree = json(get("/api/me/portfolio/history?limit=3", user.token()));
        assertThat(latestThree.get("truncated").asBoolean()).isTrue();
        assertThat(takenAt(latestThree)).containsExactlyElementsOf(
                all.subList(3, 6).stream().map(PortfolioSnapshotIT::takenAt).toList());
    }

    @Test
    void historyWindowIsHalfOpenAndValidated() {
        TestUser user = registerUser();
        Instant registeredAt = takenAt(snapshotsOf(user.id()).getFirst());

        JsonNode endingAtIt = json(get("/api/me/portfolio/history?to=" + registeredAt, user.token()));
        JsonNode startingAtIt = json(get("/api/me/portfolio/history?from=" + registeredAt, user.token()));
        ResponseEntity<String> reversed = get("/api/me/portfolio/history?from=" + registeredAt + "&to="
                + registeredAt.minusSeconds(1), user.token());
        ResponseEntity<String> tooMany = get("/api/me/portfolio/history?limit=2001", user.token());

        assertThat(endingAtIt.get("points")).isEmpty();          // "to" is exclusive
        assertThat(startingAtIt.get("points")).hasSize(1);       // "from" is inclusive
        assertThat(reversed.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(reversed).get("message").asText()).isEqualTo("from must be before to");
        assertThat(tooMany.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void historyIsOnlyEverTheCallersOwn() {
        TestUser alice = registerUser();
        TestUser bob = registerUser();
        filled(placeOrder(bob, createInstrument("1.00"), "BUY", 1));

        JsonNode aliceHistory = json(get("/api/me/portfolio/history?userId=" + bob.id(), alice.token()));

        assertThat(aliceHistory.get("points")).hasSize(1);
        assertThat(aliceHistory.at("/points/0/costBasis").decimalValue()).isEqualByComparingTo("0.00");
    }

    // ---------- helpers ----------

    // Re-checks the condition until it holds; a deadline turns a hang into a clear failure
    private static void awaitCondition(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting until " + description);
            }
            Thread.onSpinWait();
        }
    }

    private static void assertSnapshotCount(TestUser user, int expected) {
        assertThat(snapshotsOf(user.id())).hasSize(expected);
    }

    private void assertLatestSnapshotMatchesThePortfolio(TestUser user) {
        JsonNode portfolio = portfolio(user);
        Map<String, Object> latest = snapshotsOf(user.id()).getLast();
        assertThat((BigDecimal) latest.get("cash")).isEqualByComparingTo(portfolio.get("cashBalance").decimalValue());
        assertThat((BigDecimal) latest.get("market_value"))
                .isEqualByComparingTo(portfolio.get("totalMarketValue").decimalValue());
        assertThat((BigDecimal) latest.get("cost_basis")).isEqualByComparingTo(portfolio.get("totalCostBasis").decimalValue());
        assertThat((BigDecimal) latest.get("realized_pnl"))
                .isEqualByComparingTo(portfolio.get("totalRealizedPnl").decimalValue());
        assertThat((BigDecimal) latest.get("total_value")).isEqualByComparingTo(portfolio.get("totalValue").decimalValue());
    }

    private static void assertNoConsecutiveDuplicates(TestUser user) {
        Integer duplicates = superuser().queryForObject("""
                SELECT count(*) FROM (
                    SELECT cash, market_value, cost_basis, realized_pnl,
                           lag(cash) OVER w AS prev_cash, lag(market_value) OVER w AS prev_mv,
                           lag(cost_basis) OVER w AS prev_cb, lag(realized_pnl) OVER w AS prev_rp
                    FROM portfolio_snapshots WHERE user_id = ?
                    WINDOW w AS (ORDER BY taken_at, id)) s
                WHERE cash = prev_cash AND market_value = prev_mv AND cost_basis = prev_cb AND realized_pnl = prev_rp
                """, Integer.class, user.id());
        assertThat(duplicates).isZero();
    }

    private static Instant takenAt(Map<String, Object> snapshot) {
        return ((Timestamp) snapshot.get("taken_at")).toInstant();
    }

    private static List<Instant> takenAt(JsonNode history) {
        List<Instant> instants = new ArrayList<>();
        history.get("points").forEach(point -> instants.add(Instant.parse(point.get("takenAt").asText())));
        return instants;
    }
}
