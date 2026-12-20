package com.foliotrack.repository;

import com.foliotrack.domain.TradeOrder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.math.BigDecimal;
import java.util.Optional;

public interface TradeOrderRepository extends JpaRepository<TradeOrder, Long> {

    // Newest first, served by the (user_id, created_at DESC) index; id breaks ties between same-instant orders.
    // The entity graph fetches each order's instrument in the same query, since the response needs its symbol.
    @EntityGraph(attributePaths = "instrument")
    Page<TradeOrder> findByUserIdOrderByCreatedAtDescIdDesc(Long userId, Pageable pageable);

    // The idempotency lookup. Served by V6's UNIQUE (user_id, idempotency_key) index; at most one row by construction.
    // The instrument is fetched too: a replay answers with the stored order, which includes its symbol.
    @EntityGraph(attributePaths = "instrument")
    Optional<TradeOrder> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);

    // Total realized P&L. Only FILLED SELL orders have a value (V7's CHECK), and COALESCE turns "no sells yet" into 0
    // instead of NULL. The IS NOT NULL changes no result (SUM skips NULLs anyway) but lets PostgreSQL use V7's partial
    // index, whose predicate the query must imply: an index-only scan over this user's sells instead of all orders.
    @Query("SELECT COALESCE(SUM(o.realizedPnl), 0) FROM TradeOrder o WHERE o.user.id = :userId AND o.realizedPnl IS NOT NULL")
    BigDecimal sumRealizedPnlByUserId(Long userId);
}
