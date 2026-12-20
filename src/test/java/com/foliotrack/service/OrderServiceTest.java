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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// Each test is one order rule from SPEC.md. Repositories are mocks, so the tests check the service's
// decisions (what it saves, deletes and changes) without a database.
@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    private static final Long USER_ID = 1L;
    private static final String KEY = "order-key-1";

    @Mock
    private UserRepository userRepository;

    @Mock
    private InstrumentRepository instrumentRepository;

    @Mock
    private HoldingRepository holdingRepository;

    @Mock
    private TradeOrderRepository tradeOrderRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private PortfolioSnapshotRepository snapshotRepository;

    @InjectMocks
    private OrderService orderService;

    private final Instrument aapl = new Instrument("AAPL", "Apple Inc.", new BigDecimal("227.50"));

    // ---------- BUY ----------

    @Test
    void buyWithoutExistingHoldingDeductsCashCreatesHoldingAndRecordsFilledOrderAndTransaction() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 10));

        // 10 x 227.50 = 2275.00
        assertThat(alice.getCashBalance()).isEqualTo("7725.00");

        Holding newHolding = captureSavedHolding();
        assertThat(newHolding.getUser()).isSameAs(alice);
        assertThat(newHolding.getInstrument()).isSameAs(aapl);
        assertThat(newHolding.getQuantity()).isEqualTo(10);
        assertThat(newHolding.getCostBasis()).isEqualTo("2275.00");
        assertThat(newHolding.getAvgCost()).isEqualTo("227.5000");

        TradeOrder order = captureSavedOrder();
        assertThat(order.getSide()).isEqualTo(OrderSide.BUY);
        assertThat(order.getQuantity()).isEqualTo(10);
        assertThat(order.getPriceAtExecution()).isEqualTo("227.50");
        assertThat(order.getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(order.getRejectionReason()).isNull();

        Transaction transaction = captureSavedTransaction();
        assertThat(transaction.getOrder()).isSameAs(order);
        assertThat(transaction.getUser()).isSameAs(alice);
        assertThat(transaction.getType()).isEqualTo(TransactionType.BUY);
        assertThat(transaction.getAmount()).isEqualTo("2275.00");

        assertThat(response.symbol()).isEqualTo("AAPL");
        assertThat(response.status()).isEqualTo(OrderStatus.FILLED);
        // Only a SELL realizes anything
        assertThat(order.getRealizedPnl()).isNull();
        assertThat(response.realizedPnl()).isNull();
    }

    @Test
    void buyIntoExistingHoldingRecomputesWeightedAverageCost() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        Holding holding = givenAaplHolding(alice, 10, "2000.00");

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 5));

        // Basis 2000.00 + 5 x 227.50 = 3137.50 exactly; the average 3137.50 / 15 = 209.1666... is display-only
        assertThat(holding.getQuantity()).isEqualTo(15);
        assertThat(holding.getCostBasis()).isEqualTo("3137.50");
        assertThat(holding.getAvgCost()).isEqualTo("209.1667");
        assertThat(alice.getCashBalance()).isEqualTo("8862.50");
        // Existing holding is a managed entity: JPA dirty checking persists the change, no save() needed
        verify(holdingRepository, never()).save(any());
        assertThat(captureSavedOrder().getStatus()).isEqualTo(OrderStatus.FILLED);
    }

    @Test
    void buyCostingExactlyAllAvailableCashIsFilled() {
        User alice = givenUserWithCash("2275.00");
        givenAapl();
        givenNoAaplHolding(alice);

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 10));

        // The rule is "reject if cash < cost", so cash == cost must succeed
        assertThat(response.status()).isEqualTo(OrderStatus.FILLED);
        assertThat(alice.getCashBalance()).isEqualTo("0.00");
    }

    @Test
    void buyWithInsufficientCashIsRecordedAsRejectedAndChangesNothing() {
        User alice = givenUserWithCash("1000.00");
        givenAapl();

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 10));

        assertThat(response.status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(response.rejectionReason()).contains("Insufficient cash");

        TradeOrder order = captureSavedOrder();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.REJECTED);
        assertThat(order.getRejectionReason()).contains("Insufficient cash");
        assertThat(order.getPriceAtExecution()).isEqualTo("227.50");

        assertThat(alice.getCashBalance()).isEqualTo("1000.00");
        verify(holdingRepository, never()).save(any());
        // No money moved, so there is no transaction row, and nothing changed, so there is no snapshot
        verify(transactionRepository, never()).save(any());
        verify(snapshotRepository, never()).recordFor(anyList());
        assertThat(order.getRealizedPnl()).isNull();
    }

    // ---------- SELL ----------

    @Test
    void sellPartOfHoldingAddsCashReducesQuantityAndKeepsAvgCost() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        Holding holding = givenAaplHolding(alice, 10, "2000.00");

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.SELL, 4));

        // 4 x 227.50 = 910.00
        assertThat(alice.getCashBalance()).isEqualTo("10910.00");
        assertThat(holding.getQuantity()).isEqualTo(6);
        // 4 of 10 shares release 4/10 of the 2000.00 basis; the 6 still held keep their average cost
        assertThat(holding.getCostBasis()).isEqualTo("1200.00");
        assertThat(holding.getAvgCost()).isEqualTo("200.0000");
        verify(holdingRepository, never()).delete(any());

        TradeOrder order = captureSavedOrder();
        assertThat(order.getSide()).isEqualTo(OrderSide.SELL);
        assertThat(order.getStatus()).isEqualTo(OrderStatus.FILLED);
        // Realized P&L = proceeds 910.00 - released basis 800.00
        assertThat(order.getRealizedPnl()).isEqualTo("110.00");
        assertThat(response.realizedPnl()).isEqualTo("110.00");

        Transaction transaction = captureSavedTransaction();
        assertThat(transaction.getType()).isEqualTo(TransactionType.SELL);
        assertThat(transaction.getAmount()).isEqualTo("910.00");
        assertThat(transaction.getOrder()).isSameAs(order);

        assertThat(response.status()).isEqualTo(OrderStatus.FILLED);
    }

    @Test
    void sellEntireHoldingDeletesIt() {
        User alice = givenUserWithCash("0.00");
        givenAapl();
        Holding holding = givenAaplHolding(alice, 10, "2000.00");

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.SELL, 10));

        // The holdings table has CHECK (quantity > 0), so a fully sold position must be deleted
        verify(holdingRepository).delete(holding);
        assertThat(alice.getCashBalance()).isEqualTo("2275.00");
        assertThat(captureSavedTransaction().getAmount()).isEqualTo("2275.00");
        // A full sale releases the whole remaining basis: 2275.00 - 2000.00
        assertThat(captureSavedOrder().getRealizedPnl()).isEqualTo("275.00");
    }

    @Test
    void sellMoreThanHeldIsRecordedAsRejectedAndChangesNothing() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        Holding holding = givenAaplHolding(alice, 10, "2000.00");

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.SELL, 11));

        assertThat(response.status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(response.rejectionReason()).contains("Insufficient holdings");
        assertThat(captureSavedOrder().getStatus()).isEqualTo(OrderStatus.REJECTED);

        assertThat(alice.getCashBalance()).isEqualTo("10000.00");
        assertThat(holding.getQuantity()).isEqualTo(10);
        verify(holdingRepository, never()).delete(any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void sellWithoutAnyHoldingIsRecordedAsRejected() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.SELL, 1));

        assertThat(response.status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(response.rejectionReason()).contains("Insufficient holdings");
        assertThat(alice.getCashBalance()).isEqualTo("10000.00");
        verify(transactionRepository, never()).save(any());
    }

    // ---------- Validation, lookups and locking ----------

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {0, -5})
    void nonPositiveOrMissingQuantityIsInvalidAndTouchesNoRepository(Integer quantity) {
        assertThatThrownBy(() -> orderService.placeOrder(USER_ID, KEY, new PlaceOrderRequest("AAPL", OrderSide.BUY, quantity)))
                .isInstanceOf(InvalidOrderException.class)
                .hasMessageContaining("Quantity");
        // Can't be recorded as REJECTED either: orders.quantity has CHECK (quantity > 0)
        verifyNoInteractions(userRepository, instrumentRepository, holdingRepository,
                tradeOrderRepository, transactionRepository, snapshotRepository);
    }

    @Test
    void unknownSymbolThrowsNotFoundAndRecordsNothing() {
        when(instrumentRepository.findBySymbolForShare("ZZZZ")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.placeOrder(USER_ID, KEY, new PlaceOrderRequest("ZZZZ", OrderSide.BUY, 1)))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("ZZZZ");
        verify(tradeOrderRepository, never()).save(any());
        verify(transactionRepository, never()).save(any());
    }

    @Test
    void unknownUserThrowsNotFoundAndRecordsNothing() {
        givenAapl();
        when(userRepository.findByIdForUpdate(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.placeOrder(99L, KEY, request(OrderSide.BUY, 1)))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("99");
        verify(tradeOrderRepository, never()).save(any());
    }

    @Test
    void symbolIsNormalisedToUpperCase() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, new PlaceOrderRequest("aapl", OrderSide.BUY, 1));

        assertThat(response.symbol()).isEqualTo("AAPL");
        assertThat(response.status()).isEqualTo(OrderStatus.FILLED);
    }

    @Test
    void userRowIsLoadedWithPessimisticLockNotPlainFind() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 1));

        // Concurrency guarantee: the user row must be read with SELECT ... FOR UPDATE
        verify(userRepository).findByIdForUpdate(USER_ID);
        verify(userRepository, never()).findById(any());
    }

    @Test
    void instrumentIsLockedForShareBeforeTheUserRowIsLocked() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 1));

        // Lock order: instrument first, then user (the same order as a price change, so the two can't deadlock).
        // FOR SHARE also stops the price moving mid-order without serializing orders from different users.
        InOrder locks = inOrder(instrumentRepository, userRepository);
        locks.verify(instrumentRepository).findBySymbolForShare("AAPL");
        locks.verify(userRepository).findByIdForUpdate(USER_ID);
        verify(instrumentRepository, never()).findBySymbol(any());
    }

    // ---------- Idempotency ----------

    @Test
    void newKeyIsStoredOnTheOrderWithTheHashOfTheNormalisedRequest() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        orderService.placeOrder(USER_ID, KEY, new PlaceOrderRequest("aapl", OrderSide.BUY, 10));

        TradeOrder order = captureSavedOrder();
        assertThat(order.getIdempotencyKey()).isEqualTo(KEY);
        // Independent of the implementation: SHA-256 of "SYMBOL|SIDE|QUANTITY" with the symbol upper-cased
        assertThat(order.getRequestHash()).isEqualTo(sha256Hex("AAPL|BUY|10"));
    }

    @Test
    void keyIsLookedUpOnlyAfterTheUserLockAndBeforeAnyChange() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 1));

        // Checking before the lock would let two concurrent requests with the same key both see "not used yet"
        InOrder order = inOrder(userRepository, tradeOrderRepository, holdingRepository, transactionRepository);
        order.verify(userRepository).findByIdForUpdate(USER_ID);
        order.verify(tradeOrderRepository).findByUserIdAndIdempotencyKey(USER_ID, KEY);
        order.verify(holdingRepository).findByUserAndInstrument(alice, aapl);
        order.verify(tradeOrderRepository).save(any());
        order.verify(transactionRepository).save(any());
    }

    @Test
    void sameKeyAndSamePayloadReturnsTheOriginalOrderAndChangesNothing() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        TradeOrder original = new TradeOrder(alice, aapl, OrderSide.BUY, 10, new BigDecimal("200.00"),
                OrderStatus.FILLED, null, KEY, sha256Hex("AAPL|BUY|10"), null);
        when(tradeOrderRepository.findByUserIdAndIdempotencyKey(USER_ID, KEY)).thenReturn(Optional.of(original));

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 10));

        // The stored order, at its original price, even though the price has moved since (200.00 -> 227.50)
        assertThat(response).isEqualTo(OrderResponse.from(original));
        assertThat(response.priceAtExecution()).isEqualTo("200.00");
        assertThat(alice.getCashBalance()).isEqualTo("10000.00");
        verify(tradeOrderRepository, never()).save(any());
        verifyNoInteractions(holdingRepository, transactionRepository, snapshotRepository);
    }

    @Test
    void replayOfARejectedOrderIsStillRejected() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        TradeOrder rejected = new TradeOrder(alice, aapl, OrderSide.SELL, 5, new BigDecimal("227.50"),
                OrderStatus.REJECTED, "Insufficient holdings: requested 5 shares, held 0", KEY,
                sha256Hex("AAPL|SELL|5"), null);
        when(tradeOrderRepository.findByUserIdAndIdempotencyKey(USER_ID, KEY)).thenReturn(Optional.of(rejected));

        OrderResponse response = orderService.placeOrder(USER_ID, KEY, request(OrderSide.SELL, 5));

        assertThat(response.status()).isEqualTo(OrderStatus.REJECTED);
        assertThat(response.rejectionReason()).isEqualTo("Insufficient holdings: requested 5 shares, held 0");
        verify(tradeOrderRepository, never()).save(any());
    }

    @Test
    void sameKeyWithADifferentPayloadIsAConflictAndChangesNothing() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        TradeOrder original = new TradeOrder(alice, aapl, OrderSide.BUY, 10, new BigDecimal("227.50"),
                OrderStatus.FILLED, null, KEY, sha256Hex("AAPL|BUY|10"), null);
        when(tradeOrderRepository.findByUserIdAndIdempotencyKey(USER_ID, KEY)).thenReturn(Optional.of(original));

        assertThatThrownBy(() -> orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 11)))
                .isInstanceOf(IdempotencyKeyConflictException.class);
        assertThat(alice.getCashBalance()).isEqualTo("10000.00");
        verify(tradeOrderRepository, never()).save(any());
        verifyNoInteractions(holdingRepository, transactionRepository, snapshotRepository);
    }

    // ---------- Snapshots ----------

    @Test
    void filledOrderRecordsASnapshotAfterEveryOtherWrite() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.BUY, 1));

        // Last, so the snapshot (computed in SQL) sees the new cash, holding and order
        InOrder order = inOrder(tradeOrderRepository, transactionRepository, snapshotRepository);
        order.verify(tradeOrderRepository).save(any());
        order.verify(transactionRepository).save(any());
        order.verify(snapshotRepository).recordFor(List.of(USER_ID));
    }

    @Test
    void rejectedSellRecordsNoSnapshot() {
        User alice = givenUserWithCash("10000.00");
        givenAapl();
        givenNoAaplHolding(alice);

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.SELL, 1));

        verify(snapshotRepository, never()).recordFor(anyList());
    }

    @Test
    void sellAfterAFullSaleAndRebuyStartsFromTheNewBasisOnly() {
        User alice = givenUserWithCash("0.00");
        givenAapl();
        // Re-bought after an earlier full sale: the new holding knows nothing of the old basis
        givenAaplHolding(alice, 3, "600.00");

        orderService.placeOrder(USER_ID, KEY, request(OrderSide.SELL, 3));

        // 3 x 227.50 = 682.50 proceeds - 600.00 basis
        assertThat(captureSavedOrder().getRealizedPnl()).isEqualTo("82.50");
    }

    // ---------- Order history ----------

    @Test
    void getOrdersReturnsRequestedPageMappedToResponses() {
        User alice = new User("Alice Johnson", "alice@example.com", new BigDecimal("1000.00"));
        TradeOrder filled = new TradeOrder(alice, aapl, OrderSide.BUY, 2, new BigDecimal("227.50"), OrderStatus.FILLED, null);
        TradeOrder rejected = new TradeOrder(alice, aapl, OrderSide.SELL, 9, new BigDecimal("227.50"),
                OrderStatus.REJECTED, "Insufficient holdings");
        PageRequest pageRequest = PageRequest.of(1, 2);
        when(userRepository.existsById(USER_ID)).thenReturn(true);
        when(tradeOrderRepository.findByUserIdOrderByCreatedAtDescIdDesc(USER_ID, pageRequest))
                .thenReturn(new PageImpl<>(List.of(filled, rejected), pageRequest, 5));

        PageResponse<OrderResponse> page = orderService.getOrders(USER_ID, 1, 2);

        assertThat(page.content()).extracting(OrderResponse::status)
                .containsExactly(OrderStatus.FILLED, OrderStatus.REJECTED);
        assertThat(page.content().get(1).rejectionReason()).isEqualTo("Insufficient holdings");
        assertThat(page.page()).isEqualTo(1);
        assertThat(page.size()).isEqualTo(2);
        assertThat(page.totalElements()).isEqualTo(5);
        assertThat(page.totalPages()).isEqualTo(3);
    }

    @Test
    void getOrdersForUnknownUserThrowsNotFound() {
        when(userRepository.existsById(99L)).thenReturn(false);

        assertThatThrownBy(() -> orderService.getOrders(99L, 0, 20))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("99");
        verifyNoInteractions(tradeOrderRepository);
    }

    // ---------- Helpers ----------

    private static PlaceOrderRequest request(OrderSide side, int quantity) {
        return new PlaceOrderRequest("AAPL", side, quantity);
    }

    private static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private User givenUserWithCash(String cash) {
        User user = new User("Alice Johnson", "alice@example.com", new BigDecimal(cash));
        when(userRepository.findByIdForUpdate(USER_ID)).thenReturn(Optional.of(user));
        return user;
    }

    private void givenAapl() {
        when(instrumentRepository.findBySymbolForShare("AAPL")).thenReturn(Optional.of(aapl));
    }

    private void givenNoAaplHolding(User user) {
        when(holdingRepository.findByUserAndInstrument(user, aapl)).thenReturn(Optional.empty());
    }

    private Holding givenAaplHolding(User user, int quantity, String costBasis) {
        Holding holding = new Holding(user, aapl, quantity, new BigDecimal(costBasis));
        when(holdingRepository.findByUserAndInstrument(user, aapl)).thenReturn(Optional.of(holding));
        return holding;
    }

    private Holding captureSavedHolding() {
        ArgumentCaptor<Holding> captor = ArgumentCaptor.forClass(Holding.class);
        verify(holdingRepository).save(captor.capture());
        return captor.getValue();
    }

    private TradeOrder captureSavedOrder() {
        ArgumentCaptor<TradeOrder> captor = ArgumentCaptor.forClass(TradeOrder.class);
        verify(tradeOrderRepository).save(captor.capture());
        return captor.getValue();
    }

    private Transaction captureSavedTransaction() {
        ArgumentCaptor<Transaction> captor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionRepository).save(captor.capture());
        return captor.getValue();
    }
}
