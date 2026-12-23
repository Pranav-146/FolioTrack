package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
        when(llmClient.complete(anyString(), anyString(), any()))
                .thenReturn("SELECT symbol, quantity FROM v_my_holdings", "Alice's answer",
                        "SELECT symbol, quantity FROM v_my_holdings", "Bob's answer");

        ResponseEntity<String> aliceAsk = post("/api/me/ask", alice.token(), Map.of("question", "What do I hold?"));
        ResponseEntity<String> bobAsk = post("/api/me/ask", bob.token(), Map.of("question", "What do I hold?"));

        assertThat(aliceAsk.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(aliceAsk).get("rowCount").asInt()).isEqualTo(1);
        assertThat(json(bobAsk).get("rowCount").asInt()).isEqualTo(1);

        ArgumentCaptor<String> prompts = ArgumentCaptor.forClass(String.class);
        verify(llmClient, times(4)).complete(anyString(), prompts.capture(), any());
        String aliceRows = prompts.getAllValues().get(1);
        String bobRows = prompts.getAllValues().get(3);
        assertThat(aliceRows).contains("AAPL").doesNotContain("KO");
        assertThat(bobRows).contains("KO").doesNotContain("AAPL");
    }

    // The user id comes only from the token. Alice puts Bob's id everywhere a client could: query parameters on every
    // read, the order body, and the old id-in-the-path URLs. She always gets her own data (unknown parameters and
    // properties are ignored) or a 404, never Bob's.
    @Test
    void aUserIdSuppliedByTheClientIsIgnoredEverywhere() {
        String bobId = String.valueOf(bob.id());
        // History with a fixed window: its default window ends at "now", which differs between two calls
        for (String path : List.of("/api/me/portfolio?page=0", "/api/me/orders?page=0", "/api/me/transactions?page=0",
                "/api/me/portfolio/history?from=2020-01-01T00:00:00Z&to=2100-01-01T00:00:00Z")) {
            ResponseEntity<String> response = get(path + "&userId=" + bobId + "&user_id=" + bobId + "&id=" + bobId,
                    alice.token());
            assertThat(response.getStatusCode()).as(path).isEqualTo(HttpStatus.OK);
            assertThat(response.getBody()).as(path).isEqualTo(get(path, alice.token()).getBody());
        }
        assertThat(json(get("/api/me/portfolio?userId=" + bobId, alice.token())).get("userId").asLong())
                .isEqualTo(alice.id());

        // An order whose body names Bob is placed for Alice, the token's owner
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(alice.token());
        headers.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<String> order = rest.exchange("/api/me/orders?userId=" + bobId, HttpMethod.POST,
                new HttpEntity<>(Map.of("symbol", "KO", "side", "BUY", "quantity", 1, "userId", bob.id(),
                        "user_id", bob.id()), headers), String.class);
        long orderId = filled(order).get("id").asLong();
        assertThat(superuser().queryForObject("SELECT user_id FROM orders WHERE id = ?", Long.class, orderId))
                .isEqualTo(alice.id());

        for (String path : List.of("/api/users/" + bobId + "/portfolio", "/api/users/" + bobId + "/orders",
                "/api/users/" + bobId + "/transactions", "/api/users/" + bobId + "/ask")) {
            assertThat(get(path, alice.token()).getStatusCode()).as("GET " + path).isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThat(post("/api/users/" + bobId + "/orders", alice.token(), Map.of("symbol", "KO", "side", "BUY",
                "quantity", 1)).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // Everything Alice does (trade, ask, read) leaves every byte of Bob's data, through the API and in the
    // database, exactly as it was
    @Test
    void aUsersActivityNeverChangesAnotherUsersData() {
        String bobBefore = bobsView();
        when(llmClient.complete(anyString(), anyString(), any())).thenReturn("SELECT symbol FROM v_my_holdings", "answer");

        filled(placeOrder(alice, "KO", "BUY", 3));
        filled(placeOrder(alice, "AAPL", "SELL", 1));
        assertThat(json(placeOrder(alice, "KO", "SELL", 1000)).get("status").asText()).isEqualTo("REJECTED");
        assertThat(post("/api/me/ask", alice.token(), Map.of("question", "What do I hold?")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        get("/api/me/portfolio/history", alice.token());

        assertThat(bobsView()).isEqualTo(bobBefore);
    }

    // After logout, Alice's old token can neither read nor change anything, and nothing is written
    @Test
    void aRevokedTokenCanNeitherTradeNorAsk() {
        String aliceBefore = rowsOf(alice.id());
        assertThat(post("/api/auth/logout", alice.token(), null).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        String aliceAfterLogout = rowsOf(alice.id());

        assertThat(placeOrder(alice, "KO", "BUY", 1).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post("/api/me/ask", alice.token(), Map.of("question", "What do I hold?")).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/me/orders", alice.token()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(rowsOf(alice.id())).isEqualTo(aliceAfterLogout);
        // Logout itself changed only the token version, not the portfolio
        assertThat(aliceAfterLogout.replaceAll("\"token_version\": \\d+", ""))
                .isEqualTo(aliceBefore.replaceAll("\"token_version\": \\d+", ""));
        verify(llmClient, times(0)).complete(anyString(), anyString(), any());
    }

    // Bob's data as Bob sees it through every user-scoped endpoint, plus his rows in the database
    private String bobsView() {
        StringBuilder view = new StringBuilder(rowsOf(bob.id()));
        for (String path : List.of("/api/me/portfolio", "/api/me/orders", "/api/me/transactions",
                "/api/me/portfolio/history?from=2020-01-01T00:00:00Z&to=2100-01-01T00:00:00Z")) {
            view.append('\n').append(get(path, bob.token()).getBody());
        }
        return view.toString();
    }

    private void buy(TestUser user, String symbol, int quantity) {
        filled(placeOrder(user, symbol, "BUY", quantity));
    }

    private static List<String> symbols(JsonNode array) {
        List<String> symbols = new ArrayList<>();
        array.forEach(node -> symbols.add(node.get("symbol").asText()));
        return symbols;
    }
}
