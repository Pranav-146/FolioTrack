package com.foliotrack.dto;

import java.math.BigDecimal;

public record HoldingResponse(
        String symbol,
        String name,
        int quantity,
        BigDecimal avgCost,
        BigDecimal currentPrice,
        BigDecimal marketValue,
        BigDecimal costBasis,
        BigDecimal unrealizedPnl,
        // marketValue as a percentage of the portfolio's totalValue, to 2 dp; null when totalValue is zero
        BigDecimal weightPercent) {
}
