package com.foliotrack.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The cost-basis rules (README "Cost basis and realized P&L"):
//   BUY adds price x quantity exactly. A partial SELL releases basis x sold / held, rounded HALF_UP to cents, and the
//   rest stays. A full SELL releases everything that is left. avg_cost is only ever basis / quantity at 4 dp.
// AssertJ's isEqualTo(String) on a BigDecimal compares scale too, so these also pin the scale (2 dp money, 4 dp average).
class HoldingTest {

    private final User user = new User("Alice", "alice@example.com", new BigDecimal("1000.00"));
    private final Instrument instrument = new Instrument("ACME", "Acme Corp", new BigDecimal("10.00"));

    @Test
    void newHoldingKeepsTheExactBasisAndDerivesTheAverage() {
        Holding holding = new Holding(user, instrument, 3, new BigDecimal("100.00"));

        assertThat(holding.getQuantity()).isEqualTo(3);
        assertThat(holding.getCostBasis()).isEqualTo("100.00");
        // 100.00 / 3 = 33.3333...; the average is for display, the basis stays exact
        assertThat(holding.getAvgCost()).isEqualTo("33.3333");
    }

    @Test
    void buyingMoreAddsPriceTimesQuantityExactly() {
        Holding holding = new Holding(user, instrument, 10, new BigDecimal("2000.00"));

        holding.addShares(5, new BigDecimal("227.50"));

        assertThat(holding.getQuantity()).isEqualTo(15);
        // 2000.00 + 5 x 227.50, with no rounding at all
        assertThat(holding.getCostBasis()).isEqualTo("3137.50");
        assertThat(holding.getAvgCost()).isEqualTo("209.1667");
    }

    @Test
    void partialSaleReleasesAProportionalShareRoundedToCentsAndKeepsTheRest() {
        // 3 shares bought at 10.00: the classic "a third of 30.00" case
        Holding holding = new Holding(user, instrument, 3, new BigDecimal("30.00"));

        BigDecimal released = holding.sellShares(1);

        assertThat(released).isEqualTo("10.00");
        assertThat(holding.getCostBasis()).isEqualTo("20.00");
        assertThat(holding.getQuantity()).isEqualTo(2);
        assertThat(holding.getAvgCost()).isEqualTo("10.0000");
    }

    @Test
    void releasedPlusRemainingAlwaysEqualsTheOriginalBasis() {
        // 10.00 for 3 shares can't be split evenly: 1 share's share is 3.333..., released as 3.33
        Holding holding = new Holding(user, instrument, 3, new BigDecimal("10.00"));

        BigDecimal released = holding.sellShares(1);

        assertThat(released).isEqualTo("3.33");
        assertThat(holding.getCostBasis()).isEqualTo("6.67");
        assertThat(released.add(holding.getCostBasis())).isEqualTo("10.00");
        assertThat(holding.getAvgCost()).isEqualTo("3.3350");
    }

    @Test
    void multiplePartialSalesThenAFullSaleReleaseExactlyTheWholeBasis() {
        Holding holding = new Holding(user, instrument, 3, new BigDecimal("10.00"));

        BigDecimal first = holding.sellShares(1);   // 10.00 / 3      = 3.333... -> 3.33, leaving 6.67
        BigDecimal second = holding.sellShares(1);  // 6.67 x 1 / 2   = 3.335    -> 3.34 (HALF_UP), leaving 3.33
        BigDecimal last = holding.sellShares(1);    // full sale: everything left, no rounding

        assertThat(first).isEqualTo("3.33");
        assertThat(second).isEqualTo("3.34");
        assertThat(last).isEqualTo("3.33");
        assertThat(first.add(second).add(last)).isEqualTo("10.00");
        assertThat(holding.getQuantity()).isZero();
        assertThat(holding.getCostBasis()).isEqualTo("0.00");
    }

    @Test
    void fullSaleReleasesTheEntireRemainingBasis() {
        // 7 x 33.33 = 233.31
        Holding holding = new Holding(user, instrument, 7, new BigDecimal("233.31"));

        assertThat(holding.sellShares(7)).isEqualTo("233.31");
        assertThat(holding.getQuantity()).isZero();
        assertThat(holding.getCostBasis()).isEqualTo("0.00");
    }

    @Test
    void isFullSaleOnlyWhenSellingEverySharesHeld() {
        Holding holding = new Holding(user, instrument, 5, new BigDecimal("50.00"));

        assertThat(holding.isFullSale(5)).isTrue();
        assertThat(holding.isFullSale(4)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 4})
    void sellingNothingOrMoreThanHeldIsAProgrammingError(int shares) {
        Holding holding = new Holding(user, instrument, 3, new BigDecimal("30.00"));

        // The service checks holdings first and records a REJECTED order; reaching here would be a bug
        assertThatThrownBy(() -> holding.sellShares(shares)).isInstanceOf(IllegalArgumentException.class);
        assertThat(holding.getQuantity()).isEqualTo(3);
        assertThat(holding.getCostBasis()).isEqualTo("30.00");
    }
}
