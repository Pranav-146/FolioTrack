package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// Many orders for ONE user, all released at the same instant, through the real HTTP stack and real PostgreSQL.
// Each order reads the balance or the holding, decides, and writes; without the user-row lock (SELECT ... FOR UPDATE)
// two of them could read the same balance or share count, both decide "enough", and together spend or sell more than
// there is. The lock makes them run one after another, so exactly as many fill as the account can pay for.
//
// The expected numbers are computed from the arrangement (floor(cash / price)), not hard-coded per repetition, and the
// final state is checked from three sides: the responses, the API, and the rows in the database.
class ConcurrentOrdersIT extends AbstractPostgresIT {

    private static final BigDecimal STARTING_CASH = new BigDecimal("100000.00");
    private static final int PARALLEL = 20;

    // 20 parallel BUY 1 at a price where only 14 are affordable (7000.00 + a few cents per repetition)
    @RepeatedTest(3)
    void concurrentBuysNeverSpendMoreThanTheCashAvailable(RepetitionInfo repetition) throws Exception {
        TestUser user = registerUser();
        BigDecimal price = new BigDecimal("7000.00").add(new BigDecimal(repetition.getCurrentRepetition())
                .multiply(new BigDecimal("0.37")));
        String symbol = createInstrument(price.toPlainString());
        int affordable = STARTING_CASH.divide(price, 0, RoundingMode.DOWN).intValueExact();
        assertThat(affordable).as("arrangement: fewer affordable than sent").isEqualTo(14);

        List<JsonNode> orders = createdBodies(allAtOnce(Collections.nCopies(PARALLEL,
                () -> placeOrder(user, symbol, "BUY", 1))));

        assertThat(orders).filteredOn(o -> o.get("status").asText().equals("FILLED")).hasSize(affordable);
        assertThat(orders).filteredOn(o -> o.get("status").asText().equals("REJECTED")).hasSize(PARALLEL - affordable)
                .allSatisfy(o -> assertThat(o.get("rejectionReason").asText()).startsWith("Insufficient cash"));

        BigDecimal expectedCash = STARTING_CASH.subtract(price.multiply(BigDecimal.valueOf(affordable)));
        BigDecimal dbCash = superuser().queryForObject("SELECT cash_balance FROM users WHERE id = ?",
                BigDecimal.class, user.id());
        assertThat(dbCash).isEqualByComparingTo(expectedCash).isNotNegative();
        assertThat(portfolio(user).get("cashBalance").decimalValue()).isEqualByComparingTo(expectedCash);
        // The money that left the account is exactly the sum of the recorded purchases
        BigDecimal spent = superuser().queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM transactions WHERE user_id = ? AND type = 'BUY'",
                BigDecimal.class, user.id());
        assertThat(STARTING_CASH.subtract(dbCash)).isEqualByComparingTo(spent);
        assertThat(holdingQuantity(user, symbol)).isEqualTo(affordable);
        assertThat(count("orders", user)).isEqualTo(PARALLEL);
        assertThat(count("transactions", user)).isEqualTo(affordable);
    }

    // 10 shares held, 20 parallel SELL 1 after the price moved: exactly 10 fill, the position closes, nothing goes
    // below zero, and the realized P&L is exactly the price move on 10 shares
    @RepeatedTest(3)
    void concurrentSellsNeverSellMoreThanIsHeld(RepetitionInfo repetition) throws Exception {
        TestUser user = registerUser();
        String buyPrice = "33.3" + repetition.getCurrentRepetition();
        String sellPrice = "41.0" + repetition.getCurrentRepetition();
        String symbol = createInstrument(buyPrice);
        filled(placeOrder(user, symbol, "BUY", 10));
        assertThat(setPrice(adminToken(), symbol, sellPrice).getStatusCode()).isEqualTo(HttpStatus.OK);

        List<JsonNode> orders = createdBodies(allAtOnce(Collections.nCopies(PARALLEL,
                () -> placeOrder(user, symbol, "SELL", 1))));

        assertThat(orders).filteredOn(o -> o.get("status").asText().equals("FILLED")).hasSize(10);
        assertThat(orders).filteredOn(o -> o.get("status").asText().equals("REJECTED")).hasSize(PARALLEL - 10)
                .allSatisfy(o -> assertThat(o.get("rejectionReason").asText()).startsWith("Insufficient holdings"));
        // Closed position: the row is gone (the table can't hold 0 or less), and the API shows nothing
        assertThat(holdingQuantity(user, symbol)).isZero();
        assertThat(portfolio(user).get("holdings")).isEmpty();

        BigDecimal ten = BigDecimal.TEN;
        BigDecimal expectedRealized = new BigDecimal(sellPrice).subtract(new BigDecimal(buyPrice)).multiply(ten);
        BigDecimal realized = superuser().queryForObject(
                "SELECT SUM(realized_pnl) FROM orders WHERE user_id = ? AND side = 'SELL' AND status = 'FILLED'",
                BigDecimal.class, user.id());
        assertThat(realized).isEqualByComparingTo(expectedRealized);
        assertThat(portfolio(user).get("totalRealizedPnl").decimalValue()).isEqualByComparingTo(expectedRealized);
        assertThat(portfolio(user).get("cashBalance").decimalValue()).isEqualByComparingTo(
                STARTING_CASH.subtract(new BigDecimal(buyPrice).multiply(ten)).add(new BigDecimal(sellPrice).multiply(ten)));
        assertThat(count("transactions", user)).isEqualTo(1 + 10);
    }

    // Lots that don't divide the position: SELL 3 against 10 held can fill only 3 times, leaving 1 share whose basis
    // is what the three partial sales did not release
    @RepeatedTest(3)
    void concurrentPartialSellsStopAtTheLastWholeLot(RepetitionInfo repetition) throws Exception {
        TestUser user = registerUser();
        String symbol = createInstrument("7.7" + repetition.getCurrentRepetition());
        filled(placeOrder(user, symbol, "BUY", 10));

        List<JsonNode> orders = createdBodies(allAtOnce(Collections.nCopies(PARALLEL,
                () -> placeOrder(user, symbol, "SELL", 3))));

        assertThat(orders).filteredOn(o -> o.get("status").asText().equals("FILLED")).hasSize(3);
        assertThat(holdingQuantity(user, symbol)).isEqualTo(1);
        // Every cent of the original basis is either still on the holding or was released by a sale
        JsonNode portfolio = portfolio(user);
        BigDecimal conserved = portfolio.get("cashBalance").decimalValue()
                .add(portfolio.get("totalCostBasis").decimalValue())
                .subtract(portfolio.get("totalRealizedPnl").decimalValue());
        assertThat(conserved).isEqualByComparingTo(STARTING_CASH);
    }

    // Every request must have been answered 201 (FILLED or REJECTED are both business outcomes); a 409/500 would mean
    // two orders collided instead of queueing on the lock
    private List<JsonNode> createdBodies(List<ResponseEntity<String>> responses) {
        return responses.stream().map(response -> {
            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.CREATED);
            return json(response);
        }).toList();
    }

    private static int holdingQuantity(TestUser user, String symbol) {
        return superuser().queryForObject("""
                SELECT COALESCE(SUM(h.quantity), 0) FROM holdings h JOIN instruments i ON i.id = h.instrument_id
                WHERE h.user_id = ? AND i.symbol = ?""", Integer.class, user.id(), symbol);
    }

    private static int count(String table, TestUser user) {
        return superuser().queryForObject("SELECT count(*) FROM " + table + " WHERE user_id = ?", Integer.class,
                user.id());
    }
}
