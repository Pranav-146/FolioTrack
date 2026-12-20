package com.foliotrack.web;

import com.foliotrack.dto.PortfolioHistoryResponse;
import com.foliotrack.dto.PortfolioResponse;
import com.foliotrack.security.CurrentUserId;
import com.foliotrack.service.PortfolioService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/me")
public class PortfolioController {

    private final PortfolioService portfolioService;

    public PortfolioController(PortfolioService portfolioService) {
        this.portfolioService = portfolioService;
    }

    @GetMapping("/portfolio")
    public PortfolioResponse getPortfolio(@CurrentUserId Long userId) {
        return portfolioService.getPortfolio(userId);
    }

    // Window and size are bounded so one request can't ask for a user's entire history: at most 2000 points.
    // Timestamps are ISO-8601 instants, e.g. 2026-12-01T00:00:00Z.
    @Operation(summary = "Portfolio value over time, from recorded snapshots, oldest first")
    @GetMapping("/portfolio/history")
    public PortfolioHistoryResponse getHistory(
            @CurrentUserId Long userId,
            @Parameter(description = "Start, inclusive (default: 30 days before 'to')")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @Parameter(description = "End, exclusive (default: now)")
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @Parameter(description = "Most points to return; if the window holds more, the most recent ones")
            @RequestParam(defaultValue = "500") @Min(1) @Max(PortfolioService.MAX_HISTORY_LIMIT) int limit) {
        return portfolioService.getHistory(userId, from, to, limit);
    }
}
