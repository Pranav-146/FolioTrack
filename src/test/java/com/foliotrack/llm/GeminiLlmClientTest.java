package com.foliotrack.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foliotrack.exception.AskDeadlineExceededException;
import com.foliotrack.exception.LlmBadResponseException;
import com.foliotrack.exception.LlmUnavailableException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

// A real HTTP server on a loopback port stands in for Gemini, so the client's real HTTP stack runs: real
// timeouts, real connection failures, real (malformed) bodies. Nothing sleeps: a slow upstream is a handler
// blocked on a latch, and the retry back-off is replaced by a counter.
class GeminiLlmClientTest {

    private static final String KEY = "test-api-key-9f2c";
    private static final String SYSTEM_PROMPT = "SYSTEM-PROMPT-TEXT";
    private static final String QUESTION = "USER-QUESTION-TEXT";
    private static final String UPSTREAM_BODY_MARKER = "UPSTREAM-BODY-7d1e";

    private static final Duration READ_TIMEOUT = Duration.ofMillis(500);
    // Ample time for one ask: the per-attempt timeouts decide, unless a test says otherwise
    private static final Duration BUDGET = Duration.ofSeconds(30);

    private final ObjectMapper json = new ObjectMapper();
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger backoffs = new AtomicInteger();
    private final CountDownLatch releaseSlowReplies = new CountDownLatch(1);

    private HttpServer server;
    private ExecutorService handlers;

    private record Recorded(String method, String path, String query, String apiKey, String body) {
    }

    @FunctionalInterface
    private interface Reply {
        void send(HttpExchange exchange) throws IOException;
    }

    @BeforeEach
    void startFakeGemini() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.createContext("/", exchange -> {
            requests.add(new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getQuery(), exchange.getRequestHeaders().getFirst("x-goog-api-key"),
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Reply reply = replies.poll();
            if (reply == null) {
                respond(exchange, 500, "no reply queued");
            } else {
                reply.send(exchange);
            }
        });
        server.start();
    }

    @AfterEach
    void stopFakeGemini() {
        releaseSlowReplies.countDown();
        server.stop(0);
        handlers.shutdownNow();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1beta";
    }

    private GeminiLlmClient client(String baseUrl, String apiKey) {
        return new GeminiLlmClient(RestClient.builder(), baseUrl, apiKey, "test-model",
                Duration.ofSeconds(2), READ_TIMEOUT, backoffs::incrementAndGet);
    }

    private GeminiLlmClient client() {
        return client(baseUrl(), KEY);
    }

    private void queue(int status, String body) {
        replies.add(exchange -> respond(exchange, status, body));
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String answer(String text) {
        return """
                {"candidates": [{"content": {"role": "model", "parts": [{"text": "%s"}]}, "finishReason": "STOP"}]}
                """.formatted(text);
    }

    // ---------- Success ----------

    @Test
    void sendsPromptsWithTheKeyInAHeaderAndReturnsTheJoinedText() throws IOException {
        queue(200, """
                {"candidates": [{"content": {"role": "model",
                  "parts": [{"text": "SELECT * "}, {"text": "FROM v_my_holdings\\n"}]},
                  "finishReason": "STOP"}],
                 "usageMetadata": {"totalTokenCount": 42}}
                """);

        String reply = client().complete(SYSTEM_PROMPT, QUESTION, BUDGET);

        assertThat(reply).isEqualTo("SELECT * FROM v_my_holdings");
        assertThat(requests).hasSize(1);
        Recorded request = requests.getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/v1beta/models/test-model:generateContent");
        // in a header, never in the URL, where it would end up in access logs
        assertThat(request.apiKey()).isEqualTo(KEY);
        assertThat(request.query()).isNull();
        JsonNode body = json.readTree(request.body());
        assertThat(body.at("/systemInstruction/parts/0/text").asText()).isEqualTo(SYSTEM_PROMPT);
        assertThat(body.at("/systemInstruction/role").isMissingNode()).isTrue();
        assertThat(body.at("/contents/0/role").asText()).isEqualTo("user");
        assertThat(body.at("/contents/0/parts/0/text").asText()).isEqualTo(QUESTION);
        assertThat(backoffs).hasValue(0);
    }

    @Test
    void aMissingApiKeyFailsWithoutCallingGemini() {
        assertThatThrownBy(() -> client(baseUrl(), " ").complete(SYSTEM_PROMPT, QUESTION, BUDGET))
                .isInstanceOf(LlmUnavailableException.class)
                .hasMessageContaining("not configured");
        assertThat(requests).isEmpty();
    }

    // ---------- Upstream errors: 503, retried once only when transient ----------

    @ParameterizedTest
    @ValueSource(ints = {500, 502, 503, 504})
    void aTransientServerErrorIsRetriedOnceAndCanSucceed(int status) {
        queue(status, "{\"error\": \"" + UPSTREAM_BODY_MARKER + "\"}");
        queue(200, answer("ok"));

        assertThat(client().complete(SYSTEM_PROMPT, QUESTION, BUDGET)).isEqualTo("ok");
        assertThat(requests).hasSize(2);
        assertThat(backoffs).hasValue(1);
    }

    @Test
    void twoTransientErrorsInARowAreUnavailableAfterExactlyOneRetry() {
        queue(503, "{}");
        queue(500, "{}");

        assertUnavailable(() -> client().complete(SYSTEM_PROMPT, QUESTION, BUDGET));
        assertThat(requests).hasSize(2);
        assertThat(backoffs).hasValue(1);
    }

    // 429 is a quota problem: retrying immediately only burns more of it. Other 4xx are our own mistake (bad key,
    // bad request) and would fail the same way again.
    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 429})
    void clientErrorsAndRateLimitsAreUnavailableAndNotRetried(int status) {
        queue(status, "{\"error\": \"" + UPSTREAM_BODY_MARKER + "\"}");

        assertUnavailable(() -> client().complete(SYSTEM_PROMPT, QUESTION, BUDGET));
        assertThat(requests).hasSize(1);
        assertThat(backoffs).hasValue(0);
    }

    // The read timeout ends the wait. Not retried: the user has already waited the full timeout once.
    @Test
    void aSlowUpstreamTimesOutAndIsNotRetried() {
        replies.add(exchange -> {
            try {
                releaseSlowReplies.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, answer("too late"));
        });
        long start = System.nanoTime();

        assertUnavailable(() -> client().complete(SYSTEM_PROMPT, QUESTION, BUDGET));

        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(took).isGreaterThanOrEqualTo(READ_TIMEOUT).isLessThan(Duration.ofSeconds(5));
        assertThat(requests).hasSize(1);
        assertThat(backoffs).hasValue(0);
    }

    // The read timeout really comes from LlmTimeoutProperties (LLM_READ_TIMEOUT_SECONDS in production): the same
    // 1.2 s reply is a 503 under a 300 ms timeout and an answer under a 3 s one. Built through the public
    // constructor, the one Spring uses, with tiny timeouts so the test stays fast.
    private static final Duration REPLY_DELAY = Duration.ofMillis(1200);

    private GeminiLlmClient clientWithTimeouts(Duration readTimeout) {
        return new GeminiLlmClient(RestClient.builder(), baseUrl(), KEY, "test-model",
                new LlmTimeoutProperties(Duration.ofSeconds(2), readTimeout));
    }

    private void queueDelayedAnswer(String text) {
        replies.add(exchange -> {
            try {
                // Waits REPLY_DELAY, or less if the test ends first; never longer
                releaseSlowReplies.await(REPLY_DELAY.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, answer(text));
        });
    }

    @Test
    void aReplySlowerThanTheConfiguredReadTimeoutIsUnavailable() {
        queueDelayedAnswer("too late");
        long start = System.nanoTime();

        assertUnavailable(() -> clientWithTimeouts(Duration.ofMillis(300)).complete(SYSTEM_PROMPT, QUESTION, BUDGET));

        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(took).isGreaterThanOrEqualTo(Duration.ofMillis(300)).isLessThan(REPLY_DELAY);
        assertThat(requests).hasSize(1);
    }

    @Test
    void aReplyWithinTheConfiguredReadTimeoutIsUsed() {
        queueDelayedAnswer("on time");

        assertThat(clientWithTimeouts(Duration.ofSeconds(3)).complete(SYSTEM_PROMPT, QUESTION, BUDGET)).isEqualTo("on time");
        assertThat(requests).hasSize(1);
    }

    // Headers and the start of the body arrive, then the upstream stalls: the timeout must cover the body too, not
    // only the wait for the headers
    private void queueHeadersThenStall() {
        replies.add(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0); // chunked: the length is not announced
            OutputStream out = exchange.getResponseBody();
            out.write("{\"candidates\": [{\"content\": ".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                releaseSlowReplies.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            out.close();
        });
    }

    @Test
    void aBodyThatStallsAfterTheHeadersIsCutOffAtTheReadTimeout() {
        queueHeadersThenStall();
        long start = System.nanoTime();

        Throwable thrown = catchThrowable(() -> client().complete(SYSTEM_PROMPT, QUESTION, BUDGET));

        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(thrown).isInstanceOf(LlmUnavailableException.class);
        assertThat(took).isGreaterThanOrEqualTo(READ_TIMEOUT).isLessThan(Duration.ofSeconds(3));
    }

    // ---------- Phase U8: the ask's time budget bounds every attempt, body and retries included ----------

    private void queueStalledReply() {
        replies.add(exchange -> {
            try {
                releaseSlowReplies.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, answer("too late"));
        });
    }

    private static Duration timeOf(Runnable call) {
        long start = System.nanoTime();
        catchThrowable(call::run);
        return Duration.ofNanos(System.nanoTime() - start);
    }

    // The budget is shorter than the read timeout: the attempt ends with the budget, as the deadline error
    @Test
    void aStalledBodyIsCutOffWhenTheBudgetRunsOutEvenIfTheReadTimeoutIsLonger() {
        queueHeadersThenStall();
        GeminiLlmClient client = clientWithTimeouts(Duration.ofSeconds(5));
        Duration budget = Duration.ofMillis(1500);

        Throwable thrown = catchThrowable(() -> client.complete(SYSTEM_PROMPT, QUESTION, budget));

        assertThat(thrown).isInstanceOf(AskDeadlineExceededException.class);
        assertNothingLeaks(thrown);
        assertThat(requests).hasSize(1);
    }

    @Test
    void theWholeCallWithAStalledBodyTakesNoLongerThanTheBudget() {
        queueHeadersThenStall();
        GeminiLlmClient client = clientWithTimeouts(Duration.ofSeconds(5));

        Duration took = timeOf(() -> client.complete(SYSTEM_PROMPT, QUESTION, Duration.ofMillis(1500)));

        assertThat(took).isGreaterThanOrEqualTo(Duration.ofMillis(1500)).isLessThan(Duration.ofMillis(2500));
    }

    @Test
    void stalledHeadersAreCutOffWhenTheBudgetRunsOut() {
        queueStalledReply();
        GeminiLlmClient client = clientWithTimeouts(Duration.ofSeconds(5));

        Duration took = timeOf(() -> assertThat(catchThrowable(
                () -> client.complete(SYSTEM_PROMPT, QUESTION, Duration.ofMillis(1200))))
                .isInstanceOf(AskDeadlineExceededException.class));

        assertThat(took).isGreaterThanOrEqualTo(Duration.ofMillis(1200)).isLessThan(Duration.ofMillis(2200));
    }

    @Test
    void lessThanOneSecondOfBudgetFailsWithoutCallingGemini() {
        assertThatThrownBy(() -> client().complete(SYSTEM_PROMPT, QUESTION, Duration.ofMillis(999)))
                .isInstanceOf(AskDeadlineExceededException.class);
        assertThat(requests).isEmpty();
    }

    // A retry needs at least MIN_RETRY_BUDGET left; otherwise the first failure is the answer
    @Test
    void noRetryWhenTooLittleOfTheBudgetIsLeft() {
        queue(503, "{}");
        queue(200, answer("ok"));

        assertUnavailable(() -> client().complete(SYSTEM_PROMPT, QUESTION, Duration.ofSeconds(3)));
        assertThat(requests).hasSize(1);
        assertThat(backoffs).hasValue(0);
    }

    // The retry gets only what is left: a stalled retry ends with the budget, not a fresh read timeout later
    @Test
    void theRetryIsBoundedByWhatIsLeftOfTheBudget() {
        queue(503, "{}");
        queueStalledReply();
        GeminiLlmClient client = clientWithTimeouts(Duration.ofSeconds(30));

        Duration took = timeOf(() -> assertThat(catchThrowable(
                () -> client.complete(SYSTEM_PROMPT, QUESTION, Duration.ofMillis(6000))))
                .isInstanceOf(AskDeadlineExceededException.class));

        assertThat(requests).hasSize(2);
        assertThat(took).isGreaterThanOrEqualTo(Duration.ofMillis(6000)).isLessThan(Duration.ofMillis(7500));
    }

    // Nothing listening: the request never left this machine, so one retry is safe and cheap
    @Test
    void aRefusedConnectionIsRetriedOnceThenUnavailable() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }

        assertUnavailable(() -> client("http://127.0.0.1:" + closedPort + "/v1beta", KEY)
                .complete(SYSTEM_PROMPT, QUESTION, BUDGET));
        assertThat(backoffs).hasValue(1);
    }

    // ---------- Unusable answers: 502 ----------

    @ParameterizedTest
    @ValueSource(strings = {
            "this is not json " + UPSTREAM_BODY_MARKER,
            "{\"candidates\": \"" + UPSTREAM_BODY_MARKER + "\"}",
            "{\"candidates\": []}",
            "{}",
            "{\"candidates\": [{\"content\": {\"parts\": []}, \"finishReason\": \"STOP\"}]}",
            "{\"candidates\": [{\"content\": {\"parts\": [{\"text\": \"   \"}]}, \"finishReason\": \"STOP\"}]}",
            // The prompt itself was blocked: no candidates, a block reason instead
            "{\"promptFeedback\": {\"blockReason\": \"SAFETY\"}}",
            // The reply was blocked part-way, or never produced
            "{\"candidates\": [{\"finishReason\": \"SAFETY\"}]}",
            "{\"candidates\": [{\"content\": {\"parts\": [{\"text\": \"partial\"}]}, \"finishReason\": \"SAFETY\"}]}",
            "{\"candidates\": [{\"content\": {\"parts\": [{\"text\": \"x\"}]}, \"finishReason\": \"RECITATION\"}]}",
    })
    void anUnusableAnswerIsABadResponseAndNotRetried(String body) {
        queue(200, body);

        Throwable thrown = catchThrowable(() -> client().complete(SYSTEM_PROMPT, QUESTION, BUDGET));

        assertThat(thrown).isInstanceOf(LlmBadResponseException.class)
                .hasMessage("The AI assistant returned an unusable answer; please try again");
        assertNothingLeaks(thrown);
        assertThat(requests).hasSize(1);
        assertThat(backoffs).hasValue(0);
    }

    // A reply cut off at the token limit is still text we can use (and the validator checks any SQL anyway)
    @Test
    void aReplyCutOffAtTheTokenLimitIsStillUsed() {
        queue(200, "{\"candidates\": [{\"content\": {\"parts\": [{\"text\": \"SELECT 1\"}]}, "
                + "\"finishReason\": \"MAX_TOKENS\"}]}");

        assertThat(client().complete(SYSTEM_PROMPT, QUESTION, BUDGET)).isEqualTo("SELECT 1");
    }

    // ---------- helpers ----------

    private void assertUnavailable(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        assertThat(thrown).isInstanceOf(LlmUnavailableException.class)
                .hasMessage("The AI assistant is unavailable right now; please try again later");
        assertNothingLeaks(thrown);
    }

    // Neither the exception nor anything chained to it carries the upstream body, the key or the prompts. (Spring's
    // HTTP exceptions put the response body in their message, which is why they are never chained as the cause.)
    private static void assertNothingLeaks(Throwable thrown) {
        List<String> texts = new ArrayList<>();
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            texts.add(String.valueOf(t.getMessage()));
            for (Throwable suppressed : t.getSuppressed()) {
                texts.add(String.valueOf(suppressed.getMessage()));
            }
        }
        assertThat(thrown.getCause()).isNull();
        assertThat(texts).allSatisfy(text -> assertThat(text)
                .doesNotContain(UPSTREAM_BODY_MARKER, KEY, SYSTEM_PROMPT, QUESTION));
    }
}
