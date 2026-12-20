package com.foliotrack.domain;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

// Property-style check of the cost-basis rules over many random buy/sell sequences. The seed is fixed, so a failure
// is reproducible (the message names the sequence and step). For every step:
//   - a sale's released basis + the remaining basis == the basis before the sale (nothing lost or created)
//   - over a whole position, total bought == total released + what is still held
//   - avg_cost == basis / quantity at 4 dp, i.e. the stored average never drifts from the basis (the database has
//     the same rule as a CHECK, so a divergence here would make a legitimate order fail at commit)
class CostBasisPropertyTest {

    private static final long SEED = 42L;
    private static final int SEQUENCES = 2_000;
    private static final int MAX_STEPS = 30;

    private final User user = new User("Alice", "alice@example.com", new BigDecimal("1000.00"));
    private final Instrument instrument = new Instrument("ACME", "Acme Corp", new BigDecimal("10.00"));

    @Test
    void basisIsConservedAndTheAverageAlwaysMatchesTheBasis() {
        Random random = new Random(SEED);
        for (int sequence = 0; sequence < SEQUENCES; sequence++) {
            Holding holding = null;
            BigDecimal bought = BigDecimal.ZERO;
            BigDecimal released = BigDecimal.ZERO;

            for (int step = 0; step < MAX_STEPS; step++) {
                String where = "sequence " + sequence + ", step " + step;
                boolean buy = holding == null || random.nextInt(3) > 0;
                if (buy) {
                    int shares = 1 + random.nextInt(50);
                    BigDecimal price = randomPrice(random);
                    BigDecimal cost = price.multiply(BigDecimal.valueOf(shares));
                    if (holding == null) {
                        holding = new Holding(user, instrument, shares, cost);
                    } else {
                        holding.addShares(shares, price);
                    }
                    bought = bought.add(cost);
                } else {
                    int sold = 1 + random.nextInt(holding.getQuantity());
                    BigDecimal before = holding.getCostBasis();
                    BigDecimal release = holding.sellShares(sold);

                    assertThat(release.add(holding.getCostBasis())).as(where).isEqualByComparingTo(before);
                    assertThat(release.scale()).as(where).isEqualTo(2);
                    assertThat(release.signum()).as(where).isPositive();
                    released = released.add(release);
                    if (holding.getQuantity() == 0) {
                        assertThat(holding.getCostBasis()).as(where).isEqualByComparingTo("0");
                        holding = null;
                        continue;
                    }
                }
                assertThat(holding.getCostBasis().signum()).as(where).isPositive();
                assertThat(holding.getAvgCost()).as(where).isEqualTo(
                        holding.getCostBasis().divide(BigDecimal.valueOf(holding.getQuantity()), 4, RoundingMode.HALF_UP));
                assertThat(bought).as(where).isEqualByComparingTo(released.add(holding.getCostBasis()));
            }
        }
    }

    // The database requires cost_basis > 0 while quantity > 0. That holds because every buy adds at least 0.01 per
    // share, and a partial sale keeps basis >= 0.01 x quantity: in cents, with basis = held + e (e >= 0), the release
    // is sold + round(e x sold / held) <= sold + e, since sold < held. Penny prices are the edge, so hammer them.
    @Test
    void basisNeverDropsBelowOneCentPerShareEvenWithPennyPrices() {
        Random random = new Random(SEED);
        for (int sequence = 0; sequence < SEQUENCES; sequence++) {
            int shares = 1 + random.nextInt(9);
            Holding holding = new Holding(user, instrument, shares,
                    BigDecimal.valueOf((long) shares * (1 + random.nextInt(3)), 2));
            for (int step = 0; step < MAX_STEPS && holding.getQuantity() > 1; step++) {
                if (random.nextBoolean()) {
                    holding.addShares(1 + random.nextInt(5), BigDecimal.valueOf(1 + random.nextInt(3), 2));
                } else {
                    holding.sellShares(1 + random.nextInt(holding.getQuantity() - 1));
                }
                assertThat(holding.getCostBasis()).as("sequence " + sequence + ", step " + step)
                        .isGreaterThanOrEqualTo(BigDecimal.valueOf(holding.getQuantity(), 2));
            }
        }
    }

    // Prices between 0.01 and 999.99, so most of them don't divide evenly by share counts
    private static BigDecimal randomPrice(Random random) {
        return BigDecimal.valueOf(1 + random.nextInt(99_999), 2);
    }
}
