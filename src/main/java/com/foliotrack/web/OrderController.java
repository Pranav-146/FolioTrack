package com.foliotrack.web;

import com.foliotrack.dto.OrderResponse;
import com.foliotrack.dto.PageResponse;
import com.foliotrack.dto.PlaceOrderRequest;
import com.foliotrack.exception.InvalidRequestException;
import com.foliotrack.security.CurrentUserId;
import com.foliotrack.service.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/me/orders")
public class OrderController {

    // Same rule as V6's CHECK on orders.idempotency_key, so the database never sees a key it would refuse.
    // 64 characters fits a UUID (36) with room for a client prefix; the charset keeps keys safe in logs and URLs.
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,64}");
    private static final String IDEMPOTENCY_KEY_RULE =
            "Idempotency-Key header is required: 1-64 characters of A-Z a-z 0-9 . _ : - (e.g. a UUID)";

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    // 201 for both FILLED and REJECTED: either way an order resource was created and stored.
    // The rejection is a business outcome reported in the body's status field, not an HTTP error.
    // Idempotency-Key is required: a client that times out can't know whether its order executed, so it must be able
    // to retry safely. A retry with the same key gets the same 201 and body back; nothing executes twice.
    @Operation(summary = "Place a market order (idempotent per Idempotency-Key)")
    @ApiResponse(responseCode = "201", description = "Order stored, FILLED or REJECTED; also the answer to a replay")
    @ApiResponse(responseCode = "400", description = "Invalid body, or Idempotency-Key missing or malformed")
    @ApiResponse(responseCode = "404", description = "Unknown symbol")
    @ApiResponse(responseCode = "422", description = "Idempotency-Key already used for a different order")
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OrderResponse placeOrder(@CurrentUserId Long userId,
                                    @Parameter(description = "Client-chosen unique key per order, e.g. a UUID: "
                                            + "1-64 characters of A-Z a-z 0-9 . _ : -")
                                    @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                    @Valid @RequestBody PlaceOrderRequest request) {
        // Checked here rather than with @Size/@Pattern on the parameter: any constraint on a parameter switches the
        // whole method to Spring's method validation, which would report @RequestBody errors against "request"
        // instead of per field and change the 400 body every client already parses. Missing, blank and malformed
        // keys all get the same message, because the fix is the same.
        if (idempotencyKey == null || !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new InvalidRequestException(IDEMPOTENCY_KEY_RULE);
        }
        return orderService.placeOrder(userId, idempotencyKey, request);
    }

    // Constraints on plain parameters are checked by Spring MVC's built-in method validation (400 on violation).
    // Size is capped so a client can't ask for the whole table in one request.
    @GetMapping
    public PageResponse<OrderResponse> getOrders(@CurrentUserId Long userId,
                                                 @RequestParam(defaultValue = "0") @Min(0) int page,
                                                 @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return orderService.getOrders(userId, page, size);
    }
}
