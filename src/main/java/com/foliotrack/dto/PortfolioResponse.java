package com.foliotrack.dto;

import java.math.BigDecimal;
import java.util.List;

public record PortfolioResponse(
        Long userId,
        String name,
        BigDecimal cashBalance,
        List<HoldingResponse> holdings,
        BigDecimal totalMarketValue,
        BigDecimal totalCostBasis,
        BigDecimal totalUnrealizedPnl,
        // cash + market value of all holdings
        BigDecimal totalValue,
        // Sum of every FILLED SELL's realized P&L: gains and losses already locked in by selling
        BigDecimal totalRealizedPnl,
        // cashBalance as a percentage of totalValue, to 2 dp; null when totalValue is zero. With the holdings'
        // weightPercent this is the allocation. Each weight is rounded on its own, so they may sum to 99.99 or 100.01.
        BigDecimal cashWeightPercent) {
}
