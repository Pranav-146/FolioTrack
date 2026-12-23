package com.foliotrack.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foliotrack.exception.LlmBadResponseException;
import com.foliotrack.exception.LlmUnavailableException;
import com.foliotrack.exception.QueryRejectedException;
import com.foliotrack.llm.GeminiLlmClient;
import com.foliotrack.llm.LlmClient;
import com.foliotrack.llm.LlmTimeoutProperties;
import com.foliotrack.repository.ReadOnlyQueryExecutor;
import com.foliotrack.repository.UserRepository;
import com.foliotrack.security.AskRateLimiter;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

// What the ask feature writes to the logs, on every path: it may log the user id, a hash and length of the SQL,
// the outcome, and durations. It must never log the API key, the prompts, the question, the generated SQL, result
// rows, database error text, or the LLM provider's response body. Every log event (message, arguments, and the
// messages of any attached exception and its causes) is captured with a Logback ListAppender and searched for
// distinctive markers planted in each of those.
//
// Levels are set to INFO, as in production. (Spring's HTTP client logs request details at DEBUG; DEBUG must not be
// enabled for org.springframework.web in production.)
@ExtendWith(MockitoExtension.class)
class AskLoggingTest {

    private static final long USER_ID = 42L;
    private static final String API_KEY = "KEY-MARKER-5f0a7c1e";
    private static final String QUESTION = "QUESTION-MARKER: what is my biggest holding?";
    private static final String SQL = "SELECT symbol AS sql_marker_alias FROM v_my_holdings";
    private static final String ROW_VALUE = "ROW-VALUE-MARKER";
    private static final String DB_ERROR = "DB-ERROR-MARKER: relation users_secret does not exist";
    private static final String UPSTREAM_BODY = "UPSTREAM-BODY-MARKER";
    private static final String ANSWER = "ANSWER-MARKER: your biggest holding is AAPL";

    @Mock
    private LlmClient llmClient;
    @Mock
    private ReadOnlyQueryExecutor queryExecutor;
    @Mock
    private UserRepository userRepository;
    @Mock
    private AskRateLimiter rateLimiter;

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private Level originalLevel;
    private HttpServer fakeGemini;
    private final Queue<int[]> statuses = new ConcurrentLinkedQueue<>();
    private final Queue<String> bodies = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void captureLogs() {
        originalLevel = root.getLevel();
        root.setLevel(Level.INFO);
        appender.start();
        root.addAppender(appender);
        lenient().when(userRepository.existsById(USER_ID)).thenReturn(true);
    }

    @AfterEach
    void stopCapturing() {
        root.detachAppender(appender);
        root.setLevel(originalLevel);
        if (fakeGemini != null) {
            fakeGemini.stop(0);
        }
    }

    private AskService service(LlmClient llm) {
        return new AskService(llm, new SqlValidator(), queryExecutor, userRepository, new ObjectMapper(),
                rateLimiter, AskTestLimits.capacity(), AskTestLimits.LIMITS, java.time.Clock.systemUTC(), 32_768,
                new ClassPathResource("prompts/ask-sql-v3.txt"), new ClassPathResource("prompts/ask-answer-v2.txt"));
    }

    @Test
    void aSuccessfulAskLogsOnlyTheOutcomeHashAndTimings() {
        when(llmClient.complete(anyString(), anyString(), any())).thenReturn(SQL).thenReturn(ANSWER);
        when(queryExecutor.run(anyLong(), anyString(), any())).thenReturn(List.of(Map.of("sql_marker_alias", ROW_VALUE)));

        service(llmClient).ask(USER_ID, QUESTION);

        assertThat(logLines()).anySatisfy(line -> assertThat(line)
                .contains("user=42", "outcome=ANSWERED", "sql_sha256=", "sql_len=" + SQL.length(), "rows=1",
                        "truncated=false", "llm_ms=", "db_ms=", "total_ms="));
        assertNothingSensitiveLogged();
    }

    @Test
    void aValidatorRejectionLogsTheRuleButNotTheSql() {
        when(llmClient.complete(anyString(), anyString(), any())).thenReturn("SELECT sql_marker_col FROM users_secret");

        Throwable thrown = catchThrowable(() -> service(llmClient).ask(USER_ID, QUESTION));

        assertThat(thrown).isInstanceOf(QueryRejectedException.class)
                .hasMessage("The generated query was not safe to run; try rephrasing the question");
        assertThat(logLines()).anySatisfy(line -> assertThat(line)
                .contains("user=42", "outcome=REJECTED:DISALLOWED_SOURCE", "sql_sha256="));
        assertNothingSensitiveLogged();
    }

    // PostgreSQL error messages can quote values and names; only the SQLSTATE code is logged
    @Test
    void aDatabaseErrorLogsTheSqlStateOnly() {
        when(llmClient.complete(anyString(), anyString(), any())).thenReturn(SQL);
        when(queryExecutor.run(anyLong(), anyString(), any())).thenThrow(new BadSqlGrammarException("ask", SQL,
                new SQLException(DB_ERROR, "42P01")));

        Throwable thrown = catchThrowable(() -> service(llmClient).ask(USER_ID, QUESTION));

        assertThat(thrown).isInstanceOf(QueryRejectedException.class)
                .hasMessage("The generated query could not be run; try rephrasing the question");
        assertThat(logLines()).anySatisfy(line -> assertThat(line)
                .contains("user=42", "outcome=REJECTED:DATABASE_ERROR", "sqlstate=42P01"));
        assertNothingSensitiveLogged();
    }

    // With the real Gemini client against a local fake: an error status (retried once), then a non-JSON 200. The
    // fake's bodies, the key and the prompt must not appear in any log line or exception.
    @Test
    void geminiFailuresLogStatusAndTimingButNoBodyKeyOrPrompt() throws IOException {
        startFakeGemini();
        LlmClient gemini = new GeminiLlmClient(RestClient.builder(), fakeGeminiUrl(), API_KEY, "test-model",
                new LlmTimeoutProperties(Duration.ofSeconds(2), Duration.ofSeconds(2)));
        AskService service = service(gemini);

        queue(503, "{\"error\": {\"message\": \"" + UPSTREAM_BODY + " key=" + API_KEY + "\"}}");
        queue(500, "{\"error\": {\"message\": \"" + UPSTREAM_BODY + "\"}}");
        Throwable unavailable = catchThrowable(() -> service.ask(USER_ID, QUESTION));

        queue(200, "not json at all " + UPSTREAM_BODY);
        Throwable unusable = catchThrowable(() -> service.ask(USER_ID, QUESTION));

        assertThat(unavailable).isInstanceOf(LlmUnavailableException.class)
                .hasMessage("The AI assistant is unavailable right now; please try again later");
        assertThat(unusable).isInstanceOf(LlmBadResponseException.class)
                .hasMessage("The AI assistant returned an unusable answer; please try again");
        assertThat(logLines()).anySatisfy(line -> assertThat(line).contains("http_status=503", "retry=true"));
        assertThat(logLines()).anySatisfy(line -> assertThat(line)
                .contains("user=42", "outcome=LLM_ERROR:LlmUnavailableException"));
        assertThat(logLines()).anySatisfy(line -> assertThat(line)
                .contains("user=42", "outcome=LLM_ERROR:LlmBadResponseException"));
        assertNothingSensitiveLogged();
        assertThat(messagesOf(unavailable) + messagesOf(unusable))
                .doesNotContain(UPSTREAM_BODY, API_KEY, QUESTION, "You translate a user's question");
    }

    // ---------- helpers ----------

    private void assertNothingSensitiveLogged() {
        List<String> lines = logLines();
        assertThat(lines).as("something was logged").isNotEmpty();
        assertThat(lines).allSatisfy(line -> assertThat(line)
                .doesNotContain(API_KEY)
                .doesNotContain(QUESTION)
                .doesNotContain("QUESTION-MARKER")
                .doesNotContain("sql_marker")
                .doesNotContain("users_secret")
                .doesNotContain(ROW_VALUE)
                .doesNotContain("DB-ERROR-MARKER")
                .doesNotContain(UPSTREAM_BODY)
                .doesNotContain(ANSWER)
                // a distinctive line from each prompt
                .doesNotContain("You translate a user's question")
                .doesNotContain("You are a brokerage assistant"));
    }

    // Each event's formatted message, plus the class and message of any attached exception and all its causes
    private List<String> logLines() {
        List<String> lines = new ArrayList<>();
        for (ILoggingEvent event : appender.list) {
            StringBuilder line = new StringBuilder(event.getFormattedMessage());
            for (IThrowableProxy t = event.getThrowableProxy(); t != null; t = t.getCause()) {
                line.append(" | ").append(t.getClassName()).append(": ").append(t.getMessage());
            }
            lines.add(line.toString());
        }
        return lines;
    }

    private static String messagesOf(Throwable thrown) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            all.append(t.getMessage()).append('\n');
        }
        return all.toString();
    }

    private void startFakeGemini() throws IOException {
        fakeGemini = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fakeGemini.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int[] status = statuses.poll();
            byte[] body = String.valueOf(bodies.poll()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status == null ? 500 : status[0], body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        fakeGemini.start();
    }

    private String fakeGeminiUrl() {
        return "http://127.0.0.1:" + fakeGemini.getAddress().getPort() + "/v1beta";
    }

    private void queue(int status, String body) {
        statuses.add(new int[]{status});
        bodies.add(body);
    }
}
