package com.foliotrack.service;

import com.foliotrack.domain.Holding;
import com.foliotrack.domain.Instrument;
import com.foliotrack.domain.OrderSide;
import com.foliotrack.domain.OrderStatus;
import com.foliotrack.domain.TradeOrder;
import com.foliotrack.domain.Transaction;
import com.foliotrack.domain.TransactionType;
import com.foliotrack.domain.User;
import com.foliotrack.dto.OrderResponse;
import com.foliotrack.dto.PageResponse;
import com.foliotrack.dto.PlaceOrderRequest;
import com.foliotrack.exception.IdempotencyKeyConflictException;
import com.foliotrack.exception.InvalidOrderException;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.repository.HoldingRepository;
import com.foliotrack.repository.InstrumentRepository;
import com.foliotrack.repository.PortfolioSnapshotRepository;
import com.foliotrack.repository.TradeOrderRepository;
import com.foliotrack.repository.TransactionRepository;
import com.foliotrack.repository.UserRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Service
public class OrderService {

    private final UserRepository userRepository;
    private final InstrumentRepository instrumentRepository;
    private final HoldingRepository holdingRepository;
    private final TradeOrderRepository tradeOrderRepository;
    private final TransactionRepository transactionRepository;
    private final PortfolioSnapshotRepository snapshotRepository;

    public OrderService(UserRepository userRepository,
                        InstrumentRepository instrumentRepository,
                        HoldingRepository holdingRepository,
                        TradeOrderRepository tradeOrderRepository,
                        TransactionRepository transactionRepository,
                        PortfolioSnapshotRepository snapshotRepository) {
        this.userRepository = userRepository;
        this.instrumentRepository = instrumentRepository;
        this.holdingRepository = holdingRepository;
        this.tradeOrderRepository = tradeOrderRepository;
        this.transactionRepository = transactionRepository;
        this.snapshotRepository = snapshotRepository;
    }

    // The whole order is ONE database transaction: Spring's proxy opens it before this method runs and
    // commits after it returns. If anything throws (a bug, a DB constraint, a lost connection), every
    // change made here, including the order and transaction INSERTs, is rolled back together, and so is
    // the idempotency key (it is a column of the order row), so a retry with the same key starts afresh.
    //
    // Locks, in this order (the global lock order is "instrument, then users by id"; see README "Lock order"):
    //   1. the instrument, FOR SHARE: its price can't change until we commit, but other users' orders for it
    //      still run in parallel;
    //   2. the user row, FOR UPDATE: this user's orders run one at a time, so balance and holding checks hold.
    // Then the idempotency lookup, AFTER the user lock: two requests with the same key queue on that lock, and the
    // second one's lookup runs after the first has committed, so it finds the order instead of placing another.
    // Looked up before the lock, both could see "unused key" and both would try to execute.
    @Transactional
    public OrderResponse placeOrder(Long userId, String idempotencyKey, PlaceOrderRequest request) {
        // Bean Validation already rejects these at the controller; checked again because the service
        // is the boundary that must hold the rule no matter who calls it
        if (request.quantity() == null || request.quantity() <= 0) {
            throw new InvalidOrderException("Quantity must be greater than 0");
        }
        int quantity = request.quantity();
        String symbol = request.symbol().toUpperCase(Locale.ROOT);
        String requestHash = requestHash(symbol, request.side(), quantity);

        Instrument instrument = instrumentRepository.findBySymbolForShare(symbol)
                .orElseThrow(() -> new NotFoundException("Instrument not found: " + symbol));

        User user = userRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new NotFoundException("User not found: " + userId));

        Optional<TradeOrder> previous = tradeOrderRepository.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
        if (previous.isPresent()) {
            // Same key, same request: the client is retrying (timeout, lost response). Answer with the stored order,
            // FILLED or REJECTED, exactly as the first time; nothing is executed again.
            if (!previous.get().getRequestHash().equals(requestHash)) {
                throw new IdempotencyKeyConflictException();
            }
            return OrderResponse.from(previous.get());
        }

        OrderRequest order = new OrderRequest(userId, user, instrument, quantity, idempotencyKey, requestHash);
        TradeOrder placed = switch (request.side()) {
            case BUY -> executeBuy(order);
            case SELL -> executeSell(order);
        };
        return OrderResponse.from(placed);
    }

    // Fingerprint of what the order asks for, stored with its key: a retry must ask for the same thing. Hashed rather
    // than stored field by field, so the comparison stays one column if the request grows. Symbol upper-cased first,
    // like the lookup, so "aapl" and "AAPL" are the same request.
    static String requestHash(String symbol, OrderSide side, int quantity) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((symbol + "|" + side + "|" + quantity).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            // Every Java platform must provide SHA-256, so this can't happen
            throw new IllegalStateException(e);
        }
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderResponse> getOrders(Long userId, int page, int size) {
        // Without this check an unknown user would get an empty page instead of a 404
        if (!userRepository.existsById(userId)) {
            throw new NotFoundException("User not found: " + userId);
        }
        return PageResponse.from(
                tradeOrderRepository.findByUserIdOrderByCreatedAtDescIdDesc(userId, PageRequest.of(page, size)),
                OrderResponse::from);
    }

    private TradeOrder executeBuy(OrderRequest order) {
        User user = order.user();
        Instrument instrument = order.instrument();
        BigDecimal price = instrument.getCurrentPrice();
        BigDecimal cost = price.multiply(BigDecimal.valueOf(order.quantity()));

        // compareTo, not equals: BigDecimal.equals also compares scale, so 10.0 and 10.00 would be "different"
        if (user.getCashBalance().compareTo(cost) < 0) {
            return recordRejected(order, OrderSide.BUY,
                    "Insufficient cash: order costs %s, available %s".formatted(cost, user.getCashBalance()));
        }

        user.debit(cost);
        // Upsert: top up an existing position, or open a new one whose basis is exactly what was paid
        holdingRepository.findByUserAndInstrument(user, instrument).ifPresentOrElse(
                holding -> holding.addShares(order.quantity(), price),
                () -> holdingRepository.save(new Holding(user, instrument, order.quantity(), cost)));

        return recordFilled(order, OrderSide.BUY, TransactionType.BUY, cost, null);
    }

    private TradeOrder executeSell(OrderRequest order) {
        User user = order.user();
        Instrument instrument = order.instrument();
        int quantity = order.quantity();
        Optional<Holding> existing = holdingRepository.findByUserAndInstrument(user, instrument);
        int sharesHeld = existing.map(Holding::getQuantity).orElse(0);

        // isEmpty() is implied by sharesHeld < quantity (quantity > 0), but stating it makes get() below provably safe
        if (existing.isEmpty() || sharesHeld < quantity) {
            return recordRejected(order, OrderSide.SELL,
                    "Insufficient holdings: requested %d shares, held %d".formatted(quantity, sharesHeld));
        }

        Holding holding = existing.get();
        boolean fullSale = holding.isFullSale(quantity);
        BigDecimal releasedBasis = holding.sellShares(quantity);
        if (fullSale) {
            // The table requires quantity > 0, so a closed position is deleted rather than kept at 0
            holdingRepository.delete(holding);
        }

        BigDecimal proceeds = instrument.getCurrentPrice().multiply(BigDecimal.valueOf(quantity));
        user.credit(proceeds);

        // What this sale gained or lost against what the shares cost: proceeds - the basis they released
        return recordFilled(order, OrderSide.SELL, TransactionType.SELL, proceeds, proceeds.subtract(releasedBasis));
    }

    // Changes to user and holding are not saved explicitly: they're managed entities, so Hibernate's
    // dirty checking writes them at commit. New rows (order, transaction) do need save().
    // The snapshot comes last and computes the new portfolio in SQL; its repository method flushes first so the
    // SELECT sees every change above. Same transaction, so it commits or rolls back with the order.
    private TradeOrder recordFilled(OrderRequest request, OrderSide side, TransactionType type, BigDecimal amount,
                                    BigDecimal realizedPnl) {
        TradeOrder order = new TradeOrder(request.user(), request.instrument(), side, request.quantity(),
                request.instrument().getCurrentPrice(), OrderStatus.FILLED, null, request.idempotencyKey(),
                request.requestHash(), realizedPnl);
        tradeOrderRepository.save(order);
        transactionRepository.save(new Transaction(request.user(), order, type, amount));
        snapshotRepository.recordFor(List.of(request.userId()));
        return order;
    }

    // A rejection is a normal business outcome, not an exception: we return normally so the transaction
    // commits and the REJECTED order is kept for audit. Throwing here would roll that record back.
    // It is stored with its key too, so a retry replays the rejection rather than trying again.
    // Nothing about the portfolio changed, so there is no snapshot.
    private TradeOrder recordRejected(OrderRequest request, OrderSide side, String reason) {
        TradeOrder order = new TradeOrder(request.user(), request.instrument(), side, request.quantity(),
                request.instrument().getCurrentPrice(), OrderStatus.REJECTED, reason, request.idempotencyKey(),
                request.requestHash(), null);
        tradeOrderRepository.save(order);
        return order;
    }

    // What one order works on, once the instrument and user are locked and the key has been checked
    private record OrderRequest(Long userId, User user, Instrument instrument, int quantity, String idempotencyKey,
                                String requestHash) {
    }
}
