package com.foliotrack.service;

import com.foliotrack.domain.Holding;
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
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

@Service
public class PortfolioService {

    // Scale 2 so an empty portfolio reports "0.00", consistent with every other money value
    private static final BigDecimal ZERO_MONEY = BigDecimal.ZERO.setScale(2);

    static final Duration DEFAULT_HISTORY_WINDOW = Duration.ofDays(30);
    public static final int MAX_HISTORY_LIMIT = 2000;

    private final UserRepository userRepository;
    private final HoldingRepository holdingRepository;
    private final TradeOrderRepository tradeOrderRepository;
    private final PortfolioSnapshotRepository snapshotRepository;
    private final Clock clock;

    public PortfolioService(UserRepository userRepository, HoldingRepository holdingRepository,
                            TradeOrderRepository tradeOrderRepository, PortfolioSnapshotRepository snapshotRepository,
                            Clock clock) {
        this.userRepository = userRepository;
        this.holdingRepository = holdingRepository;
        this.tradeOrderRepository = tradeOrderRepository;
        this.snapshotRepository = snapshotRepository;
        this.clock = clock;
    }

    // Three statements: the user (cash), the holdings with their instruments (prices), the realized P&L total.
    // Under the default READ COMMITTED, each statement sees whatever was committed when IT started, so an order
    // committing between two of them could produce a portfolio that never existed (the old cash next to the new
    // holding: money appears to vanish or double). REPEATABLE READ takes one snapshot at the first statement and
    // uses it for all three, so every response is a state that really existed at one instant.
    // Read-only, so it can never hit a serialization failure, and it takes no locks: orders don't wait for it.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PortfolioResponse getPortfolio(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new NotFoundException("User not found: " + userId));

        List<HoldingResponse> holdings = holdingRepository.findByUserIdWithInstrument(userId).stream()
                .map(PortfolioService::toHoldingResponse)
                .toList();

        BigDecimal totalMarketValue = sum(holdings, HoldingResponse::marketValue);
        BigDecimal totalCostBasis = sum(holdings, HoldingResponse::costBasis);
        // The query returns plain 0 when there are no sells yet; setScale makes it "0.00" (exact, never rounds)
        BigDecimal totalRealizedPnl = tradeOrderRepository.sumRealizedPnlByUserId(userId).setScale(2);

        return new PortfolioResponse(
                userId,
                user.getName(),
                user.getCashBalance(),
                holdings,
                totalMarketValue,
                totalCostBasis,
                totalMarketValue.subtract(totalCostBasis),
                user.getCashBalance().add(totalMarketValue),
                totalRealizedPnl);
    }

    // The performance chart: recorded snapshots in [from, to), oldest first. Defaults: the last 30 days up to now.
    // At most `limit` points; if the window holds more, the most RECENT ones are returned and truncated is true
    // (narrow the window to see older ones). One row more than the limit is fetched only to detect that.
    @Transactional(readOnly = true)
    public PortfolioHistoryResponse getHistory(Long userId, Instant from, Instant to, int limit) {
        if (limit < 1 || limit > MAX_HISTORY_LIMIT) {
            throw new InvalidRequestException("limit must be between 1 and " + MAX_HISTORY_LIMIT);
        }
        Instant end = to != null ? to : clock.instant();
        Instant start = from != null ? from : end.minus(DEFAULT_HISTORY_WINDOW);
        if (!start.isBefore(end)) {
            throw new InvalidRequestException("from must be before to");
        }

        List<PortfolioSnapshot> newestFirst =
                snapshotRepository.findNewestFirstInWindow(userId, start, end, PageRequest.of(0, limit + 1));
        boolean truncated = newestFirst.size() > limit;
        List<SnapshotPoint> points = new ArrayList<>(newestFirst.subList(0, Math.min(limit, newestFirst.size()))
                .stream().map(SnapshotPoint::from).toList());
        Collections.reverse(points);
        return new PortfolioHistoryResponse(start, end, truncated, points);
    }

    private static HoldingResponse toHoldingResponse(Holding holding) {
        BigDecimal quantity = BigDecimal.valueOf(holding.getQuantity());
        BigDecimal currentPrice = holding.getInstrument().getCurrentPrice();
        // Price (scale 2) x whole shares (scale 0) is exact at scale 2, so no rounding is involved
        BigDecimal marketValue = currentPrice.multiply(quantity);
        // The stored exact basis, never avg_cost x quantity (which would re-introduce the rounding avg_cost carries)
        BigDecimal costBasis = holding.getCostBasis();

        return new HoldingResponse(
                holding.getInstrument().getSymbol(),
                holding.getInstrument().getName(),
                holding.getQuantity(),
                holding.getAvgCost(),
                currentPrice,
                marketValue,
                costBasis,
                marketValue.subtract(costBasis));
    }

    private static BigDecimal sum(List<HoldingResponse> holdings, Function<HoldingResponse, BigDecimal> field) {
        return holdings.stream().map(field).reduce(ZERO_MONEY, BigDecimal::add);
    }
}
