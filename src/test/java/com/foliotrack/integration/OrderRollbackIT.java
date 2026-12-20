package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

// A REAL database failure in the middle of an order, and proof that the order left no trace at all.
//
// The failure is a test-only trigger, scoped to one user id, that raises on one table's INSERT. Two places:
//   - transactions:        after the cash change, the holding change and the order row were written;
//   - portfolio_snapshots: the LAST write of a FILLED order, after everything else, including the transaction row.
// For four kinds of order (BUY into a new position, BUY topping one up, partial SELL, full SELL that deletes the
// holding row), so every write path (holding INSERT, UPDATE, DELETE; cash debit and credit) has to roll back.
//
// "No trace" is checked as a fingerprint of every row the user owns (users, holdings, orders, transactions,
// snapshots) taken before and after, compared as text: a single changed cent, an extra row or a missing row fails.
// Then the client's retry with the SAME Idempotency-Key, once the fault is gone, must execute exactly once.
class OrderRollbackIT extends AbstractPostgresIT {

    enum Fault { TRANSACTIONS, SNAPSHOTS }

    enum Kind { BUY_NEW_POSITION, BUY_TOP_UP, PARTIAL_SELL, FULL_SELL }

    static Stream<Arguments> faultsAndKinds() {
        List<Arguments> cases = new ArrayList<>();
        for (Fault fault : Fault.values()) {
            for (Kind kind : Kind.values()) {
                cases.add(Arguments.of(fault, kind));
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{1} failing at the {0} insert")
    @MethodSource("faultsAndKinds")
    void failedOrderRollsBackCompletelyAndTheRetryExecutesOnce(Fault fault, Kind kind) {
        TestUser user = registerUser();
        String held = createInstrument("10.00");
        String fresh = createInstrument("20.00");
        filled(placeOrder(user, held, "BUY", 10));
        String symbol = kind == Kind.BUY_NEW_POSITION ? fresh : held;
        String side = kind == Kind.BUY_NEW_POSITION || kind == Kind.BUY_TOP_UP ? "BUY" : "SELL";
        int quantity = kind == Kind.FULL_SELL ? 10 : 3;
        String key = UUID.randomUUID().toString();
        String before = rowsOf(user.id());

        ResponseEntity<String> failed;
        String trigger = installFault(fault, user.id());
        try {
            failed = placeOrder(user, key, symbol, side, quantity);
        } finally {
            superuser().execute("DROP TRIGGER %1$s ON %2$s; DROP FUNCTION %1$s();".formatted(trigger, table(fault)));
        }

        assertThat(failed.getStatusCode().is5xxServerError()).as(failed.getBody()).isTrue();
        assertThat(rowsOf(user.id())).as("every row of the user after the failed order").isEqualTo(before);
        assertThat(superuser().queryForObject("SELECT count(*) FROM orders WHERE user_id = ? AND idempotency_key = ?",
                Integer.class, user.id(), key)).as("idempotency key left behind").isZero();

        JsonNode retried = filled(placeOrder(user, key, symbol, side, quantity));
        JsonNode replayed = filled(placeOrder(user, key, symbol, side, quantity));

        assertThat(replayed.get("id").asLong()).isEqualTo(retried.get("id").asLong());
        assertThat(superuser().queryForObject("SELECT count(*) FROM orders WHERE user_id = ? AND idempotency_key = ?",
                Integer.class, user.id(), key)).isEqualTo(1);
        // Initial BUY + the retried order: two transactions, and one snapshot each plus the registration snapshot
        assertThat(superuser().queryForObject("SELECT count(*) FROM transactions WHERE user_id = ?", Integer.class,
                user.id())).isEqualTo(2);
        assertThat(snapshotsOf(user.id())).hasSize(3);
        BigDecimal price = new BigDecimal(kind == Kind.BUY_NEW_POSITION ? "20.00" : "10.00");
        BigDecimal amount = price.multiply(BigDecimal.valueOf(quantity));
        BigDecimal expectedCash = new BigDecimal("99900.00").add(side.equals("BUY") ? amount.negate() : amount);
        assertThat(portfolio(user).get("cashBalance").decimalValue()).isEqualByComparingTo(expectedCash);
    }

    // A plpgsql trigger that raises for this user only, so ITs running alongside are unaffected
    private static String installFault(Fault fault, long userId) {
        String name = "it_fault_" + fault.name().toLowerCase() + "_" + userId;
        superuser().execute("""
                CREATE FUNCTION %1$s() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.user_id = %2$d THEN
                        RAISE EXCEPTION 'simulated failure on %% insert', TG_TABLE_NAME;
                    END IF;
                    RETURN NEW;
                END $$;
                CREATE TRIGGER %1$s BEFORE INSERT ON %3$s FOR EACH ROW EXECUTE FUNCTION %1$s();
                """.formatted(name, userId, table(fault)));
        return name;
    }

    private static String table(Fault fault) {
        return fault == Fault.TRANSACTIONS ? "transactions" : "portfolio_snapshots";
    }
}
