package com.foliotrack.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.foliotrack.exception.AskDeadlineExceededException;
import com.foliotrack.exception.LlmBadResponseException;
import com.foliotrack.exception.LlmUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

// Google Gemini via its REST generateContent endpoint: plain HTTP + JSON, so no vendor SDK is needed.
// Active when foliotrack.llm.provider=gemini (the default); another provider would be another LlmClient bean.
//
// Failure handling, in one place:
//  - explicit connect and read timeouts on this client's own HTTP connection (not the app-wide defaults), each cut
//    down to what is left of the ask's time budget, plus a hard bound per attempt (see attempt()). When the budget
//    is what ended an attempt, or less than a second of it is left, the error is AskDeadlineExceededException;
//  - a read timeout while the BODY arrives is a timeout (503), not an unusable answer (502);
//  - can't reach it, it timed out, or it refused (429 quota, other 4xx = our misconfiguration, 5xx) ->
//    LlmUnavailableException -> 503;
//  - it answered with nothing usable (not the expected JSON, no candidates, empty text, blocked by its safety
//    filters) -> LlmBadResponseException -> 502;
//  - at most ONE retry, after a short random pause, and only when a second attempt can help and costs nothing
//    extra: 500/502/503/504 (Gemini's "overloaded" errors are usually momentary) and a refused connection (the
//    request never left this machine), and only with at least MIN_RETRY_BUDGET of the budget left.
//    generateContent has no side effects, so repeating it is safe. Never retried:
//    a read timeout (the user has already waited the full timeout), 429 (retrying burns more of the quota), other
//    4xx (would fail the same way again), and unusable answers.
//  - nothing from Gemini's response body is logged or passed on: Spring's HTTP exceptions include the body in
//    their message, so they are never logged or chained. Logs get the status code or exception type and the time
//    taken. The API key travels only in a request header.
@Component
// The timeouts are this client's own settings, so they are registered (and checked at startup) with it
@EnableConfigurationProperties(LlmTimeoutProperties.class)
@ConditionalOnProperty(name = "foliotrack.llm.provider", havingValue = "gemini", matchIfMissing = true)
public class GeminiLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiLlmClient.class);

    private static final String UNAVAILABLE = "The AI assistant is unavailable right now; please try again later";
    private static final String UNUSABLE = "The AI assistant returned an unusable answer; please try again";

    private static final Set<Integer> TRANSIENT_STATUSES = Set.of(500, 502, 503, 504);
    // A reply that ends normally, or at the token limit (still usable text). Anything else (SAFETY, RECITATION,
    // BLOCKLIST, PROHIBITED_CONTENT, ...) means the text was blocked or is not to be used.
    private static final Set<String> USABLE_FINISH_REASONS = Set.of("STOP", "MAX_TOKENS");
    // Only enum-like values from the response are ever logged (block and finish reasons), nothing free-form
    private static final Pattern ENUM_VALUE = Pattern.compile("[A-Z_]{1,40}");

    // Pause before the one retry. An interface so tests can count pauses instead of sleeping.
    @FunctionalInterface
    interface Backoff {
        void pause();
    }

    // Below this, an attempt has no real chance (and a sub-second timeout risks a 0, which means "none")
    static final Duration MIN_ATTEMPT = Duration.ofSeconds(1);
    // A retry is only started with at least this much of the budget left
    static final Duration MIN_RETRY_BUDGET = Duration.ofSeconds(5);

    private final RestClient restClient;
    private final String apiKey;
    private final String model;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final Backoff backoff;
    // Runs each attempt so it can be abandoned at its deadline. Virtual threads: nothing idles between asks, so it
    // needs no size and no shutdown.
    private final ExecutorService attempts = Executors.newVirtualThreadPerTaskExecutor();

    @Autowired
    public GeminiLlmClient(RestClient.Builder restClientBuilder,
                           @Value("${foliotrack.llm.base-url}") String baseUrl,
                           @Value("${foliotrack.llm.api-key}") String apiKey,
                           @Value("${foliotrack.llm.model}") String model,
                           LlmTimeoutProperties timeouts) {
        this(restClientBuilder, baseUrl, apiKey, model, timeouts.connectTimeout(), timeouts.readTimeout(),
                GeminiLlmClient::jitteredPause);
    }

    GeminiLlmClient(RestClient.Builder restClientBuilder, String baseUrl, String apiKey, String model,
                    Duration connectTimeout, Duration readTimeout, Backoff backoff) {
        // The JDK's own HTTP client, with this client's timeouts, built per attempt (see attempt()). Read timeout = the
        // longest wait for a whole response, body included; both shrink to what is left of the ask's deadline.
        this.restClient = restClientBuilder.baseUrl(baseUrl).build();
        this.apiKey = apiKey;
        this.model = model;
        this.connectTimeout = connectTimeout;
        this.readTimeout = readTimeout;
        this.backoff = backoff;
    }

    @Override
    public String complete(String systemPrompt, String userMessage, Duration timeBudget) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new LlmUnavailableException("The AI assistant is not configured (LLM_API_KEY is not set)");
        }
        long deadline = System.nanoTime() + Math.max(0, timeBudget.toNanos());
        GenerateContentRequest request = new GenerateContentRequest(
                new Content(null, List.of(new Part(systemPrompt))),
                List.of(new Content("user", List.of(new Part(userMessage)))));
        return extractText(send(request, deadline, true));
    }

    // One attempt, bounded by the smaller of the configured timeouts and what is left of the budget
    private GenerateContentResponse send(GenerateContentRequest request, long deadline, boolean mayRetry) {
        Duration left = remaining(deadline);
        if (left.compareTo(MIN_ATTEMPT) < 0) {
            log.warn("llm call skipped: deadline ms_left={}", left.toMillis());
            throw new AskDeadlineExceededException();
        }
        Duration attemptTimeout = min(readTimeout, left);
        // The attempt was cut short by the deadline, not by the read timeout: a timeout is then the deadline error
        boolean boundByDeadline = attemptTimeout.equals(left);
        long start = System.nanoTime();
        try {
            return attempt(request, min(connectTimeout, left), attemptTimeout);
        } catch (AttemptTimedOut e) {
            log.warn("llm call failed: timeout={} retry=false ms={}", boundByDeadline ? "deadline" : "read",
                    millisSince(start));
            throw timedOut(boundByDeadline);
        } catch (HttpStatusCodeException e) {
            int status = e.getStatusCode().value();
            boolean retry = mayRetry && TRANSIENT_STATUSES.contains(status) && canRetry(deadline);
            log.warn("llm call failed: http_status={} retry={} ms={}", status, retry, millisSince(start));
            return retryOrFail(request, deadline, retry);
        } catch (ResourceAccessException e) {
            // I/O: refused connection, connect timeout, read timeout, connection reset. A failed connect (refused or
            // timed out) never reached Gemini, so it may be retried; any other timeout may not.
            if (!isConnectFailure(e) && isTimeout(e)) {
                log.warn("llm call failed: timeout={} retry=false ms={}", boundByDeadline ? "deadline" : "read",
                        millisSince(start));
                throw timedOut(boundByDeadline);
            }
            boolean retry = mayRetry && isConnectFailure(e) && canRetry(deadline);
            log.warn("llm call failed: io_error={} retry={} ms={}", rootCause(e).getClass().getSimpleName(), retry,
                    millisSince(start));
            return retryOrFail(request, deadline, retry);
        } catch (RestClientException e) {
            // Reading the body failed. MEASURED (U8): with this HTTP stack a read timeout DURING the body surfaces
            // here, not as a ResourceAccessException; that is a timeout (503), not an unusable answer (502).
            if (isTimeout(e)) {
                log.warn("llm call failed: timeout={} while=body retry=false ms={}",
                        boundByDeadline ? "deadline" : "read", millisSince(start));
                throw timedOut(boundByDeadline);
            }
            if (isIoFailure(e)) {
                log.warn("llm call failed: io_error={} while=body retry=false ms={}",
                        rootCause(e).getClass().getSimpleName(), millisSince(start));
                throw new LlmUnavailableException(UNAVAILABLE);
            }
            // A 2xx whose body isn't the JSON we expect
            log.warn("llm response unreadable: error={} ms={}", e.getClass().getSimpleName(), millisSince(start));
            throw new LlmBadResponseException(UNUSABLE);
        }
    }

    // A fresh JDK HttpClient per attempt, because its connect timeout is fixed when it is built and must shrink with
    // the deadline. Asks are rare (rate limited, a few at once), so the cost does not matter. Two bounds:
    //  - the HTTP stack's own: connect timeout, and a read timeout that (measured) covers the body too;
    //  - a hard one: the call runs on a virtual thread and is abandoned when attemptTimeout passes, whatever the
    //    HTTP stack does; shutdownNow() then aborts the exchange and closes its connection.
    private GenerateContentResponse attempt(GenerateContentRequest request, Duration connect, Duration attemptTimeout) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(connect).build();
        try {
            JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(http);
            requestFactory.setReadTimeout(attemptTimeout);
            RestClient client = restClient.mutate().requestFactory(requestFactory).build();
            Future<GenerateContentResponse> call = attempts.submit(() -> client.post()
                    .uri("/models/{model}:generateContent", model)
                    // Key in a header, not the ?key= query param, so it can't end up in URL/access logs
                    .header("x-goog-api-key", apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(GenerateContentResponse.class));
            try {
                return call.get(attemptTimeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                call.cancel(true);
                throw new AttemptTimedOut();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new LlmUnavailableException(UNAVAILABLE);
            } catch (InterruptedException e) {
                call.cancel(true);
                Thread.currentThread().interrupt();
                throw new LlmUnavailableException(UNAVAILABLE);
            }
        } finally {
            http.shutdownNow();
        }
    }

    // Our own signal, never shown or chained: the attempt's hard bound passed
    private static final class AttemptTimedOut extends RuntimeException {
        AttemptTimedOut() {
            super(null, null, false, false);
        }
    }

    private static RuntimeException timedOut(boolean boundByDeadline) {
        return boundByDeadline ? new AskDeadlineExceededException() : new LlmUnavailableException(UNAVAILABLE);
    }

    // A retry only when enough of the budget is left for it to have a real chance (after the pause)
    private static boolean canRetry(long deadline) {
        return remaining(deadline).compareTo(MIN_RETRY_BUDGET) >= 0;
    }

    private GenerateContentResponse retryOrFail(GenerateContentRequest request, long deadline, boolean retry) {
        if (!retry) {
            throw new LlmUnavailableException(UNAVAILABLE);
        }
        backoff.pause();
        return send(request, deadline, false);
    }

    private static Duration remaining(long deadline) {
        return Duration.ofNanos(deadline - System.nanoTime());
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    // An I/O failure while reading, as opposed to a body that arrived but isn't valid JSON (Jackson's parse errors
    // are IOExceptions too, so they are excluded)
    private static boolean isIoFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof JsonProcessingException) {
                return false;
            }
            if (t instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    // Retrying is only free if the request never reached Gemini: the connection itself failed
    private static boolean isConnectFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ConnectException || t instanceof HttpConnectTimeoutException) {
                return true;
            }
        }
        return false;
    }

    // A reply can be split across several parts, and a candidate can be empty or blocked, so this checks each
    // step instead of assuming candidates[0].content.parts[0] exists
    private static String extractText(GenerateContentResponse response) {
        if (response == null) {
            throw unusable("empty_body");
        }
        if (response.promptFeedback() != null && response.promptFeedback().blockReason() != null) {
            throw unusable("prompt_blocked:" + enumOrOther(response.promptFeedback().blockReason()));
        }
        if (response.candidates() == null || response.candidates().isEmpty()) {
            throw unusable("no_candidates");
        }
        Candidate candidate = response.candidates().getFirst();
        if (candidate.finishReason() != null && !USABLE_FINISH_REASONS.contains(candidate.finishReason())) {
            throw unusable("finish_reason:" + enumOrOther(candidate.finishReason()));
        }
        Content content = candidate.content();
        String text = content == null || content.parts() == null ? "" : content.parts().stream()
                .map(Part::text)
                .filter(Objects::nonNull)
                .collect(Collectors.joining())
                .strip();
        if (text.isEmpty()) {
            throw unusable("empty_text");
        }
        return text;
    }

    private static LlmBadResponseException unusable(String why) {
        log.warn("llm response unusable: {}", why);
        return new LlmBadResponseException(UNUSABLE);
    }

    private static String enumOrOther(String value) {
        return ENUM_VALUE.matcher(value).matches() ? value : "OTHER";
    }

    private static Throwable rootCause(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root;
    }

    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    // 200-600 ms: long enough for a momentary overload to pass, short enough not to matter to the user. Random so
    // that many clients failing at once don't all retry at the same instant.
    private static void jitteredPause() {
        try {
            Thread.sleep(200 + ThreadLocalRandom.current().nextLong(401));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmUnavailableException(UNAVAILABLE);
        }
    }

    // Minimal shapes of Gemini's JSON: only the fields we send or read. Unknown response fields
    // (usage metadata, safety ratings...) are ignored; null fields (a system prompt has no role) aren't sent.

    record GenerateContentRequest(Content systemInstruction, List<Content> contents) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Content(String role, List<Part> parts) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Part(String text) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record GenerateContentResponse(List<Candidate> candidates, PromptFeedback promptFeedback) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Candidate(Content content, String finishReason) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PromptFeedback(String blockReason) {
    }
}
