package com.foliotrack.web;

import com.foliotrack.domain.OrderSide;
import com.foliotrack.domain.OrderStatus;
import com.foliotrack.dto.OrderResponse;
import com.foliotrack.dto.PageResponse;
import com.foliotrack.dto.PlaceOrderRequest;
import com.foliotrack.exception.InvalidOrderException;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.service.OrderService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static com.foliotrack.web.AuthenticatedUsers.user;
import static com.foliotrack.web.ApiErrorMatchers.apiError;
import static com.foliotrack.web.ApiErrorMatchers.apiErrorWithoutFieldErrors;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebLayerTest(OrderController.class)
class OrderControllerTest {

    private static final String ORDERS_URL = "/api/me/orders";
    private static final Instant CREATED_AT = Instant.parse("2026-10-31T10:00:00Z");
    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String KEY = "5f0c6a2e-9d1b-4c3a-8e7f-0a1b2c3d4e5f";
    private static final String VALID_ORDER = "{\"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": 1}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private OrderService orderService;

    // ---------- POST /orders ----------

    @Test
    void filledOrderReturns201WithOrder() throws Exception {
        when(orderService.placeOrder(eq(1L), eq(KEY), any())).thenReturn(new OrderResponse(10L, "AAPL", OrderSide.BUY, 10,
                new BigDecimal("227.50"), OrderStatus.FILLED, null, CREATED_AT, null));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": 10}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(10))
                .andExpect(jsonPath("$.symbol").value("AAPL"))
                .andExpect(jsonPath("$.side").value("BUY"))
                .andExpect(jsonPath("$.quantity").value(10))
                .andExpect(jsonPath("$.priceAtExecution").value(227.50))
                .andExpect(jsonPath("$.status").value("FILLED"))
                .andExpect(jsonPath("$.rejectionReason").doesNotExist())
                .andExpect(jsonPath("$.createdAt").value("2026-10-31T10:00:00Z"))
                .andExpect(jsonPath("$.realizedPnl").doesNotExist());

        // The JSON body was mapped onto the request record exactly as sent
        verify(orderService).placeOrder(1L, KEY, new PlaceOrderRequest("AAPL", OrderSide.BUY, 10));
    }

    // A rejection is a business outcome, not an HTTP error: the REJECTED order was still created and stored
    @Test
    void rejectedOrderStillReturns201WithStatusAndReason() throws Exception {
        String reason = "Insufficient cash: order costs 227500.00, available 100000.00";
        when(orderService.placeOrder(eq(1L), eq(KEY), any())).thenReturn(new OrderResponse(11L, "AAPL", OrderSide.BUY, 1000,
                new BigDecimal("227.50"), OrderStatus.REJECTED, reason, CREATED_AT, null));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": 1000}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value(reason));
    }

    @Test
    void orderWithAllFieldsMissingReturns400ListingEveryInvalidField() throws Exception {
        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, ORDERS_URL))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.fieldErrors.length()").value(3))
                .andExpect(jsonPath("$.fieldErrors[*].field").value(containsInAnyOrder("symbol", "side", "quantity")));

        verifyNoInteractions(orderService);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void orderWithNonPositiveQuantityReturns400(int quantity) throws Exception {
        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": " + quantity + "}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, ORDERS_URL))
                .andExpect(jsonPath("$.fieldErrors.length()").value(1))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("quantity"));

        verifyNoInteractions(orderService);
    }

    @Test
    void orderWithBlankSymbolReturns400() throws Exception {
        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"  \", \"side\": \"SELL\", \"quantity\": 1}"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, ORDERS_URL))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("symbol"));

        verifyNoInteractions(orderService);
    }

    @Test
    void orderForUnknownSymbolReturns404() throws Exception {
        when(orderService.placeOrder(eq(1L), eq(KEY), any())).thenThrow(new NotFoundException("Instrument not found: XYZ"));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"XYZ\", \"side\": \"BUY\", \"quantity\": 1}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.NOT_FOUND, ORDERS_URL))
                .andExpect(jsonPath("$.message").value("Instrument not found: XYZ"));
    }

    // The token is still valid but its account no longer exists: the service's lookup decides, not the token
    @Test
    void orderForAccountThatNoLongerExistsReturns404() throws Exception {
        when(orderService.placeOrder(eq(99L), eq(KEY), any())).thenThrow(new NotFoundException("User not found: 99"));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(99))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": 1}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.NOT_FOUND, ORDERS_URL))
                .andExpect(jsonPath("$.message").value("User not found: 99"));
    }

    // ---------- identity comes only from the token ----------

    // A userId smuggled into the body is not a field of PlaceOrderRequest, so it is ignored;
    // the order is placed for the user in the token
    @Test
    void placeOrderUsesUserIdFromTokenNotFromBody() throws Exception {
        when(orderService.placeOrder(eq(7L), eq(KEY), any())).thenReturn(new OrderResponse(10L, "AAPL", OrderSide.BUY, 1,
                new BigDecimal("227.50"), OrderStatus.FILLED, null, CREATED_AT, null));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(7))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\": 99, \"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": 1}"))
                .andExpect(status().isCreated());

        verify(orderService).placeOrder(7L, KEY, new PlaceOrderRequest("AAPL", OrderSide.BUY, 1));
        verifyNoMoreInteractions(orderService);
    }

    @Test
    void getOrdersUsesUserIdFromTokenNotFromQuery() throws Exception {
        when(orderService.getOrders(7L, 0, 20)).thenReturn(new PageResponse<>(List.of(), 0, 20, 0, 0));

        mockMvc.perform(get(ORDERS_URL).param("userId", "99").with(user(7)))
                .andExpect(status().isOk());

        verify(orderService).getOrders(7L, 0, 20);
        verifyNoMoreInteractions(orderService);
    }

    // The old id-in-the-path URL is gone, so it can't be used to reach another user's orders
    @Test
    void oldUserIdPathNoLongerExists() throws Exception {
        mockMvc.perform(get("/api/users/99/orders").with(user(7)))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.NOT_FOUND, "/api/users/99/orders"));

        verifyNoInteractions(orderService);
    }

    @Test
    void placeOrderWithoutTokenIs401() throws Exception {
        mockMvc.perform(post(ORDERS_URL)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": 1}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, ORDERS_URL));

        verifyNoInteractions(orderService);
    }

    // The service re-checks its own rules for callers other than this controller; if it ever throws,
    // the handler must still answer 400 with the standard shape
    @Test
    void invalidOrderExceptionFromServiceReturns400() throws Exception {
        when(orderService.placeOrder(eq(1L), eq(KEY), any())).thenThrow(new InvalidOrderException("Quantity must be greater than 0"));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"AAPL\", \"side\": \"BUY\", \"quantity\": 1}"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.BAD_REQUEST, ORDERS_URL))
                .andExpect(jsonPath("$.message").value("Quantity must be greater than 0"));
    }

    // ---------- Idempotency-Key header ----------

    @Test
    void orderWithoutIdempotencyKeyReturns400AndPlacesNothing() throws Exception {
        mockMvc.perform(post(ORDERS_URL).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_ORDER))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.BAD_REQUEST, ORDERS_URL))
                .andExpect(jsonPath("$.message").value(containsString(IDEMPOTENCY_KEY)));

        verifyNoInteractions(orderService);
    }

    // Blank, too long (65 characters), or outside the allowed characters (space, non-ASCII, quote): all rejected
    // before the service runs, so nothing that the database CHECK would refuse ever reaches it
    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "has space", "ключ", "quote\"d",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void invalidIdempotencyKeyReturns400(String key) throws Exception {
        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, key).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_ORDER))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value(ORDERS_URL));

        verifyNoInteractions(orderService);
    }

    @Test
    void longestAllowedKeyWithEveryAllowedCharacterIsAccepted() throws Exception {
        String key = "Az09._:-" + "x".repeat(56);
        when(orderService.placeOrder(eq(1L), eq(key), any())).thenReturn(new OrderResponse(10L, "AAPL", OrderSide.BUY, 1,
                new BigDecimal("227.50"), OrderStatus.FILLED, null, CREATED_AT, null));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, key).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_ORDER))
                .andExpect(status().isCreated());

        verify(orderService).placeOrder(1L, key, new PlaceOrderRequest("AAPL", OrderSide.BUY, 1));
    }

    @Test
    void filledSellReturnsItsRealizedPnl() throws Exception {
        when(orderService.placeOrder(eq(1L), eq(KEY), any())).thenReturn(new OrderResponse(12L, "AAPL", OrderSide.SELL, 4,
                new BigDecimal("227.50"), OrderStatus.FILLED, null, CREATED_AT, new BigDecimal("-3.33")));

        mockMvc.perform(post(ORDERS_URL).header(IDEMPOTENCY_KEY, KEY).with(user(1))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\": \"AAPL\", \"side\": \"SELL\", \"quantity\": 4}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.realizedPnl").value(-3.33));
    }

    // ---------- GET /orders ----------

    @Test
    void getOrdersUsesDefaultPagingAndReturnsPage() throws Exception {
        OrderResponse order = new OrderResponse(10L, "AAPL", OrderSide.BUY, 10, new BigDecimal("227.50"),
                OrderStatus.FILLED, null, CREATED_AT, null);
        when(orderService.getOrders(1L, 0, 20)).thenReturn(new PageResponse<>(List.of(order), 0, 20, 1, 1));

        mockMvc.perform(get(ORDERS_URL).with(user(1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(10))
                .andExpect(jsonPath("$.content[0].status").value("FILLED"))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.totalPages").value(1));
    }

    @Test
    void getOrdersPassesRequestedPageAndSizeToService() throws Exception {
        when(orderService.getOrders(1L, 2, 5)).thenReturn(new PageResponse<>(List.of(), 2, 5, 0, 0));

        mockMvc.perform(get(ORDERS_URL).with(user(1)).param("page", "2").param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(5));

        verify(orderService).getOrders(1L, 2, 5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101"})
    void getOrdersWithSizeOutOfRangeReturns400(String size) throws Exception {
        mockMvc.perform(get(ORDERS_URL).with(user(1)).param("size", size))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, ORDERS_URL))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("size"));

        verifyNoInteractions(orderService);
    }

    @Test
    void getOrdersWithNegativePageReturns400() throws Exception {
        mockMvc.perform(get(ORDERS_URL).with(user(1)).param("page", "-1"))
                .andExpect(apiError(HttpStatus.BAD_REQUEST, ORDERS_URL))
                .andExpect(jsonPath("$.fieldErrors[0].field").value("page"));

        verifyNoInteractions(orderService);
    }

    @Test
    void getOrdersForAccountThatNoLongerExistsReturns404() throws Exception {
        when(orderService.getOrders(99L, 0, 20)).thenThrow(new NotFoundException("User not found: 99"));

        mockMvc.perform(get(ORDERS_URL).with(user(99)))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.NOT_FOUND, ORDERS_URL));
    }
}
