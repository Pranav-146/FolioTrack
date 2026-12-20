package com.foliotrack.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.math.RoundingMode;

@Entity
@Table(name = "holdings")
public class Holding {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // LAZY: the related row is only loaded when used; queries that need it fetch-join instead
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "instrument_id", nullable = false)
    private Instrument instrument;

    @Column(nullable = false)
    private int quantity;

    // The exact total cost of the shares still held: the source of truth for cost basis and P&L (V7).
    // Always whole cents (scale 2): buys add price x quantity, and sales release amounts rounded to cents.
    @Column(name = "cost_basis", nullable = false, precision = 15, scale = 2)
    private BigDecimal costBasis;

    // DERIVED, kept only for display and for older readers of the column: always costBasis / quantity at 4 dp.
    // It used to be the stored truth at 2 dp, and avg_cost x quantity then lost or invented cents on every
    // uneven split (3 shares for 10.00: 3.33 x 3 = 9.99). V9 adds the same rule as a database CHECK, so every write
    // must set both together: only recomputeAvgCost() assigns it, and every method that changes the basis calls it.
    @Column(name = "avg_cost", nullable = false, precision = 16, scale = 4)
    private BigDecimal avgCost;

    protected Holding() {
    }

    // A new position: the first buy's exact cost (price x quantity)
    public Holding(User user, Instrument instrument, int quantity, BigDecimal costBasis) {
        this.user = user;
        this.instrument = instrument;
        this.quantity = quantity;
        this.costBasis = costBasis;
        recomputeAvgCost();
    }

    // A buy adds exactly what was paid; nothing is rounded, so the basis stays the true sum of every purchase
    public void addShares(int sharesBought, BigDecimal price) {
        this.quantity = Math.addExact(quantity, sharesBought);
        this.costBasis = costBasis.add(price.multiply(BigDecimal.valueOf(sharesBought)));
        recomputeAvgCost();
    }

    public boolean isFullSale(int sharesSold) {
        return sharesSold == quantity;
    }

    // Removes shares and returns the cost basis they take with them (the "released" basis), which the caller
    // subtracts from the proceeds to get the realized P&L.
    //   - Full sale: everything that is left, so a closed position never leaves a rounding residue behind.
    //   - Partial sale: basis x sold / held, rounded HALF_UP to cents; the remainder is old basis - released.
    //     Rounding happens once, on the released part, and the subtraction is exact, so released + remaining is
    //     always the old basis: nothing is lost or created. (The cent goes to whichever side rounding favours.)
    // V7's migration replays history with exactly these rules, so old and new orders agree to the cent.
    public BigDecimal sellShares(int sharesSold) {
        if (sharesSold <= 0 || sharesSold > quantity) {
            throw new IllegalArgumentException("Can't sell %d of %d shares".formatted(sharesSold, quantity));
        }
        BigDecimal released;
        if (isFullSale(sharesSold)) {
            released = costBasis;
        } else {
            released = costBasis.multiply(BigDecimal.valueOf(sharesSold))
                    .divide(BigDecimal.valueOf(quantity), 2, RoundingMode.HALF_UP);
        }
        this.quantity -= sharesSold;
        this.costBasis = costBasis.subtract(released);
        recomputeAvgCost();
        return released;
    }

    // The single place avg_cost is assigned. BigDecimal.divide with HALF_UP is exact on the true quotient, and
    // matches V9's CHECK (avg_cost = round(cost_basis / quantity, 4)). A closed position (quantity 0) is about to be
    // deleted and keeps its last average, since there is nothing to divide by.
    private void recomputeAvgCost() {
        if (quantity > 0) {
            this.avgCost = costBasis.divide(BigDecimal.valueOf(quantity), 4, RoundingMode.HALF_UP);
        }
    }

    public Long getId() {
        return id;
    }

    public User getUser() {
        return user;
    }

    public Instrument getInstrument() {
        return instrument;
    }

    public int getQuantity() {
        return quantity;
    }

    public BigDecimal getCostBasis() {
        return costBasis;
    }

    public BigDecimal getAvgCost() {
        return avgCost;
    }
}
