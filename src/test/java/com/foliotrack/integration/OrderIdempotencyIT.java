package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

// Idempotency-Key on real PostgreSQL, through the real HTTP stack: the user-row lock, the lookup after it, the
// UNIQUE (user_id, idempotency_key) constraint and the rollback of a failed order all take part.
class OrderIdempotencyIT extends AbstractPostgresIT {

    private static final int PARALLEL_REQUESTS = 10;

    // The case idempotency exists for: a client retries while the first attempt is still running. All requests
    // queue on the user's row lock; the first executes, every later one finds its order after the lock.
    // If the key were checked BEFORE the lock, several would see "unused", execute, and all but one would then
    // fail on the UNIQUE constraint with a 409: different responses, which this test refuses.
    @Test
    void simultaneousRequestsWithOneKeyPlaceExactlyOneOrderAndAllGetTheSameAnswer() throws Exception {
        TestUser user = registerUser();
        String symbol = createInstrument("12.34");
        String key = UUID.randomUUID().toString();

        List<ResponseEntity<String>> responses = allAtOnce(Collections.nCopies(PARALLEL_REQUESTS,
                () -> placeOrder(user, key, symbol, "BUY", 3)));

        for (ResponseEntity<String> response : responses) {
            assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.CREATED);
            // Byte-for-byte the same body: same order id, price, status and createdAt
            assertThat(response.getBody()).isEqualTo(responses.getFirst().getBody());
        }
        assertThat(json(responses.getFirst()).get("status").asText()).isEqualTo("FILLED");
        assertThat(countOrders(user.id(), key)).isEqualTo(1);
        assertThat(superuser().queryForObject("SELECT count(*) FROM transactions WHERE user_id = ?", Integer.class,
                user.id())).isEqualTo(1);
        // Charged once: 100000.00 - 3 x 12.34
        assertThat(portfolio(user).get("cashBalance").decimalValue()).isEqualByComparingTo("99962.98");
    }

    @Test
    void retryAfterTheFactReturnsTheOriginalOrderEvenAfterThePriceMoved() {
        TestUser user = registerUser();
        String symbol = createInstrument("10.00");
        String key = UUID.randomUUID().toString();

        ResponseEntity<String> first = placeOrder(user, key, symbol, "BUY", 2);
        assertThat(setPrice(adminToken(), symbol, "11.00").getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> retry = placeOrder(user, key, symbol, "BUY", 2);

        assertThat(retry.getStatusCode()).isEqualTo(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(retry.getBody()).isEqualTo(first.getBody());
        assertThat(json(retry).get("priceAtExecution").decimalValue()).isEqualByComparingTo("10.00");
        assertThat(countOrders(user.id(), key)).isEqualTo(1);
        assertThat(portfolio(user).get("cashBalance").decimalValue()).isEqualByComparingTo("99980.00");
    }

    @Test
    void rejectedOrderReplaysAsRejected() {
        TestUser user = registerUser();
        String symbol = createInstrument("10.00");
        String key = UUID.randomUUID().toString();

        ResponseEntity<String> first = placeOrder(user, key, symbol, "SELL", 5);
        // Now the sale would succeed, but a replay answers what happened, it doesn't try again
        filled(placeOrder(user, symbol, "BUY", 5));
        ResponseEntity<String> retry = placeOrder(user, key, symbol, "SELL", 5);

        assertThat(json(first).get("status").asText()).isEqualTo("REJECTED");
        assertThat(retry.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(retry.getBody()).isEqualTo(first.getBody());
        assertThat(countOrders(user.id(), key)).isEqualTo(1);
        assertThat(portfolio(user).at("/holdings/0/quantity").asInt()).isEqualTo(5);
    }

    @Test
    void sameKeyForADifferentOrderIsRefusedWith422AndChangesNothing() {
        TestUser user = registerUser();
        String symbol = createInstrument("10.00");
        String key = UUID.randomUUID().toString();
        filled(placeOrder(user, key, symbol, "BUY", 1));
        JsonNode before = portfolio(user);

        ResponseEntity<String> conflict = placeOrder(user, key, symbol, "BUY", 2);

        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        JsonNode error = json(conflict);
        assertThat(error.get("status").asInt()).isEqualTo(422);
        assertThat(error.get("path").asText()).isEqualTo("/api/me/orders");
        assertThat(error.get("message").asText()).contains("Idempotency-Key");
        assertThat(countOrders(user.id(), key)).isEqualTo(1);
        assertThat(portfolio(user)).isEqualTo(before);
    }

    // Keys are scoped to the user: two users who happen to pick the same key each get their own order
    @Test
    void twoUsersMayUseTheSameKey() {
        TestUser alice = registerUser();
        TestUser bob = registerUser();
        String symbol = createInstrument("10.00");
        String key = "shared-key-" + UUID.randomUUID();

        JsonNode aliceOrder = filled(placeOrder(alice, key, symbol, "BUY", 1));
        JsonNode bobOrder = filled(placeOrder(bob, key, symbol, "BUY", 1));

        assertThat(aliceOrder.get("id").asLong()).isNotEqualTo(bobOrder.get("id").asLong());
        assertThat(countOrders(alice.id(), key)).isEqualTo(1);
        assertThat(countOrders(bob.id(), key)).isEqualTo(1);
    }

    // The order fails at its LAST write (the transaction row), after cash, holding and order were already written in
    // the same database transaction. All of it must roll back, the key included, so the client's retry, which is
    // exactly what the key is for, executes the order normally.
    @Test
    void failedOrderLeavesNoKeyBehindAndTheRetrySucceeds() {
        TestUser user = registerUser();
        String symbol = createInstrument("10.00");
        String key = UUID.randomUUID().toString();
        String trigger = "it_fail_" + user.id();
        superuser().execute("""
                CREATE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.user_id = %2$d THEN
                        RAISE EXCEPTION 'simulated failure while recording the transaction';
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER %1$s BEFORE INSERT ON transactions FOR EACH ROW EXECUTE FUNCTION %1$s();
                """.formatted(trigger, user.id()));
        ResponseEntity<String> failed;
        try {
            failed = placeOrder(user, key, symbol, "BUY", 4);
        } finally {
            superuser().execute("DROP TRIGGER %1$s ON transactions; DROP FUNCTION %1$s();".formatted(trigger));
        }

        assertThat(failed.getStatusCode().is5xxServerError()).as(failed.getBody()).isTrue();
        assertThat(countOrders(user.id(), key)).isZero();
        assertThat(superuser().queryForObject("SELECT count(*) FROM holdings WHERE user_id = ?", Integer.class,
                user.id())).isZero();
        assertThat(portfolio(user).get("cashBalance").decimalValue()).isEqualByComparingTo("100000.00");
        // Only the registration snapshot: the failed order's snapshot rolled back too
        assertThat(snapshotsOf(user.id())).hasSize(1);

        JsonNode retried = filled(placeOrder(user, key, symbol, "BUY", 4));

        assertThat(retried.get("quantity").asInt()).isEqualTo(4);
        assertThat(countOrders(user.id(), key)).isEqualTo(1);
        assertThat(portfolio(user).get("cashBalance").decimalValue()).isEqualByComparingTo("99960.00");
    }

    @Test
    void orderWithoutAKeyIsRefusedBeforeAnythingHappens() {
        TestUser user = registerUser();

        ResponseEntity<String> response = post("/api/me/orders", user.token(),
                Map.of("symbol", "AAPL", "side", "BUY", "quantity", 1));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).get("message").asText()).contains("Idempotency-Key");
        assertThat(superuser().queryForObject("SELECT count(*) FROM orders WHERE user_id = ?", Integer.class,
                user.id())).isZero();
    }

    private static int countOrders(long userId, String key) {
        return superuser().queryForObject("SELECT count(*) FROM orders WHERE user_id = ? AND idempotency_key = ?",
                Integer.class, userId, key);
    }
}
