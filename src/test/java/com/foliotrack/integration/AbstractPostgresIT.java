package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foliotrack.llm.LlmClient;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

// Base class for integration tests: the whole application (real security filters, real JPA, real Flyway) on a
// random port, against a real PostgreSQL 16 set up exactly like a fresh docker compose volume (role bootstrap
// script, then Flyway as the migration role, then the app as the runtime role).
//
// One container for the whole test run: started once in a static block and shared by every subclass (Testcontainers'
// Ryuk sidecar removes it when the JVM exits). The Spring context is cached across classes too, since they all
// share this configuration. Isolation therefore comes from data, not from fresh databases: every test registers
// its own users with unique emails, and each class deletes what it created in @AfterAll. No test relies on the
// seeded demo users.
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class AbstractPostgresIT {

    protected static final PostgreSQLContainer<?> POSTGRES = FolioTrackDatabase.freshWithRoleBootstrap();
    protected static final String PASSWORD = "correct-horse-battery";

    // Users created by the running class, deleted afterwards
    private static final Set<Long> createdUserIds = ConcurrentHashMap.newKeySet();

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        FolioTrackDatabase.applicationProperties(POSTGRES).forEach((key, value) -> registry.add(key, () -> value));
    }

    // No real LLM calls in tests; tests that use /ask stub it
    @MockitoBean
    protected LlmClient llmClient;

    @Autowired
    protected TestRestTemplate rest;

    @Autowired
    protected ObjectMapper objectMapper;

    protected record TestUser(long id, String email, String token) {
    }

    @AfterAll
    static void deleteCreatedUsers() {
        if (createdUserIds.isEmpty()) {
            return;
        }
        Long[] ids = createdUserIds.toArray(Long[]::new);
        JdbcTemplate jdbc = superuser();
        for (String table : List.of("portfolio_snapshots", "transactions", "orders", "holdings")) {
            jdbc.update("DELETE FROM " + table + " WHERE user_id = ANY (?)", (Object) ids);
        }
        jdbc.update("DELETE FROM users WHERE id = ANY (?)", (Object) ids);
        createdUserIds.clear();
    }

    // ---------- helpers ----------

    protected static String uniqueEmail(String prefix) {
        return prefix + "-" + UUID.randomUUID() + "@example.com";
    }

    protected TestUser registerUser() {
        return registerUser(uniqueEmail("it"));
    }

    protected TestUser registerUser(String email) {
        ResponseEntity<String> response = post("/api/auth/register", null,
                Map.of("name", "IT User", "email", email, "password", PASSWORD));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode body = json(response);
        long id = body.at("/user/id").asLong();
        trackUser(id);
        return new TestUser(id, body.at("/user/email").asText(), body.get("accessToken").asText());
    }

    // For users created some other way (e.g. by concurrent requests), so they are still cleaned up
    protected static void trackUser(long id) {
        createdUserIds.add(id);
    }

    protected String login(String email, String password) {
        ResponseEntity<String> response = post("/api/auth/login", null, Map.of("email", email, "password", password));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return json(response).get("accessToken").asText();
    }

    protected String adminToken() {
        return login(FolioTrackDatabase.ADMIN_EMAIL, FolioTrackDatabase.ADMIN_PASSWORD);
    }

    protected ResponseEntity<String> get(String path, String token) {
        return exchange(HttpMethod.GET, path, token, null);
    }

    protected ResponseEntity<String> post(String path, String token, Object body) {
        return exchange(HttpMethod.POST, path, token, body);
    }

    // An order with a fresh Idempotency-Key (required on every order since V6)
    protected ResponseEntity<String> placeOrder(TestUser user, String symbol, String side, int quantity) {
        return placeOrder(user, UUID.randomUUID().toString(), symbol, side, quantity);
    }

    protected ResponseEntity<String> placeOrder(TestUser user, String idempotencyKey, String symbol, String side,
                                                int quantity) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Idempotency-Key", idempotencyKey);
        return exchange(HttpMethod.POST, "/api/me/orders", user.token(),
                Map.of("symbol", symbol, "side", side, "quantity", quantity), headers);
    }

    // The order must have executed (FILLED), not merely been stored
    protected JsonNode filled(ResponseEntity<String> order) {
        assertThat(order.getStatusCode()).as(order.getBody()).isEqualTo(HttpStatus.CREATED);
        JsonNode body = json(order);
        assertThat(body.get("status").asText()).as(order.getBody()).isEqualTo("FILLED");
        return body;
    }

    protected ResponseEntity<String> put(String path, String token, Object body) {
        return exchange(HttpMethod.PUT, path, token, body);
    }

    private ResponseEntity<String> exchange(HttpMethod method, String path, String token, Object body) {
        return exchange(method, path, token, body, new HttpHeaders());
    }

    private ResponseEntity<String> exchange(HttpMethod method, String path, String token, Object body,
                                            HttpHeaders headers) {
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return rest.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    protected JsonNode json(ResponseEntity<String> response) {
        try {
            return objectMapper.readTree(response.getBody());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // A fresh instrument only this test uses, so its price can be moved without affecting any other test.
    // Symbols are VARCHAR(10): "T" plus 9 random characters.
    protected static String createInstrument(String price) {
        String symbol = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 9).toUpperCase();
        superuser().update("INSERT INTO instruments (symbol, name, current_price) VALUES (?, 'IT instrument', ?)",
                symbol, new BigDecimal(price));
        return symbol;
    }

    protected ResponseEntity<String> setPrice(String adminToken, String symbol, String price) {
        return put("/api/instruments/" + symbol + "/price", adminToken, Map.of("price", new BigDecimal(price)));
    }

    protected JsonNode portfolio(TestUser user) {
        ResponseEntity<String> response = get("/api/me/portfolio", user.token());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return json(response);
    }

    // Every snapshot of the user, oldest first, straight from the table
    protected static List<Map<String, Object>> snapshotsOf(long userId) {
        return superuser().queryForList("SELECT cash, market_value, cost_basis, realized_pnl, total_value, taken_at "
                + "FROM portfolio_snapshots WHERE user_id = ? ORDER BY taken_at, id", userId);
    }

    // Every row the user owns (account, holdings, orders, transactions, snapshots) as one JSON text in a fixed order,
    // for before/after comparisons: one changed cent, an extra or a missing row, even a new timestamp, is a difference.
    // The password hash is left out (it is not the user's data in this sense, and never needs comparing).
    protected static String rowsOf(long userId) {
        return superuser().queryForObject("""
                SELECT jsonb_build_object(
                    'user', (SELECT to_jsonb(u) - 'password_hash' FROM users u WHERE u.id = ?),
                    'holdings', (SELECT jsonb_agg(to_jsonb(h) ORDER BY h.id) FROM holdings h WHERE h.user_id = ?),
                    'orders', (SELECT jsonb_agg(to_jsonb(o) ORDER BY o.id) FROM orders o WHERE o.user_id = ?),
                    'transactions', (SELECT jsonb_agg(to_jsonb(t) ORDER BY t.id) FROM transactions t WHERE t.user_id = ?),
                    'snapshots', (SELECT jsonb_agg(to_jsonb(s) ORDER BY s.id) FROM portfolio_snapshots s WHERE s.user_id = ?)
                )::text""", String.class, userId, userId, userId, userId, userId);
    }

    // Every task on its own thread, all released together by one latch, so they genuinely overlap (no sleeps).
    // Returns the results in task order.
    protected static <T> List<T> allAtOnce(List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(120, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    // The bootstrap superuser: for arranging state the API can't (role changes) and for checking the database
    protected static JdbcTemplate superuser() {
        return FolioTrackDatabase.superuser(POSTGRES);
    }
}
