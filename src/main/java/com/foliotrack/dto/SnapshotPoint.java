package com.foliotrack.dto;

import com.foliotrack.domain.PortfolioSnapshot;

import java.math.BigDecimal;
import java.time.Instant;

// One recorded point of the performance chart. totalValue = cash + marketValue at takenAt.
public record SnapshotPoint(
        Instant takenAt,
        BigDecimal cash,
        BigDecimal marketValue,
        BigDecimal costBasis,
        BigDecimal realizedPnl,
        BigDecimal totalValue) {

    public static SnapshotPoint from(PortfolioSnapshot snapshot) {
        return new SnapshotPoint(snapshot.getTakenAt(), snapshot.getCash(), snapshot.getMarketValue(),
                snapshot.getCostBasis(), snapshot.getRealizedPnl(), snapshot.getTotalValue());
    }
}
