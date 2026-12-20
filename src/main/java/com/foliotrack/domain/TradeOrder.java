package com.foliotrack.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

// Named TradeOrder, not Order: ORDER is a reserved word in SQL and JPQL ("ORDER BY")
@Entity
@Table(name = "orders")
public class TradeOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "instrument_id", nullable = false)
    private Instrument instrument;

    // STRING stores "BUY"/"SELL"; ORDINAL would store 0/1 and silently break if the enum were reordered
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 4)
    private OrderSide side;

    @Column(nullable = false)
    private int quantity;

    @Column(name = "price_at_execution", nullable = false, precision = 12, scale = 2)
    private BigDecimal priceAtExecution;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private OrderStatus status;

    @Column(name = "rejection_reason")
    private String rejectionReason;

    // The client's Idempotency-Key and a SHA-256 of the request it came with (V6). NULL on orders placed before keys
    // existed. A retry with the same key gets this order back instead of a second one (see OrderService).
    @Column(name = "idempotency_key", length = 64, updatable = false)
    private String idempotencyKey;

    @Column(name = "request_hash", length = 64, updatable = false)
    private String requestHash;

    // Proceeds minus released cost basis, set on FILLED SELL orders only (V7 CHECKs this)
    @Column(name = "realized_pnl", precision = 15, scale = 2, updatable = false)
    private BigDecimal realizedPnl;

    // Set in the constructor, truncated to microseconds: TIMESTAMPTZ stores microseconds, so the value read back
    // later (e.g. by an idempotent replay) is exactly the one the first response showed. @CreationTimestamp would
    // keep the JVM clock's nanoseconds in the first response only, and the two bodies would differ.
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected TradeOrder() {
    }

    public TradeOrder(User user, Instrument instrument, OrderSide side, int quantity,
                      BigDecimal priceAtExecution, OrderStatus status, String rejectionReason) {
        this.user = user;
        this.instrument = instrument;
        this.side = side;
        this.quantity = quantity;
        this.priceAtExecution = priceAtExecution;
        this.status = status;
        this.rejectionReason = rejectionReason;
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public TradeOrder(User user, Instrument instrument, OrderSide side, int quantity, BigDecimal priceAtExecution,
                      OrderStatus status, String rejectionReason, String idempotencyKey, String requestHash,
                      BigDecimal realizedPnl) {
        this(user, instrument, side, quantity, priceAtExecution, status, rejectionReason);
        this.idempotencyKey = idempotencyKey;
        this.requestHash = requestHash;
        this.realizedPnl = realizedPnl;
    }

    public Long getId() {
        return id;
    }

    public User getUser() {
        return user;
    }

    public Instrument getInstrument() {
        return instrument;
    }

    public OrderSide getSide() {
        return side;
    }

    public int getQuantity() {
        return quantity;
    }

    public BigDecimal getPriceAtExecution() {
        return priceAtExecution;
    }

    public OrderStatus getStatus() {
        return status;
    }

    public String getRejectionReason() {
        return rejectionReason;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestHash() {
        return requestHash;
    }

    public BigDecimal getRealizedPnl() {
        return realizedPnl;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
