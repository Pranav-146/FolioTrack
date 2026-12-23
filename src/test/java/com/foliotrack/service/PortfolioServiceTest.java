package com.foliotrack.service;

import com.foliotrack.domain.Holding;
import com.foliotrack.domain.Instrument;
import com.foliotrack.domain.PortfolioSnapshot;
import com.foliotrack.domain.User;
import com.foliotrack.dto.HoldingResponse;
import com.foliotrack.dto.PortfolioHistoryResponse;
import com.foliotrack.dto.PortfolioResponse;
import com.foliotrack.dto.SnapshotPoint;
import com.foliotrack.exception.InvalidRequestException;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.repository.HoldingRepository;
import com.foliotrack.repository.PortfolioSnapshotRepository;
import com.foliotrack.repository.TradeOrderRepository;
import com.foliotrack.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

// Pure unit test: Mockito replaces the repositories, so no Spring context or database is started
@ExtendWith(MockitoExtension.class)
class PortfolioServiceTest {

    private static final Long USER_ID = 1L;
    private static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");

    @Mock
    private UserRepository userRepository;

    @Mock
    private HoldingRepository holdingRepository;

    @Mock
    private TradeOrderRepository tradeOrderRepository;

    @Mock
    private PortfolioSnapshotRepository snapshotRepository;

    private PortfolioService portfolioService;

    private final User alice = new User("Alice Johnson", "alice@example.com", new BigDecimal("1000.00"));

    @BeforeEach
    void setUp() {
        portfolioService = new PortfolioService(userRepository, holdingRepository, tradeOrderRepository,
                snapshotRepository, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void emptyPortfolioHasZeroTotalsAndTotalValueEqualToCash() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(alice));
        when(holdingRepository.findByUserIdWithInstrument(USER_ID)).thenReturn(List.of());
        // SUM over no rows comes back as plain 0 from the query; the response still says 0.00
        when(tradeOrderRepository.sumRealizedPnlByUserId(USER_ID)).thenReturn(BigDecimal.ZERO);

        PortfolioResponse portfolio = portfolioService.getPortfolio(USER_ID);

        assertThat(portfolio.userId()).isEqualTo(USER_ID);
        assertThat(portfolio.name()).isEqualTo("Alice Johnson");
        assertThat(portfolio.cashBalance()).isEqualTo("1000.00");
        assertThat(portfolio.holdings()).isEmpty();
        assertThat(portfolio.totalMarketValue()).isEqualTo("0.00");
        assertThat(portfolio.totalCostBasis()).isEqualTo("0.00");
        assertThat(portfolio.totalUnrealizedPnl()).isEqualTo("0.00");
        assertThat(portfolio.totalValue()).isEqualTo("1000.00");
        assertThat(portfolio.totalRealizedPnl()).isEqualTo("0.00");
    }

    @Test
    void computesPerHoldingAndTotalValuesFromTheExactCostBasis() {
        Instrument aapl = new Instrument("AAPL", "Apple Inc.", new BigDecimal("227.50"));
        Instrument tsla = new Instrument("TSLA", "Tesla Inc.", new BigDecimal("248.90"));
        // 10 AAPL that cost 2000.00 in total -> in profit; 3 TSLA that cost 1000.00 -> at a loss.
        // 1000.00 / 3 doesn't divide evenly: the cost basis must stay 1000.00, not avg (333.3333) x 3 = 999.9999
        Holding aaplHolding = new Holding(alice, aapl, 10, new BigDecimal("2000.00"));
        Holding tslaHolding = new Holding(alice, tsla, 3, new BigDecimal("1000.00"));
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(alice));
        when(holdingRepository.findByUserIdWithInstrument(USER_ID)).thenReturn(List.of(aaplHolding, tslaHolding));
        when(tradeOrderRepository.sumRealizedPnlByUserId(USER_ID)).thenReturn(new BigDecimal("-12.34"));

        PortfolioResponse portfolio = portfolioService.getPortfolio(USER_ID);

        assertThat(portfolio.holdings()).hasSize(2);
        HoldingResponse aaplRow = portfolio.holdings().get(0);
        assertThat(aaplRow.symbol()).isEqualTo("AAPL");
        assertThat(aaplRow.name()).isEqualTo("Apple Inc.");
        assertThat(aaplRow.quantity()).isEqualTo(10);
        assertThat(aaplRow.avgCost()).isEqualTo("200.0000");
        assertThat(aaplRow.currentPrice()).isEqualTo("227.50");
        assertThat(aaplRow.marketValue()).isEqualTo("2275.00");
        assertThat(aaplRow.costBasis()).isEqualTo("2000.00");
        assertThat(aaplRow.unrealizedPnl()).isEqualTo("275.00");

        HoldingResponse tslaRow = portfolio.holdings().get(1);
        assertThat(tslaRow.avgCost()).isEqualTo("333.3333");
        assertThat(tslaRow.marketValue()).isEqualTo("746.70");
        assertThat(tslaRow.costBasis()).isEqualTo("1000.00");
        assertThat(tslaRow.unrealizedPnl()).isEqualTo("-253.30");

        assertThat(portfolio.totalMarketValue()).isEqualTo("3021.70");
        assertThat(portfolio.totalCostBasis()).isEqualTo("3000.00");
        assertThat(portfolio.totalUnrealizedPnl()).isEqualTo("21.70");
        assertThat(portfolio.totalValue()).isEqualTo("4021.70");
        assertThat(portfolio.totalRealizedPnl()).isEqualTo("-12.34");
    }

    // ---------- allocation weights (share of totalValue, in percent) ----------

    @Test
    void weightsAreEachValueOverTheTotalRoundedOnTheirOwnAndNotForcedToSumTo100() {
        Instrument aapl = new Instrument("AAPL", "Apple Inc.", new BigDecimal("227.50"));
        Instrument tsla = new Instrument("TSLA", "Tesla Inc.", new BigDecimal("248.90"));
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(alice));
        when(holdingRepository.findByUserIdWithInstrument(USER_ID)).thenReturn(List.of(
                new Holding(alice, aapl, 10, new BigDecimal("2000.00")),
                new Holding(alice, tsla, 3, new BigDecimal("1000.00"))));
        when(tradeOrderRepository.sumRealizedPnlByUserId(USER_ID)).thenReturn(BigDecimal.ZERO);

        PortfolioResponse portfolio = portfolioService.getPortfolio(USER_ID);

        // total 4021.70: 1000.00 -> 24.8651..%, 2275.00 -> 56.5681..%, 746.70 -> 18.5667..%
        assertThat(portfolio.cashWeightPercent()).isEqualTo("24.87");
        assertThat(portfolio.holdings().get(0).weightPercent()).isEqualTo("56.57");
        assertThat(portfolio.holdings().get(1).weightPercent()).isEqualTo("18.57");
        // Each is the nearest 0.01 to its exact share, so together they make 100.01, and that is reported as is:
        // nudging one to make 100.00 would show a share that is not that holding's
        assertThat(sumOfWeights(portfolio)).isEqualTo("100.01");
    }

    @Test
    void equalThirdsStayAThirdEachAndSumTo99Point99() {
        Instrument a = new Instrument("AAA", "A", new BigDecimal("1.00"));
        Instrument b = new Instrument("BBB", "B", new BigDecimal("1.00"));
        User oneDollar = new User("Bob", "bob@example.com", new BigDecimal("1.00"));
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(oneDollar));
        when(holdingRepository.findByUserIdWithInstrument(USER_ID)).thenReturn(List.of(
                new Holding(oneDollar, a, 1, new BigDecimal("1.00")),
                new Holding(oneDollar, b, 1, new BigDecimal("1.00"))));
        when(tradeOrderRepository.sumRealizedPnlByUserId(USER_ID)).thenReturn(BigDecimal.ZERO);

        PortfolioResponse portfolio = portfolioService.getPortfolio(USER_ID);

        assertThat(portfolio.cashWeightPercent()).isEqualTo("33.33");
        assertThat(portfolio.holdings()).extracting(HoldingResponse::weightPercent)
                .containsExactly(new BigDecimal("33.33"), new BigDecimal("33.33"));
        assertThat(sumOfWeights(portfolio)).isEqualTo("99.99");
    }

    @Test
    void cashOnlyIsAllCash() {
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(alice));
        when(holdingRepository.findByUserIdWithInstrument(USER_ID)).thenReturn(List.of());
        when(tradeOrderRepository.sumRealizedPnlByUserId(USER_ID)).thenReturn(BigDecimal.ZERO);

        assertThat(portfolioService.getPortfolio(USER_ID).cashWeightPercent()).isEqualTo("100.00");
    }

    @Test
    void aZeroTotalHasNoWeightsAtAllRatherThanMadeUpOnes() {
        // No cash and nothing held (the only way to a zero total: prices are > 0 by a CHECK): nothing to divide
        User broke = new User("Carol", "carol@example.com", new BigDecimal("0.00"));
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(broke));
        when(holdingRepository.findByUserIdWithInstrument(USER_ID)).thenReturn(List.of());
        when(tradeOrderRepository.sumRealizedPnlByUserId(USER_ID)).thenReturn(BigDecimal.ZERO);

        PortfolioResponse portfolio = portfolioService.getPortfolio(USER_ID);

        assertThat(portfolio.totalValue()).isEqualTo("0.00");
        assertThat(portfolio.cashWeightPercent()).isNull();
    }

    @Test
    void weightOfAZeroTotalIsNullAndOtherwiseNeverDividesByZero() {
        // Defensive, below what the schema allows: a zero total gives null for any value, never an exception
        assertThat(PortfolioService.weightPercent(new BigDecimal("0.00"), new BigDecimal("0.00"))).isNull();
        assertThat(PortfolioService.weightPercent(new BigDecimal("0.00"), new BigDecimal("12.34"))).isEqualTo("0.00");
        assertThat(PortfolioService.weightPercent(new BigDecimal("1.00"), new BigDecimal("3.00"))).isEqualTo("33.33");
        // HALF_EVEN at the second decimal: 0.125 -> 0.12, 0.135 -> 0.14
        assertThat(PortfolioService.weightPercent(new BigDecimal("1.25"), new BigDecimal("1000.00"))).isEqualTo("0.12");
        assertThat(PortfolioService.weightPercent(new BigDecimal("1.35"), new BigDecimal("1000.00"))).isEqualTo("0.14");
    }

    private static BigDecimal sumOfWeights(PortfolioResponse portfolio) {
        return portfolio.holdings().stream().map(HoldingResponse::weightPercent)
                .reduce(portfolio.cashWeightPercent(), BigDecimal::add);
    }

    @Test
    void unknownUserThrowsNotFound() {
        when(userRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> portfolioService.getPortfolio(99L))
                .isInstanceOf(NotFoundException.class)
                .hasMessageContaining("99");
        verify(holdingRepository, never()).findByUserIdWithInstrument(99L);
    }

    // The portfolio is read with several statements (user, holdings + prices, realized P&L). Under READ COMMITTED each
    // statement sees the latest commits, so an order committing between them could pair the old cash with the new
    // holdings. REPEATABLE READ gives every statement the same snapshot. Checked here so it can't be dropped silently;
    // PortfolioConsistencyIT proves the effect against a real database.
    @Test
    void portfolioIsReadInOneRepeatableReadReadOnlyTransaction() throws NoSuchMethodException {
        Transactional transactional = PortfolioService.class.getMethod("getPortfolio", Long.class)
                .getAnnotation(Transactional.class);

        assertThat(transactional.readOnly()).isTrue();
        assertThat(transactional.isolation()).isEqualTo(Isolation.REPEATABLE_READ);
    }

    // ---------- History ----------

    @Test
    void historyDefaultsToTheLast30DaysAndReturnsOldestFirst() {
        Instant from = NOW.minus(Duration.ofDays(30));
        PortfolioSnapshot newer = snapshot(NOW.minusSeconds(60), "900.00");
        PortfolioSnapshot older = snapshot(NOW.minusSeconds(3600), "1000.00");
        // The repository returns newest first, so a limit keeps the most recent rows
        when(snapshotRepository.findNewestFirstInWindow(USER_ID, from, NOW, PageRequest.of(0, 501)))
                .thenReturn(List.of(newer, older));

        PortfolioHistoryResponse history = portfolioService.getHistory(USER_ID, null, null, 500);

        assertThat(history.from()).isEqualTo(from);
        assertThat(history.to()).isEqualTo(NOW);
        assertThat(history.truncated()).isFalse();
        assertThat(history.points()).extracting(SnapshotPoint::takenAt)
                .containsExactly(older.getTakenAt(), newer.getTakenAt());
        SnapshotPoint first = history.points().get(0);
        assertThat(first.cash()).isEqualTo("1000.00");
        assertThat(first.marketValue()).isEqualTo("50.00");
        assertThat(first.costBasis()).isEqualTo("40.00");
        assertThat(first.realizedPnl()).isEqualTo("1.00");
        assertThat(first.totalValue()).isEqualTo("1050.00");
    }

    @Test
    void moreRowsThanTheLimitKeepsTheMostRecentAndSaysSo() {
        Instant from = Instant.parse("2026-12-01T00:00:00Z");
        Instant to = Instant.parse("2026-12-02T00:00:00Z");
        // limit + 1 rows come back: the extra one (the oldest) only signals that the window was cut
        List<PortfolioSnapshot> newestFirst = IntStream.range(0, 4)
                .mapToObj(i -> snapshot(to.minusSeconds(60L * (i + 1)), "100.00"))
                .toList();
        when(snapshotRepository.findNewestFirstInWindow(USER_ID, from, to, PageRequest.of(0, 4)))
                .thenReturn(newestFirst);

        PortfolioHistoryResponse history = portfolioService.getHistory(USER_ID, from, to, 3);

        assertThat(history.truncated()).isTrue();
        assertThat(history.points()).extracting(SnapshotPoint::takenAt).containsExactly(
                newestFirst.get(2).getTakenAt(), newestFirst.get(1).getTakenAt(), newestFirst.get(0).getTakenAt());
    }

    @Test
    void onlyFromGivenEndsTheWindowNow() {
        Instant from = NOW.minus(Duration.ofDays(2));
        when(snapshotRepository.findNewestFirstInWindow(USER_ID, from, NOW, PageRequest.of(0, 11))).thenReturn(List.of());

        PortfolioHistoryResponse history = portfolioService.getHistory(USER_ID, from, null, 10);

        assertThat(history.from()).isEqualTo(from);
        assertThat(history.to()).isEqualTo(NOW);
        assertThat(history.points()).isEmpty();
    }

    @Test
    void onlyToGivenStartsTheWindow30DaysEarlier() {
        Instant to = Instant.parse("2026-06-30T00:00:00Z");
        when(snapshotRepository.findNewestFirstInWindow(USER_ID, to.minus(Duration.ofDays(30)), to,
                PageRequest.of(0, 11))).thenReturn(List.of());

        assertThat(portfolioService.getHistory(USER_ID, null, to, 10).from()).isEqualTo(to.minus(Duration.ofDays(30)));
    }

    @Test
    void emptyOrReversedWindowIsRejected() {
        assertThatThrownBy(() -> portfolioService.getHistory(USER_ID, NOW, NOW, 10))
                .isInstanceOf(InvalidRequestException.class)
                .hasMessageContaining("from");
        assertThatThrownBy(() -> portfolioService.getHistory(USER_ID, NOW, NOW.minusSeconds(1), 10))
                .isInstanceOf(InvalidRequestException.class);
        verifyNoInteractions(snapshotRepository);
    }

    @Test
    void limitOutsideTheAllowedRangeIsRejected() {
        assertThatThrownBy(() -> portfolioService.getHistory(USER_ID, null, null, 0))
                .isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> portfolioService.getHistory(USER_ID, null, null, PortfolioService.MAX_HISTORY_LIMIT + 1))
                .isInstanceOf(InvalidRequestException.class);
        verify(snapshotRepository, never()).findNewestFirstInWindow(any(), any(), any(), any());
    }

    private static PortfolioSnapshot snapshot(Instant takenAt, String cash) {
        BigDecimal cashValue = new BigDecimal(cash);
        BigDecimal marketValue = new BigDecimal("50.00");
        return new PortfolioSnapshot(USER_ID, takenAt, cashValue, marketValue, new BigDecimal("40.00"),
                new BigDecimal("1.00"), cashValue.add(marketValue));
    }
}
