package com.foliotrack.web;

import com.foliotrack.dto.HoldingResponse;
import com.foliotrack.dto.PortfolioResponse;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.service.PortfolioService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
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

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PortfolioService portfolioService;

    @Test
    void getPortfolioReturnsCashHoldingsAndTotals() throws Exception {
        HoldingResponse aapl = new HoldingResponse("AAPL", "Apple Inc.", 10,
                new BigDecimal("200.00"), new BigDecimal("227.50"),
                new BigDecimal("2275.00"), new BigDecimal("2000.00"), new BigDecimal("275.00"));
        when(portfolioService.getPortfolio(1L)).thenReturn(new PortfolioResponse(1L, "Alice Johnson",
                new BigDecimal("98000.00"), List.of(aapl),
                new BigDecimal("2275.00"), new BigDecimal("2000.00"), new BigDecimal("275.00"),
                new BigDecimal("100275.00")));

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
                .andExpect(jsonPath("$.totalValue").value(100275.00));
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
                new BigDecimal("0.00"), new BigDecimal("100000.00")));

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
}
