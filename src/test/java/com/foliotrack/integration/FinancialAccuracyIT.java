package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

// Long, seeded, random trading through the real API and database, checked step by step against an independent
// oracle: a few lines of BigDecimal arithmetic written here from the published rules, sharing no code with the app.
//
// The rules the oracle implements (README "Exact cost basis"):
//   BUY  q at p:   rejected if cash < p*q; else cash -= p*q, basis += p*q, qty += q
//   SELL q at p:   rejected if held < q;   else released = basis (full sale) or basis*q/held HALF_UP to cents,
//                  realized = p*q - released, cash += p*q, basis -= released, qty -= q
//   avg cost  = basis / qty, HALF_UP to 4 dp;  market value = qty * current price;  unrealized = market value - basis
//
// The invariant, asserted at every checkpoint (it holds whatever the prices did, because prices never move money):
//   cash + SUM(cost basis of open positions) - SUM(realized P&L of all sales) == starting cash
// i.e. every cent that left cash is either still in some position's basis or came back as proceeds, with the
// difference between proceeds and released basis being exactly the realized P&L. Plus the identities of one read:
//   totalValue == cash + SUM(qty * price),  unrealized == marketValue - costBasis (per holding and in total).
class FinancialAccuracyIT extends AbstractPostgresIT {

    private static final BigDecimal STARTING_CASH = new BigDecimal("100000.00");
    private static final int OPERATIONS = 80;
    private static final int CHECK_EVERY = 10;

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {7, 42, 2026})
    void randomTradingMatchesTheOracleToTheCent(long seed) {
        Random random = new Random(seed);
        String admin = adminToken();
        TestUser user = registerUser();
        Oracle oracle = new Oracle();
        List<String> symbols = List.of(createInstrument("33.33"), createInstrument("7.77"), createInstrument("1234.56"));
        oracle.prices.put(symbols.get(0), new BigDecimal("33.33"));
        oracle.prices.put(symbols.get(1), new BigDecimal("7.77"));
        oracle.prices.put(symbols.get(2), new BigDecimal("1234.56"));
        int filled = 0;
        int rejected = 0;
        int fullSales = 0;

        for (int step = 1; step <= OPERATIONS; step++) {
            String symbol = symbols.get(random.nextInt(symbols.size()));
            int roll = random.nextInt(10);
            if (roll < 2) {
                // Market move: any price from 1.00 to 2500.00, in cents, so most are "uneven"
                BigDecimal price = BigDecimal.valueOf(100 + random.nextInt(250_000), 2);
                assertThat(setPrice(admin, symbol, price.toPlainString()).getStatusCode()).isEqualTo(HttpStatus.OK);
                oracle.prices.put(symbol, price);
            } else {
                String side = roll < 6 ? "BUY" : "SELL";
                int held = oracle.quantity(symbol);
                // Now and then sell exactly what is held, so full sales (and re-buys after them) happen
                int quantity = side.equals("SELL") && held > 0 && random.nextInt(4) == 0 ? held : 1 + random.nextInt(15);
                Expected expected = oracle.apply(symbol, side, quantity);
                JsonNode order = json(placeOrder(user, symbol, side, quantity));

                String context = "seed %d step %d: %s %d %s".formatted(seed, step, side, quantity, symbol);
                assertThat(order.get("status").asText()).as(context).isEqualTo(expected.status());
                if (expected.realizedPnl() == null) {
                    assertThat(order.get("realizedPnl").isNull()).as(context).isTrue();
                } else {
                    assertThat(order.get("realizedPnl").decimalValue()).as(context)
                            .isEqualByComparingTo(expected.realizedPnl());
                }
                filled += expected.status().equals("FILLED") ? 1 : 0;
                rejected += expected.status().equals("REJECTED") ? 1 : 0;
                fullSales += expected.fullSale() ? 1 : 0;
            }
            if (step % CHECK_EVERY == 0) {
                assertPortfolioMatches(user, oracle, "seed %d after step %d".formatted(seed, step));
            }
        }
        // The sequence actually exercised what it is meant to
        assertThat(filled).as("filled orders").isGreaterThan(30);
        assertThat(rejected).as("rejected orders").isPositive();
        assertThat(fullSales).as("full sales").isPositive();
    }

    private void assertPortfolioMatches(TestUser user, Oracle oracle, String context) {
        JsonNode p = portfolio(user);
        BigDecimal cash = p.get("cashBalance").decimalValue();
        assertThat(cash).as(context + " cash").isEqualByComparingTo(oracle.cash);
        assertThat(p.get("totalRealizedPnl").decimalValue()).as(context + " realized").isEqualByComparingTo(oracle.realized);

        Map<String, JsonNode> holdings = new HashMap<>();
        p.get("holdings").forEach(h -> holdings.put(h.get("symbol").asText(), h));
        assertThat(holdings.keySet()).as(context + " open positions").isEqualTo(oracle.openSymbols());

        BigDecimal marketValue = BigDecimal.ZERO;
        BigDecimal basis = BigDecimal.ZERO;
        for (Map.Entry<String, JsonNode> entry : holdings.entrySet()) {
            String symbol = entry.getKey();
            JsonNode h = entry.getValue();
            String where = context + " " + symbol;
            int qty = oracle.quantity(symbol);
            BigDecimal expectedBasis = oracle.basis.get(symbol);
            BigDecimal expectedMarketValue = oracle.prices.get(symbol).multiply(BigDecimal.valueOf(qty));
            assertThat(h.get("quantity").asInt()).as(where + " qty").isEqualTo(qty);
            assertThat(h.get("costBasis").decimalValue()).as(where + " basis").isEqualByComparingTo(expectedBasis);
            assertThat(h.get("avgCost").decimalValue()).as(where + " avg cost")
                    .isEqualByComparingTo(expectedBasis.divide(BigDecimal.valueOf(qty), 4, RoundingMode.HALF_UP));
            assertThat(h.get("currentPrice").decimalValue()).as(where + " price").isEqualByComparingTo(oracle.prices.get(symbol));
            assertThat(h.get("marketValue").decimalValue()).as(where + " market value").isEqualByComparingTo(expectedMarketValue);
            assertThat(h.get("unrealizedPnl").decimalValue()).as(where + " unrealized")
                    .isEqualByComparingTo(expectedMarketValue.subtract(expectedBasis));
            marketValue = marketValue.add(expectedMarketValue);
            basis = basis.add(expectedBasis);
        }
        assertThat(p.get("totalMarketValue").decimalValue()).as(context + " total market value").isEqualByComparingTo(marketValue);
        assertThat(p.get("totalCostBasis").decimalValue()).as(context + " total basis").isEqualByComparingTo(basis);
        assertThat(p.get("totalUnrealizedPnl").decimalValue()).as(context + " total unrealized")
                .isEqualByComparingTo(marketValue.subtract(basis));
        assertThat(p.get("totalValue").decimalValue()).as(context + " total value").isEqualByComparingTo(cash.add(marketValue));
        // The invariant (see the class comment), on the API's own numbers
        assertThat(cash.add(p.get("totalCostBasis").decimalValue()).subtract(p.get("totalRealizedPnl").decimalValue()))
                .as(context + " cash + basis - realized").isEqualByComparingTo(STARTING_CASH);
    }

    private record Expected(String status, BigDecimal realizedPnl, boolean fullSale) {
    }

    // The independent model of one account
    private static final class Oracle {
        BigDecimal cash = STARTING_CASH;
        BigDecimal realized = BigDecimal.ZERO;
        final Map<String, Integer> quantities = new HashMap<>();
        final Map<String, BigDecimal> basis = new HashMap<>();
        final Map<String, BigDecimal> prices = new HashMap<>();

        int quantity(String symbol) {
            return quantities.getOrDefault(symbol, 0);
        }

        Set<String> openSymbols() {
            Set<String> open = new HashSet<>();
            quantities.forEach((symbol, qty) -> {
                if (qty > 0) {
                    open.add(symbol);
                }
            });
            return open;
        }

        Expected apply(String symbol, String side, int quantity) {
            BigDecimal price = prices.get(symbol);
            BigDecimal amount = price.multiply(BigDecimal.valueOf(quantity));
            int held = quantity(symbol);
            if (side.equals("BUY")) {
                if (cash.compareTo(amount) < 0) {
                    return new Expected("REJECTED", null, false);
                }
                cash = cash.subtract(amount);
                basis.merge(symbol, amount, BigDecimal::add);
                quantities.put(symbol, held + quantity);
                return new Expected("FILLED", null, false);
            }
            if (held < quantity) {
                return new Expected("REJECTED", null, false);
            }
            BigDecimal currentBasis = basis.get(symbol);
            boolean full = quantity == held;
            BigDecimal released = full ? currentBasis
                    : currentBasis.multiply(BigDecimal.valueOf(quantity)).divide(BigDecimal.valueOf(held), 2, RoundingMode.HALF_UP);
            BigDecimal pnl = amount.subtract(released);
            cash = cash.add(amount);
            realized = realized.add(pnl);
            quantities.put(symbol, held - quantity);
            basis.put(symbol, currentBasis.subtract(released));
            return new Expected("FILLED", pnl, full);
        }
    }
}
