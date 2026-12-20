-- avg_cost becomes a derived 4 dp display value (cost_basis / quantity), and the "Ask your portfolio" views gain the
-- exact cost basis and realized P&L. One migration, so one transaction: the view that has to be dropped to change the
-- column type is back, with its grant, before anything can see the gap.

-- PostgreSQL refuses to change the type of a column a view uses, and CREATE OR REPLACE VIEW can't change a view
-- column's type either, so v_my_holdings is dropped and recreated (and loses its grant: re-granted below).
DROP VIEW v_my_holdings;

ALTER TABLE holdings ALTER COLUMN avg_cost TYPE NUMERIC(16, 4);

-- Recompute from the basis V7 reconstructed from history, then make the rule permanent. Java (Holding) computes it
-- with the same HALF_UP rule, so a legitimate order always satisfies the CHECK; a drift would be refused at commit.
UPDATE holdings SET avg_cost = half_up_div(cost_basis, quantity, 4);
ALTER TABLE holdings ADD CONSTRAINT holdings_avg_cost_derived_check
    CHECK (avg_cost = half_up_div(cost_basis, quantity, 4));

-- Same columns, names and order as V3's view (so existing questions keep working); cost_basis is now the stored
-- exact basis instead of avg_cost x quantity. security_barrier and the app.user_id filter are unchanged (see V3).
CREATE VIEW v_my_holdings WITH (security_barrier) AS
SELECT i.symbol,
       i.name                                      AS instrument_name,
       h.quantity,
       h.avg_cost,
       i.current_price,
       i.current_price * h.quantity                AS market_value,
       h.cost_basis,
       i.current_price * h.quantity - h.cost_basis AS unrealized_pnl
FROM holdings h
JOIN instruments i ON i.id = h.instrument_id
WHERE h.user_id = NULLIF(current_setting('app.user_id', true), '')::bigint;

-- CREATE OR REPLACE keeps the existing columns (it may only append) and the existing grant
CREATE OR REPLACE VIEW v_my_orders WITH (security_barrier) AS
SELECT o.id AS order_id,
       i.symbol,
       o.side,
       o.quantity,
       o.price_at_execution,
       o.status,
       o.rejection_reason,
       o.created_at,
       o.realized_pnl
FROM orders o
JOIN instruments i ON i.id = o.instrument_id
WHERE o.user_id = NULLIF(current_setting('app.user_id', true), '')::bigint;

CREATE OR REPLACE VIEW v_my_account WITH (security_barrier) AS
SELECT u.name,
       u.cash_balance,
       (SELECT COALESCE(SUM(o.realized_pnl), 0) FROM orders o WHERE o.user_id = u.id) AS realized_pnl_total
FROM users u
WHERE u.id = NULLIF(current_setting('app.user_id', true), '')::bigint;

-- v_my_transactions is unchanged. Grant all four again: required for the recreated view, harmless for the others.
GRANT SELECT ON v_my_account, v_my_holdings, v_my_orders, v_my_transactions TO foliotrack_readonly;
