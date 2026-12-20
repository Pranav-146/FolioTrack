-- Idempotent order placement: the client sends an Idempotency-Key with each order; a retry with the same key gets
-- the original order back instead of executing again (see OrderService.placeOrder).
--
-- The key lives on the order row itself, so storing it is part of the order's INSERT: the key and the order commit
-- or roll back together, and a failed order leaves no key behind. request_hash is the SHA-256 (hex) of the
-- normalized request (SYMBOL|SIDE|QUANTITY); a reuse of the key for a different request is refused.
--
-- Orders placed before this migration have no key: both columns are NULL, which UNIQUE ignores.
-- VARCHAR rather than CHAR(64) for the hash: Hibernate's schema validation maps String to varchar, and the CHECK
-- below already pins the length.

ALTER TABLE orders
    ADD COLUMN idempotency_key VARCHAR(64),
    ADD COLUMN request_hash    VARCHAR(64);

-- Same rule the API enforces (OrderController), so nothing else can store a key the API would refuse
ALTER TABLE orders ADD CONSTRAINT orders_idempotency_key_format_check
    CHECK (idempotency_key ~ '^[A-Za-z0-9._:-]{1,64}$');
ALTER TABLE orders ADD CONSTRAINT orders_request_hash_format_check
    CHECK (request_hash ~ '^[0-9a-f]{64}$');
-- Both or neither: a key without the request it named could never be checked
ALTER TABLE orders ADD CONSTRAINT orders_idempotency_pair_check
    CHECK ((idempotency_key IS NULL) = (request_hash IS NULL));

-- Keys are per user: two users may pick the same key. This index also serves the lookup after the user lock, and is
-- the last line of defence: even if two transactions raced past the lookup, only one could insert the key.
ALTER TABLE orders ADD CONSTRAINT orders_user_idempotency_key_unique UNIQUE (user_id, idempotency_key);
