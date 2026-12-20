-- Exact cost basis and realized P&L, RECONSTRUCTED from order history.
--
-- Until now a holding stored only avg_cost (2 dp) and its cost basis was avg_cost x quantity. That is not the money
-- actually paid: 3 shares bought for 10.00 have avg_cost 3.33 and "basis" 9.99. From here on holdings.cost_basis is
-- the source of truth and avg_cost is derived from it (V9).
--
-- The rules (the same as Holding.addShares / Holding.sellShares in Java, so old and new orders agree to the cent):
--   BUY           basis += price x quantity                                   (exact, no rounding)
--   partial SELL  released = basis x sold / held, rounded HALF_UP to cents;   basis -= released
--   full SELL     released = all remaining basis                              (no residue on a closed position)
--   realized_pnl  = price x sold - released                                   (FILLED SELL orders only)
-- The old avg_cost is NOT used: it is already rounded, so avg_cost x quantity would bake that error in.

-- HALF_UP of numerator / denominator to `places` decimals, in exact integer arithmetic:
-- floor((2 x n x 10^p + d) / (2 x d)) / 10^p. PostgreSQL's numeric division rounds its result to an internal scale
-- first, so round(n / d, p) could in principle round twice; this can't. Positive arguments only (div() truncates
-- towards zero, which is floor only for positives); every caller passes a positive basis and share count.
-- IMMUTABLE so V9 can use it in a CHECK constraint.
CREATE FUNCTION half_up_div(numerator NUMERIC, denominator NUMERIC, places INTEGER) RETURNS NUMERIC
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE
    RETURN round(div(2 * numerator * power(10::NUMERIC, places) + denominator, 2 * denominator)
                 / power(10::NUMERIC, places), places);

ALTER TABLE holdings ADD COLUMN cost_basis NUMERIC(15, 2);
ALTER TABLE orders ADD COLUMN realized_pnl NUMERIC(15, 2);

-- Replay every position (user, instrument) through its FILLED orders in the order they happened: created_at, then
-- id for orders with the same timestamp. REJECTED orders moved nothing and are skipped. Then check the result
-- against what the database already says, and stop the migration (rolling all of it back) on any disagreement:
-- a silent "best effort" here would make every P&L figure afterwards quietly wrong.
DO $$
DECLARE
    pos        RECORD;
    ord        RECORD;  -- not "o": PL/pgSQL would take the SQL alias o below for this variable
    bad        RECORD;
    held       BIGINT;
    basis      NUMERIC(15, 2);
    released   NUMERIC(15, 2);
    stored_qty INTEGER;
BEGIN
    FOR pos IN
        SELECT DISTINCT user_id, instrument_id FROM orders WHERE status = 'FILLED' ORDER BY user_id, instrument_id
    LOOP
        held := 0;
        basis := 0;
        FOR ord IN
            SELECT id, side, quantity, price_at_execution
            FROM orders
            WHERE user_id = pos.user_id AND instrument_id = pos.instrument_id AND status = 'FILLED'
            ORDER BY created_at, id
        LOOP
            IF ord.side = 'BUY' THEN
                held := held + ord.quantity;
                basis := basis + ord.price_at_execution * ord.quantity;
            ELSE
                IF ord.quantity > held THEN
                    RAISE EXCEPTION 'V7 replay: order % sells % shares of instrument % but user % held only % at that point',
                        ord.id, ord.quantity, pos.instrument_id, pos.user_id, held;
                END IF;
                IF ord.quantity = held THEN
                    released := basis;
                ELSE
                    released := half_up_div(basis * ord.quantity, held, 2);
                END IF;
                held := held - ord.quantity;
                basis := basis - released;
                UPDATE orders SET realized_pnl = ord.price_at_execution * ord.quantity - released WHERE id = ord.id;
            END IF;
        END LOOP;

        -- The replayed position must be exactly the stored one: same share count, and no row for a closed position
        SELECT quantity INTO stored_qty
        FROM holdings WHERE user_id = pos.user_id AND instrument_id = pos.instrument_id;
        IF held = 0 THEN
            IF FOUND THEN
                RAISE EXCEPTION 'V7 replay mismatch: user % instrument %: history leaves 0 shares but holdings has %',
                    pos.user_id, pos.instrument_id, stored_qty;
            END IF;
        ELSIF NOT FOUND OR stored_qty <> held THEN
            RAISE EXCEPTION 'V7 replay mismatch: user % instrument %: history gives % shares but holdings has %',
                pos.user_id, pos.instrument_id, held, COALESCE(stored_qty::TEXT, 'no row');
        ELSE
            UPDATE holdings SET cost_basis = basis WHERE user_id = pos.user_id AND instrument_id = pos.instrument_id;
        END IF;
    END LOOP;

    -- A holding that no FILLED order explains (its basis was never set) can't be given an honest cost basis
    SELECT user_id, instrument_id, quantity INTO bad FROM holdings WHERE cost_basis IS NULL ORDER BY id LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'V7 replay mismatch: user % instrument %: holdings has % shares but no FILLED order history',
            bad.user_id, bad.instrument_id, bad.quantity;
    END IF;

    -- Cash: every FILLED order moved exactly price x quantity, recorded as one transaction of the same user and type;
    -- a REJECTED order moved nothing. This is what the replay assumed, so check it holds for every order.
    SELECT o.id, o.status, o.side, o.price_at_execution * o.quantity AS expected, t.n, t.type, t.amount INTO bad
    FROM orders o
    CROSS JOIN LATERAL (
        SELECT count(*) AS n, min(tr.type) AS type, min(tr.amount) AS amount,
               coalesce(bool_and(tr.user_id = o.user_id), true) AS same_user
        FROM transactions tr
        WHERE tr.order_id = o.id
    ) t
    WHERE (o.status = 'FILLED'
           AND (t.n <> 1 OR t.type <> o.side OR t.amount <> o.price_at_execution * o.quantity OR NOT t.same_user))
       OR (o.status = 'REJECTED' AND t.n <> 0)
    ORDER BY o.id
    LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'V7 replay mismatch: % % order % should have moved % but has % transaction(s) (type %, amount %)',
            bad.status, bad.side, bad.id, CASE WHEN bad.status = 'FILLED' THEN bad.expected::TEXT ELSE 'nothing' END,
            bad.n, bad.type, bad.amount;
    END IF;
END
$$;

ALTER TABLE holdings ALTER COLUMN cost_basis SET NOT NULL;

-- Missing CHECKs, now that the data has been verified against them.
-- A position that still has shares has a positive basis: every buy adds at least 0.01 per share, and a partial sale
-- keeps basis >= 0.01 x shares (in cents, basis = held + e with e >= 0 releases sold + round(e x sold / held),
-- which is at most sold + e because sold < held).
ALTER TABLE holdings ADD CONSTRAINT holdings_cost_basis_positive_check CHECK (cost_basis > 0);
-- Realized P&L exists exactly on FILLED SELL orders
ALTER TABLE orders ADD CONSTRAINT orders_realized_pnl_check
    CHECK ((status = 'FILLED' AND side = 'SELL') = (realized_pnl IS NOT NULL));
-- A rejection always says why, and a fill never carries a reason
ALTER TABLE orders ADD CONSTRAINT orders_rejection_reason_check
    CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL));
-- Instruments can't be priced at 0 or below (V1), so neither can an execution
ALTER TABLE orders ADD CONSTRAINT orders_price_positive_check CHECK (price_at_execution > 0);

-- Total realized P&L is SUM(realized_pnl) over a user's sells: the portfolio endpoint and every snapshot need it.
-- Partial and covering, so the sum is read from the index alone and the (many more) BUY/REJECTED rows aren't in it.
CREATE INDEX idx_orders_user_realized_pnl ON orders (user_id) INCLUDE (realized_pnl) WHERE realized_pnl IS NOT NULL;
