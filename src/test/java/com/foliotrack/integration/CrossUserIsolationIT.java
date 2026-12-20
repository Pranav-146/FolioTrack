package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Two real users with real trades. Each one's token must only ever show their own data, on every user-scoped
// endpoint, including the ask feature, where the SQL runs as the read-only role through the v_my_* views.
class CrossUserIsolationIT extends AbstractPostgresIT {

    private TestUser alice;
    private TestUser bob;

    @BeforeEach
    void twoUsersWithDifferentTrades() {
        alice = registerUser();
        bob = registerUser();
        buy(alice, "AAPL", 1);
        buy(bob, "KO", 2);
    }

    @Test
    void portfolioShowsOnlyTheCallersHoldings() {
        assertThat(symbols(json(get("/api/me/portfolio", alice.token())).get("holdings"))).containsExactly("AAPL");
        assertThat(symbols(json(get("/api/me/portfolio", bob.token())).get("holdings"))).containsExactly("KO");
    }

    @Test
    void orderHistoryShowsOnlyTheCallersOrders() {
        JsonNode aliceOrders = json(get("/api/me/orders", alice.token())).get("content");
        JsonNode bobOrders = json(get("/api/me/orders", bob.token())).get("content");

        assertThat(symbols(aliceOrders)).containsExactly("AAPL");
        assertThat(symbols(bobOrders)).containsExactly("KO");
    }

    @Test
    void transactionHistoryShowsOnlyTheCallersTransactions() {
        List<Long> aliceOrderIds = superuser().queryForList("SELECT id FROM orders WHERE user_id = ?", Long.class,
                alice.id());
        JsonNode aliceTransactions = json(get("/api/me/transactions", alice.token())).get("content");

        assertThat(aliceTransactions).hasSize(1);
        assertThat(aliceTransactions.get(0).get("orderId").asLong()).isIn(aliceOrderIds);
        assertThat(json(get("/api/me/transactions", bob.token())).get("totalElements").asLong()).isEqualTo(1);
    }

    // The old id-in-the-URL endpoints are gone, so there is nothing to point at another user
    @Test
    void anotherUsersIdCannotBeAddressed() {
        assertThat(get("/api/users/" + bob.id() + "/portfolio", alice.token()).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    // The LLM asks for "all holdings"; the view filters by the caller's app.user_id, so Alice's answer is built
    // from Alice's row only, and Bob's from Bob's. Checked on what was sent to the (mocked) summarizer.
    @Test
    void askSeesOnlyTheCallersRows() {
        when(llmClient.complete(anyString(), anyString()))
                .thenReturn("SELECT symbol, quantity FROM v_my_holdings", "Alice's answer",
                        "SELECT symbol, quantity FROM v_my_holdings", "Bob's answer");

        ResponseEntity<String> aliceAsk = post("/api/me/ask", alice.token(), Map.of("question", "What do I hold?"));
        ResponseEntity<String> bobAsk = post("/api/me/ask", bob.token(), Map.of("question", "What do I hold?"));

        assertThat(aliceAsk.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(aliceAsk).get("rowCount").asInt()).isEqualTo(1);
        assertThat(json(bobAsk).get("rowCount").asInt()).isEqualTo(1);

        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llmClient, times(4)).complete(anyString(), prompts.capture());
        String aliceRows = prompts.getAllValues().get(1);
        String bobRows = prompts.getAllValues().get(3);
        assertThat(aliceRows).contains("AAPL").doesNotContain("KO");
        assertThat(bobRows).contains("KO").doesNotContain("AAPL");
    }

    private void buy(TestUser user, String symbol, int quantity) {
        ResponseEntity<String> order = post("/api/me/orders", user.token(),
                Map.of("symbol", symbol, "side", "BUY", "quantity", quantity));
        assertThat(order.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(json(order).get("status").asText()).isEqualTo("FILLED");
    }

    private static List<String> symbols(JsonNode array) {
        List<String> symbols = new ArrayList<>();
        array.forEach(node -> symbols.add(node.get("symbol").asText()));
        return symbols;
    }
}
