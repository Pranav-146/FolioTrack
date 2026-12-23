package com.foliotrack.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.foliotrack.config.ReadOnlyDataSourceConfig;
import com.foliotrack.repository.ReadOnlyQueryExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

// The ask feature's per-user scoping on POOLED connections. The views filter on the session setting app.user_id, and a
// pooled connection serves one user after another, so the setting must never outlive the request that set it. The
// executor sets it with SET LOCAL inside a transaction it always ends; this proves that holds on the real pool:
// shrunk to ONE connection here, so every request is guaranteed to reuse the same PostgreSQL session (checked by its
// backend pid), including right after a request that failed or was cancelled by the statement timeout.
// (A separate Spring context, because the pool size differs from the other ITs. It also lifts the per-user ask
// rate limit, which would otherwise stop the 25-ask loop below at 10: this class tests session isolation, and
// AskEndToEndIT tests the limit.)
@TestPropertySource(properties = {"foliotrack.readonly-datasource.maximum-pool-size=1",
        "foliotrack.ask-rate-limit.per-minute=1000"})
class AskSessionIsolationIT extends AbstractPostgresIT {

    private static final String HOLDINGS = "SELECT pg_backend_pid() AS pid, symbol FROM v_my_holdings";

    @Autowired
    private ReadOnlyQueryExecutor executor;

    @Autowired
    @Qualifier(ReadOnlyDataSourceConfig.READ_ONLY)
    private DataSource readOnlyPool;

    private TestUser alice;
    private TestUser bob;
    private String aliceSymbol;
    private String bobSymbol;

    @BeforeEach
    void twoUsersEachHoldingTheirOwnInstrument() {
        alice = registerUser();
        bob = registerUser();
        aliceSymbol = createInstrument("10.00");
        bobSymbol = createInstrument("20.00");
        filled(placeOrder(alice, aliceSymbol, "BUY", 1));
        filled(placeOrder(bob, bobSymbol, "BUY", 2));
    }

    @Test
    void oneSessionServesBothUsersInTurnAndEachSeesOnlyTheirOwnRows() {
        Set<Object> pids = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            pids.addAll(assertOnlyOwnRows(alice.id(), aliceSymbol));
            pids.addAll(assertOnlyOwnRows(bob.id(), bobSymbol));
        }
        assertThat(pids).as("every query ran on the same pooled session").hasSize(1);
    }

    @Test
    void aFailedOrTimedOutQueryLeavesNothingForTheNextUser() throws SQLException {
        Object pid = assertOnlyOwnRows(alice.id(), aliceSymbol).getFirst();

        // A runtime error inside the scoped transaction
        assertThatThrownBy(() -> executor.run(alice.id(), "SELECT 1 / 0 FROM v_my_holdings"))
                .isInstanceOf(DataAccessException.class);
        assertThat(assertOnlyOwnRows(bob.id(), bobSymbol)).containsOnly(pid);
        assertSessionIsUnscoped(pid);

        // Cancelled by the executor's 5 s statement timeout
        assertThatThrownBy(() -> executor.run(alice.id(), "SELECT pg_sleep(6) FROM v_my_account"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("statement timeout");
        assertThat(assertOnlyOwnRows(bob.id(), bobSymbol)).containsOnly(pid);
        assertSessionIsUnscoped(pid);
    }

    // The same connection, borrowed straight from the pool after a scoped query: no user is set, and the views
    // return nothing at all (an unset user matches no row, rather than every row)
    @Test
    void theSessionHasNoUserBetweenRequests() throws SQLException {
        Object pid = assertOnlyOwnRows(alice.id(), aliceSymbol).getFirst();
        assertSessionIsUnscoped(pid);
    }

    // Through the HTTP endpoint, concurrently: Alice and Bob each ask 25 times, interleaved on the one connection.
    // The mocked LLM returns the query, then echoes the rows it was given as the "answer", so each response carries
    // exactly the rows that ran for that request.
    @Test
    void interleavedAskRequestsNeverSeeTheOtherUsersRows() throws Exception {
        when(llmClient.complete(anyString(), anyString(), any())).thenAnswer(call -> {
            String message = call.getArgument(1);
            return message.contains("Result rows (JSON)") ? message : "SELECT symbol FROM v_my_holdings";
        });
        List<Callable<List<String>>> askers = new ArrayList<>();
        for (TestUser user : List.of(alice, bob)) {
            askers.add(() -> {
                List<String> answers = new ArrayList<>();
                for (int i = 0; i < 25; i++) {
                    ResponseEntity<String> response = post("/api/me/ask", user.token(),
                            Map.of("question", "What do I hold?"));
                    assertThat(response.getStatusCode()).as(response.getBody()).isEqualTo(HttpStatus.OK);
                    JsonNode body = json(response);
                    assertThat(body.get("rowCount").asInt()).isEqualTo(1);
                    answers.add(body.get("answer").asText());
                }
                return answers;
            });
        }

        List<List<String>> results = allAtOnce(askers);

        assertThat(results.get(0)).hasSize(25)
                .allSatisfy(answer -> assertThat(answer).contains(aliceSymbol).doesNotContain(bobSymbol));
        assertThat(results.get(1)).hasSize(25)
                .allSatisfy(answer -> assertThat(answer).contains(bobSymbol).doesNotContain(aliceSymbol));
    }

    // Runs the holdings query scoped to the user; returns the backend pids it ran on
    private List<Object> assertOnlyOwnRows(long userId, String symbol) {
        List<Map<String, Object>> rows = executor.run(userId, HOLDINGS);
        assertThat(rows).extracting(row -> row.get("symbol")).as("rows for user %d", userId).containsExactly(symbol);
        return rows.stream().map(row -> row.get("pid")).toList();
    }

    // Borrows the pool's only connection directly, without the executor: it must be the same session as before,
    // with app.user_id unset (NULL, or '' once a SET LOCAL has ended in it), so every view is empty
    private void assertSessionIsUnscoped(Object expectedPid) throws SQLException {
        try (Connection c = readOnlyPool.getConnection(); Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT pg_backend_pid(), current_setting('app.user_id', true)")) {
                rs.next();
                assertThat(rs.getObject(1)).as("the same pooled session").isEqualTo(expectedPid);
                assertThat(rs.getString(2)).as("app.user_id between requests").isNullOrEmpty();
            }
            for (String view : List.of("v_my_account", "v_my_holdings", "v_my_orders", "v_my_transactions")) {
                try (ResultSet rs = s.executeQuery("SELECT count(*) FROM " + view)) {
                    rs.next();
                    assertThat(rs.getInt(1)).as("rows visible in %s with no user set", view).isZero();
                }
            }
        }
    }
}
