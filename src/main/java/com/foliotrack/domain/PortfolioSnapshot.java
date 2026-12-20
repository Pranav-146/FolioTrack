package com.foliotrack.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.Immutable;

import java.math.BigDecimal;
import java.time.Instant;

// One point on a user's performance chart: their portfolio's value at a moment when it actually changed (V8).
// Rows are only ever INSERTed, by PortfolioSnapshotRepository.recordFor in set-based SQL; the application never
// updates them, so the entity is @Immutable (Hibernate skips dirty checking and refuses updates).
// user_id is a plain column rather than a @ManyToOne: a snapshot is read on its own and never navigates to its user.
@Entity
@Immutable
@Table(name = "portfolio_snapshots")
public class PortfolioSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "taken_at", nullable = false)
    private Instant takenAt;

    @Column(nullable = false, precision = 18, scale = 2)
    private BigDecimal cash;

    @Column(name = "market_value", nullable = false, precision = 18, scale = 2)
    private BigDecimal marketValue;

    @Column(name = "cost_basis", nullable = false, precision = 18, scale = 2)
    private BigDecimal costBasis;

    @Column(name = "realized_pnl", nullable = false, precision = 18, scale = 2)
    private BigDecimal realizedPnl;

    @Column(name = "total_value", nullable = false, precision = 18, scale = 2)
    private BigDecimal totalValue;

    protected PortfolioSnapshot() {
    }

    // For tests; the application writes snapshots in SQL
    public PortfolioSnapshot(Long userId, Instant takenAt, BigDecimal cash, BigDecimal marketValue, BigDecimal costBasis,
                             BigDecimal realizedPnl, BigDecimal totalValue) {
        this.userId = userId;
        this.takenAt = takenAt;
        this.cash = cash;
        this.marketValue = marketValue;
        this.costBasis = costBasis;
        this.realizedPnl = realizedPnl;
        this.totalValue = totalValue;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public Instant getTakenAt() {
        return takenAt;
    }

    public BigDecimal getCash() {
        return cash;
    }

    public BigDecimal getMarketValue() {
        return marketValue;
    }

    public BigDecimal getCostBasis() {
        return costBasis;
    }

    public BigDecimal getRealizedPnl() {
        return realizedPnl;
    }

    public BigDecimal getTotalValue() {
        return totalValue;
    }
}
