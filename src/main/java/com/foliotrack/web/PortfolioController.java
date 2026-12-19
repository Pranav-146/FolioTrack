package com.foliotrack.web;

import com.foliotrack.dto.PortfolioResponse;
import com.foliotrack.security.CurrentUserId;
import com.foliotrack.service.PortfolioService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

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
}
