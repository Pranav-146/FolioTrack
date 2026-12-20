package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

// The portfolio endpoint reads cash, holdings and realized P&L with separate statements in ONE REPEATABLE READ
// transaction. This reads it in a loop while orders for the same user commit concurrently, and checks every response
// is a state that really existed.
//
// The invariant: with only buys and sells, cash + total cost basis - total realized P&L never changes (a buy moves
// price x qty from cash into basis; a sale moves the proceeds into cash, the released basis out of basis, and the
// difference into realized P&L). It holds at every commit, whatever the prices. A read that mixed two commits, such
// as the cash from before an order with the holdings from after it, breaks it.
class PortfolioConsistencyIT extends AbstractPostgresIT {

    private static final BigDecimal STARTING_CASH = new BigDecimal("100000.00");
    private static final int WRITERS = 4;
    private static final int ORDERS_PER_WRITER = 40;

    @Test
    void everyPortfolioReadIsAStateThatExisted() throws Exception {
        TestUser user = registerUser();
        // Prices that divide unevenly, so partial sales round
        String a = createInstrument("7.77");
        String b = createInstrument("3.33");
        filled(placeOrder(user, a, "BUY", 60));
        filled(placeOrder(user, b, "BUY", 60));

        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicInteger finishedWriters = new AtomicInteger();
        List<Callable<List<String>>> tasks = new ArrayList<>();
        // Writers: random buys and sells (seeded, so reproducible); the last one to finish stops the readers
        for (int w = 0; w < WRITERS; w++) {
            Random random = new Random(42 + w);
            tasks.add(() -> {
                try {
                    for (int i = 0; i < ORDERS_PER_WRITER; i++) {
                        String symbol = random.nextBoolean() ? a : b;
                        String side = random.nextBoolean() ? "BUY" : "SELL";
                        ResponseEntity<String> order = placeOrder(user, symbol, side, 1 + random.nextInt(7));
                        assertThat(order.getStatusCode().value()).as(order.getBody()).isEqualTo(201);
                    }
                    return List.of();
                } finally {
                    if (finishedWriters.incrementAndGet() == WRITERS) {
                        writing.set(false);
                    }
                }
            });
        }
        // Readers: one per writer, each looping until the writers are done; returns its read count and broken reads
        for (int r = 0; r < WRITERS; r++) {
            tasks.add(() -> {
                List<String> broken = new ArrayList<>();
                int reads = 0;
                do {
                    JsonNode portfolio = portfolio(user);
                    reads++;
                    BigDecimal conserved = portfolio.get("cashBalance").decimalValue()
                            .add(portfolio.get("totalCostBasis").decimalValue())
                            .subtract(portfolio.get("totalRealizedPnl").decimalValue());
                    if (conserved.compareTo(STARTING_CASH) != 0) {
                        broken.add(portfolio.toString());
                    }
                } while (writing.get());
                return List.of("reads=" + reads, String.join("\n", broken));
            });
        }
        List<List<String>> results = allAtOnce(tasks);

        int totalReads = 0;
        for (List<String> result : results.subList(WRITERS, results.size())) {
            totalReads += Integer.parseInt(result.get(0).substring("reads=".length()));
            assertThat(result.get(1)).as("reads that mixed two commits").isEmpty();
        }
        assertThat(totalReads).as("the readers actually overlapped the writers").isGreaterThan(WRITERS * 5);
        // And the final state too
        JsonNode end = portfolio(user);
        assertThat(end.get("cashBalance").decimalValue().add(end.get("totalCostBasis").decimalValue())
                .subtract(end.get("totalRealizedPnl").decimalValue())).isEqualByComparingTo(STARTING_CASH);
    }
}
