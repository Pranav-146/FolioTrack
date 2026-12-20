package com.foliotrack.integration;

import com.foliotrack.security.AdminBootstrap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The authentication work end to end on real PostgreSQL: the schema constraints (V4, V5), the token_version
// revocation and the database-checked roles, through the real HTTP stack.
class AuthFlowIT extends AbstractPostgresIT {

    private static final String PRICE_URL = "/api/instruments/KO/price";

    @Autowired
    private AdminBootstrap adminBootstrap;

    @Test
    void registerThenLoginThenUseTheToken() {
        TestUser dana = registerUser();

        String token = login(dana.email(), PASSWORD);
        ResponseEntity<String> portfolio = get("/api/me/portfolio", token);

        assertThat(portfolio.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(portfolio).get("userId").asLong()).isEqualTo(dana.id());
        assertThat(new BigDecimal(json(portfolio).get("cashBalance").asText())).isEqualByComparingTo("100000.00");
        // Stored as a BCrypt hash, never the password
        assertThat(superuser().queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, dana.id()))
                .startsWith("$2").isNotEqualTo(PASSWORD);
    }

    // The service normalizes; the database keeps exactly one row whatever the case and spacing
    @Test
    void emailThatDiffersOnlyInCaseAndSpacesIsTheSameAccount() {
        String email = uniqueEmail("Case");
        TestUser first = registerUser(email);

        ResponseEntity<String> second = post("/api/auth/register", null,
                Map.of("name", "Twin", "email", "  " + email.toUpperCase() + " ", "password", PASSWORD));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(first.email()).isEqualTo(email.toLowerCase());
        assertThat(superuser().queryForObject("SELECT count(*) FROM users WHERE lower(email) = ?", Integer.class,
                email.toLowerCase())).isEqualTo(1);
    }

    // V5's CHECK holds even for writes that bypass the service, and even for the superuser
    @Test
    void databaseRejectsAnEmailThatIsNotTrimmedAndLowerCased() {
        for (String email : List.of(" spaced@example.com", "Mixed@Example.com")) {
            assertThatThrownBy(() -> superuser().update(
                    "INSERT INTO users (name, email, cash_balance) VALUES ('X', ?, 0)", email))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("users_email_normalized_check");
        }
    }

    // V4's unique index on lower(email). With the V5 CHECK every stored email is already lower-case, so a
    // duplicate is caught by this index and V1's UNIQUE(email) alike; the test proves the index exists and is unique.
    @Test
    void lowerEmailIndexIsUniqueAndRejectsADuplicate() {
        TestUser dana = registerUser();

        assertThat(superuser().queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'ux_users_email_lower'", String.class))
                .contains("UNIQUE").contains("lower((email)::text)");
        assertThatThrownBy(() -> superuser().update(
                "INSERT INTO users (name, email, cash_balance) VALUES ('Dup', ?, 0)", dana.email()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // Eight simultaneous registrations for one email. Some get past the existence check together; the unique
    // index stops all but one insert, and the losers get a 409 rather than a 500.
    @Test
    void concurrentDuplicateRegistrationHasExactlyOneWinner() throws Exception {
        String email = uniqueEmail("race");
        int attempts = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpStatusCode>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(attempts)) {
            for (int i = 0; i < attempts; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return post("/api/auth/register", null,
                            Map.of("name", "Racer", "email", email, "password", PASSWORD)).getStatusCode();
                }));
            }
            start.countDown();
            List<HttpStatusCode> statuses = new ArrayList<>();
            for (Future<HttpStatusCode> result : results) {
                statuses.add(result.get());
            }

            assertThat(statuses).filteredOn(HttpStatus.CREATED::equals).hasSize(1);
            assertThat(statuses).filteredOn(HttpStatus.CONFLICT::equals).hasSize(attempts - 1);
        }
        List<Long> ids = superuser().queryForList("SELECT id FROM users WHERE email = ?", Long.class, email);
        assertThat(ids).hasSize(1);
        trackUser(ids.getFirst());
    }

    @Test
    void logoutRevokesEveryTokenOfThatUser() {
        TestUser dana = registerUser();
        String secondDevice = login(dana.email(), PASSWORD);
        assertThat(get("/api/me/portfolio", dana.token()).getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(post("/api/auth/logout", dana.token(), null).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        assertThat(get("/api/me/portfolio", dana.token()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(get("/api/me/portfolio", secondDevice).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(superuser().queryForObject("SELECT token_version FROM users WHERE id = ?", Integer.class, dana.id()))
                .isEqualTo(1);
        // A fresh login works again
        assertThat(get("/api/me/portfolio", login(dana.email(), PASSWORD)).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // A role changed in the database applies on the very next request, not when the token expires
    @Test
    void roleChangeInTheDatabaseTakesEffectOnTheNextRequest() {
        TestUser dana = registerUser();
        assertThat(put(PRICE_URL, dana.token(), Map.of("price", 70.00)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        superuser().update("UPDATE users SET role = 'ADMIN' WHERE id = ?", dana.id());
        // The USER token no longer matches the account's role
        assertThat(get("/api/me/portfolio", dana.token()).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String adminToken = login(dana.email(), PASSWORD);
        BigDecimal original = currentPrice("KO");
        try {
            assertThat(put(PRICE_URL, adminToken, Map.of("price", 70.00)).getStatusCode()).isEqualTo(HttpStatus.OK);
        } finally {
            restorePrice("KO", original);
        }

        superuser().update("UPDATE users SET role = 'USER' WHERE id = ?", dana.id());
        assertThat(put(PRICE_URL, adminToken, Map.of("price", 71.00)).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(currentPrice("KO")).isEqualByComparingTo(original);
    }

    @Test
    void onlyAnAdminCanUpdateAPrice() {
        TestUser dana = registerUser();
        BigDecimal original = currentPrice("KO");

        ResponseEntity<String> asUser = put(PRICE_URL, dana.token(), Map.of("price", 70.00));
        assertThat(asUser.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(asUser).get("message").asText()).isEqualTo("You do not have permission to perform this action");

        try {
            ResponseEntity<String> asAdmin = put(PRICE_URL, adminToken(), Map.of("price", 70.00));
            assertThat(asAdmin.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(currentPrice("KO")).isEqualByComparingTo("70.00");
        } finally {
            restorePrice("KO", original);
        }
    }

    // Startup already ran it once; running it again (as every restart does) changes nothing
    @Test
    void adminBootstrapIsIdempotent() throws Exception {
        Map<String, Object> before = superuser().queryForMap(
                "SELECT id, password_hash, role, token_version FROM users WHERE email = ?", FolioTrackDatabase.ADMIN_EMAIL);

        adminBootstrap.run(null);
        adminBootstrap.run(null);

        assertThat(superuser().queryForList("SELECT id, password_hash, role, token_version FROM users WHERE email = ?",
                FolioTrackDatabase.ADMIN_EMAIL)).containsExactly(before);
        assertThat(before.get("role")).isEqualTo("ADMIN");
        assertThat(superuser().queryForObject("SELECT count(*) FROM users WHERE role = 'ADMIN'", Integer.class))
                .isEqualTo(1);
    }

    private static BigDecimal currentPrice(String symbol) {
        return superuser().queryForObject("SELECT current_price FROM instruments WHERE symbol = ?", BigDecimal.class,
                symbol);
    }

    private static void restorePrice(String symbol, BigDecimal price) {
        superuser().update("UPDATE instruments SET current_price = ? WHERE symbol = ?", price, symbol);
    }
}
