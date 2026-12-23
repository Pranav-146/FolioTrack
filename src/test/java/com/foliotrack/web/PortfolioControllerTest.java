package com.foliotrack.web;

import com.foliotrack.dto.HoldingResponse;
import com.foliotrack.dto.PortfolioHistoryResponse;
import com.foliotrack.dto.PortfolioResponse;
import com.foliotrack.dto.SnapshotPoint;
import com.foliotrack.exception.InvalidRequestException;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.service.PortfolioService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static com.foliotrack.web.AuthenticatedUsers.user;
import static com.foliotrack.web.ApiErrorMatchers.apiErrorWithoutFieldErrors;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebLayerTest(PortfolioController.class)
class PortfolioControllerTest {

    private static final String PORTFOLIO_URL = "/api/me/portfolio";
    private static final String HISTORY_URL = "/api/me/portfolio/history";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PortfolioService portfolioService;

    @Test
    void getPortfolioReturnsCashHoldingsAndTotals() throws Exception {
        HoldingResponse aapl = new HoldingResponse("AAPL", "Apple Inc.", 10,
                new BigDecimal("200.00"), new BigDecimal("227.50"),
                new BigDecimal("2275.00"), new BigDecimal("2000.00"), new BigDecimal("275.00"), new BigDecimal("2.27"));
        when(portfolioService.getPortfolio(1L)).thenReturn(new PortfolioResponse(1L, "Alice Johnson",
                new BigDecimal("98000.00"), List.of(aapl),
                new BigDecimal("2275.00"), new BigDecimal("2000.00"), new BigDecimal("275.00"),
                new BigDecimal("100275.00"), new BigDecimal("12.50"), new BigDecimal("97.73")));

        mockMvc.perform(get(PORTFOLIO_URL).with(user(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(1))
                .andExpect(jsonPath("$.name").value("Alice Johnson"))
                .andExpect(jsonPath("$.cashBalance").value(98000.00))
                .andExpect(jsonPath("$.holdings.length()").value(1))
                .andExpect(jsonPath("$.holdings[0].symbol").value("AAPL"))
                .andExpect(jsonPath("$.holdings[0].quantity").value(10))
                .andExpect(jsonPath("$.holdings[0].avgCost").value(200.00))
                .andExpect(jsonPath("$.holdings[0].marketValue").value(2275.00))
                .andExpect(jsonPath("$.holdings[0].unrealizedPnl").value(275.00))
                .andExpect(jsonPath("$.totalUnrealizedPnl").value(275.00))
                .andExpect(jsonPath("$.totalValue").value(100275.00))
                .andExpect(jsonPath("$.totalRealizedPnl").value(12.50))
                .andExpect(jsonPath("$.holdings[0].weightPercent").value(2.27))
                .andExpect(jsonPath("$.cashWeightPercent").value(97.73));
    }

    // Valid token, but the account behind it no longer exists
    @Test
    void getPortfolioForAccountThatNoLongerExistsReturns404() throws Exception {
        when(portfolioService.getPortfolio(99L)).thenThrow(new NotFoundException("User not found: 99"));

        mockMvc.perform(get(PORTFOLIO_URL).with(user(99)))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.NOT_FOUND, PORTFOLIO_URL))
                .andExpect(jsonPath("$.message").value("User not found: 99"));
    }

    // Even with ?userId=1 the portfolio is the token's user's: no request input can pick the user
    @Test
    void getPortfolioUsesUserIdFromTokenNotFromQuery() throws Exception {
        when(portfolioService.getPortfolio(7L)).thenReturn(new PortfolioResponse(7L, "Dana Lee",
                new BigDecimal("100000.00"), List.of(), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("100000.00"), new BigDecimal("0.00"),
                new BigDecimal("100.00")));

        mockMvc.perform(get(PORTFOLIO_URL).param("userId", "1").with(user(7)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(7));

        verify(portfolioService).getPortfolio(7L);
        verifyNoMoreInteractions(portfolioService);
    }

    @Test
    void oldUserIdPathNoLongerExists() throws Exception {
        mockMvc.perform(get("/api/users/1/portfolio").with(user(7)))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.NOT_FOUND, "/api/users/1/portfolio"));

        verifyNoInteractions(portfolioService);
    }

    // ---------- GET /portfolio/history ----------

    @Test
    void historyWithoutParametersUsesTheDefaultWindowAndLimit() throws Exception {
        Instant takenAt = Instant.parse("2026-12-20T10:00:00Z");
        when(portfolioService.getHistory(1L, null, null, 500)).thenReturn(new PortfolioHistoryResponse(
                Instant.parse("2026-11-20T12:00:00Z"), Instant.parse("2026-12-20T12:00:00Z"), false,
                List.of(new SnapshotPoint(takenAt, new BigDecimal("99000.00"), new BigDecimal("1000.00"),
                        new BigDecimal("1000.00"), new BigDecimal("0.00"), new BigDecimal("100000.00")))));

        mockMvc.perform(get(HISTORY_URL).with(user(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value("2026-11-20T12:00:00Z"))
                .andExpect(jsonPath("$.to").value("2026-12-20T12:00:00Z"))
                .andExpect(jsonPath("$.truncated").value(false))
                .andExpect(jsonPath("$.points.length()").value(1))
                .andExpect(jsonPath("$.points[0].takenAt").value("2026-12-20T10:00:00Z"))
                .andExpect(jsonPath("$.points[0].cash").value(99000.00))
                .andExpect(jsonPath("$.points[0].marketValue").value(1000.00))
                .andExpect(jsonPath("$.points[0].costBasis").value(1000.00))
                .andExpect(jsonPath("$.points[0].realizedPnl").value(0.00))
                .andExpect(jsonPath("$.points[0].totalValue").value(100000.00));
    }

    @Test
    void historyPassesTheWindowAndLimitThrough() throws Exception {
        Instant from = Instant.parse("2026-12-01T00:00:00Z");
        Instant to = Instant.parse("2026-12-02T00:00:00Z");
        when(portfolioService.getHistory(7L, from, to, 50))
                .thenReturn(new PortfolioHistoryResponse(from, to, true, List.of()));

        mockMvc.perform(get(HISTORY_URL).with(user(7))
                        .param("from", "2026-12-01T00:00:00Z").param("to", "2026-12-02T00:00:00Z").param("limit", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.truncated").value(true));

        verify(portfolioService).getHistory(7L, from, to, 50);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "2001", "abc"})
    void historyLimitOutsideTheAllowedRangeReturns400(String limit) throws Exception {
        mockMvc.perform(get(HISTORY_URL).with(user(1)).param("limit", limit))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.path").value(HISTORY_URL));

        verifyNoInteractions(portfolioService);
    }

    @Test
    void historyWithAnUnparseableTimestampReturns400() throws Exception {
        mockMvc.perform(get(HISTORY_URL).with(user(1)).param("from", "yesterday"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.BAD_REQUEST, HISTORY_URL));

        verifyNoInteractions(portfolioService);
    }

    @Test
    void historyWithAReversedWindowReturns400() throws Exception {
        when(portfolioService.getHistory(1L, Instant.parse("2026-12-02T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"),
                500)).thenThrow(new InvalidRequestException("from must be before to"));

        mockMvc.perform(get(HISTORY_URL).with(user(1))
                        .param("from", "2026-12-02T00:00:00Z").param("to", "2026-12-01T00:00:00Z"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.BAD_REQUEST, HISTORY_URL))
                .andExpect(jsonPath("$.message").value("from must be before to"));
    }

    @Test
    void historyWithoutTokenIs401() throws Exception {
        mockMvc.perform(get(HISTORY_URL))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, HISTORY_URL));

        verifyNoInteractions(portfolioService);
    }
}
