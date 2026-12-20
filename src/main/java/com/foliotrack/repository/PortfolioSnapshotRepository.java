package com.foliotrack.repository;

import com.foliotrack.domain.PortfolioSnapshot;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface PortfolioSnapshotRepository extends JpaRepository<PortfolioSnapshot, Long> {

    // Records the CURRENT portfolio of each given user, computed in the database in one set-based statement, so a
    // price change that touches 1,000 holders is one INSERT ... SELECT, not 1,000 round trips.
    //
    // Callers must already hold the row lock of every user passed in (an order holds its user; a price change locks
    // all holders, in id order). That is what makes the snapshot consistent: no order for these users can commit
    // between the moment the values are computed and the commit of this transaction.
    //
    // - flushAutomatically: Hibernate writes the caller's pending changes (cash, holding, order, new price) first,
    //   so the SELECT below sees them.
    // - taken_at = clock_timestamp(), the time of this statement, not now() (the transaction's START time). Taken
    //   after the user locks, so it increases per user in the order the snapshots were actually made.
    // - The NOT EXISTS skips a row identical to that user's latest snapshot: an event that changed nothing visible
    //   (e.g. a price change that leaves a total unchanged) adds no duplicate point to the chart.
    //
    // Returns the number of snapshots inserted.
    @Modifying(flushAutomatically = true)
    @Query(nativeQuery = true, value = """
            INSERT INTO portfolio_snapshots (user_id, taken_at, cash, market_value, cost_basis, realized_pnl, total_value)
            SELECT c.user_id, clock_timestamp(), c.cash, c.market_value, c.cost_basis, c.realized_pnl,
                   c.cash + c.market_value
            FROM (
                SELECT u.id AS user_id,
                       u.cash_balance AS cash,
                       COALESCE((SELECT SUM(i.current_price * h.quantity)
                                 FROM holdings h JOIN instruments i ON i.id = h.instrument_id
                                 WHERE h.user_id = u.id), 0) AS market_value,
                       COALESCE((SELECT SUM(h.cost_basis) FROM holdings h WHERE h.user_id = u.id), 0) AS cost_basis,
                       COALESCE((SELECT SUM(o.realized_pnl) FROM orders o
                                 WHERE o.user_id = u.id AND o.realized_pnl IS NOT NULL), 0) AS realized_pnl
                FROM users u
                WHERE u.id IN (:userIds)
            ) c
            WHERE NOT EXISTS (
                SELECT 1
                FROM (SELECT s.cash, s.market_value, s.cost_basis, s.realized_pnl
                      FROM portfolio_snapshots s
                      WHERE s.user_id = c.user_id
                      ORDER BY s.taken_at DESC, s.id DESC
                      LIMIT 1) latest
                WHERE latest.cash = c.cash
                  AND latest.market_value = c.market_value
                  AND latest.cost_basis = c.cost_basis
                  AND latest.realized_pnl = c.realized_pnl)
            """)
    int recordFor(Collection<Long> userIds);

    // Newest first, so a limit keeps the most RECENT points of the window; the service reverses them for the chart.
    // Served by V8's index on (user_id, taken_at DESC, id DESC). id breaks ties between equal timestamps.
    @Query("""
            SELECT s FROM PortfolioSnapshot s
            WHERE s.userId = :userId AND s.takenAt >= :from AND s.takenAt < :to
            ORDER BY s.takenAt DESC, s.id DESC
            """)
    List<PortfolioSnapshot> findNewestFirstInWindow(Long userId, Instant from, Instant to, Pageable pageable);
}
