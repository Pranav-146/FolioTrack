package com.foliotrack.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.foliotrack.dto.AskResponse;
import com.foliotrack.exception.AskCapacityExceededException;
import com.foliotrack.exception.AskDeadlineExceededException;
import com.foliotrack.exception.LlmBadResponseException;
import com.foliotrack.exception.LlmUnavailableException;
import com.foliotrack.exception.NotFoundException;
import com.foliotrack.exception.QueryRejectedException;
import com.foliotrack.exception.QueryRejectedException.Reason;
import com.foliotrack.exception.RateLimitExceededException;
import com.foliotrack.llm.LlmClient;
import com.foliotrack.repository.ReadOnlyQueryExecutor;
import com.foliotrack.repository.UserRepository;
import com.foliotrack.security.AskCapacity;
import com.foliotrack.security.AskLimitsProperties;
import com.foliotrack.security.AskRateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// "Ask your portfolio": question -> LLM writes SQL -> validate -> run read-only as this user -> LLM summarizes.
// No @Transactional here: the query runs in its own read-only transaction on a separate pool (see
// ReadOnlyQueryExecutor), and we don't want a DB transaction held open while waiting on two LLM calls.
//
// Bounded at every step: a per-user rate limit before anything else, then the global limits (AskCapacity: asks at
// once, asks per day over all users), a 500-character question (AskRequest), the validator's size limits on the SQL,
// a 5 s query timeout, at most 100 rows, and at most maxResultBytes of result JSON passed to the second LLM call
// (and so, in summarized form, to the client). One deadline (foliotrack.ask-limits.deadline) covers the whole ask:
// each LLM call, with its retries, and the query get only what is left of it.
//
// Logging: exactly one line per ask, with the user id, the outcome, a hash and the length of the generated SQL, the
// row count and the timings. Never the question, the SQL, the rows, the answer or a database error message: they
// are the user's financial data (and, for the question, free text that may contain anything). The hash still lets
// an operator match two failures caused by the same generated query.
@Service
public class AskService {

    private static final Logger log = LoggerFactory.getLogger(AskService.class);

    // The prompt tells the model to output this when the views can't answer the question
    private static final String CANNOT_ANSWER = "CANNOT_ANSWER";
    private static final String OUT_OF_SCOPE_ANSWER = "I can only answer questions about your own cash, holdings, "
            + "orders and transactions. Try asking something like \"What is my biggest holding?\"";

    // Models often wrap SQL in ```sql ... ``` despite being told not to; take what's inside the fence.
    // [^`]* can't overlap with the fences around it, so matching is linear (no catastrophic backtracking);
    // the surrounding whitespace is stripped afterwards instead of by the regex.
    private static final Pattern CODE_FENCE = Pattern.compile("```(?:sql)?([^`]*)```", Pattern.CASE_INSENSITIVE);

    private final LlmClient llmClient;
    private final SqlValidator sqlValidator;
    private final ReadOnlyQueryExecutor queryExecutor;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final AskRateLimiter rateLimiter;
    private final AskCapacity capacity;
    private final Duration deadline;
    private final Clock clock;
    private final int maxResultBytes;
    private final String sqlPrompt;
    private final String answerPrompt;

    // Prompts live in versioned resource files: a prompt change is a reviewed diff, and v3 can sit beside v2
    public AskService(LlmClient llmClient, SqlValidator sqlValidator, ReadOnlyQueryExecutor queryExecutor,
                      UserRepository userRepository, ObjectMapper objectMapper, AskRateLimiter rateLimiter,
                      AskCapacity capacity, AskLimitsProperties limits, Clock clock,
                      @Value("${foliotrack.ask.max-result-bytes:32768}") int maxResultBytes,
                      @Value("classpath:prompts/ask-sql-v3.txt") Resource sqlPrompt,
                      @Value("classpath:prompts/ask-answer-v2.txt") Resource answerPrompt) {
        this.llmClient = llmClient;
        this.sqlValidator = sqlValidator;
        this.queryExecutor = queryExecutor;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
        this.rateLimiter = rateLimiter;
        this.capacity = capacity;
        this.deadline = limits.deadline();
        this.clock = clock;
        this.maxResultBytes = maxResultBytes;
        this.sqlPrompt = read(sqlPrompt);
        this.answerPrompt = read(answerPrompt);
    }

    public AskResponse ask(long userId, String question) {
        Trace trace = new Trace(userId);
        try {
            AskResponse response = answer(userId, question, trace);
            trace.outcome = response.sql() == null ? "OUT_OF_SCOPE" : "ANSWERED";
            return response;
        } catch (QueryRejectedException e) {
            trace.outcome = "REJECTED:" + e.getReason();
            throw e;
        } catch (LlmUnavailableException | LlmBadResponseException e) {
            trace.outcome = "LLM_ERROR:" + e.getClass().getSimpleName();
            throw e;
        } catch (RateLimitExceededException e) {
            trace.outcome = "RATE_LIMITED";
            throw e;
        } catch (AskCapacityExceededException e) {
            trace.outcome = "CAPACITY";
            throw e;
        } catch (AskDeadlineExceededException e) {
            trace.outcome = "DEADLINE";
            throw e;
        } catch (RuntimeException e) {
            trace.outcome = "ERROR:" + e.getClass().getSimpleName();
            throw e;
        } finally {
            trace.log();
        }
    }

    private AskResponse answer(long userId, String question, Trace trace) {
        // One deadline for the whole ask, started first: the proxy's timer is already running
        Deadline until = new Deadline(clock, deadline);
        // Cheapest checks first: an ask over this user's budget, or for an unknown user, costs no LLM call and none
        // of the global capacity
        rateLimiter.check(userId);
        if (!userRepository.existsById(userId)) {
            throw new NotFoundException("User not found: " + userId);
        }
        // Released however the ask ends: answer, exception or deadline
        try (AskCapacity.Permit ignored = capacity.acquire()) {
            return answerWithin(userId, question, trace, until);
        }
    }

    private AskResponse answerWithin(long userId, String question, Trace trace, Deadline until) {
        long llmStart = System.nanoTime();
        String sql = extractSql(llmClient.complete(sqlPrompt, question, until.remaining()));
        trace.llmNanos += System.nanoTime() - llmStart;
        if (sql.equals(CANNOT_ANSWER)) {
            return new AskResponse(question, null, 0, false, OUT_OF_SCOPE_ANSWER);
        }
        trace.sql(sql);

        String safeSql = sqlValidator.validateAndWrap(sql);

        List<Map<String, Object>> rows;
        long dbStart = System.nanoTime();
        try {
            rows = queryExecutor.run(userId, safeSql, until.remaining());
        } catch (DataAccessException e) {
            // e.g. the model invented a column, hit the timeout, or (if the validator ever missed something) the
            // read-only role was denied. Only the SQLSTATE is kept: PostgreSQL's message text can quote values.
            trace.sqlState = sqlState(e);
            throw new QueryRejectedException(Reason.DATABASE_ERROR);
        } finally {
            trace.dbNanos = System.nanoTime() - dbStart;
        }

        Result result = capped(rows);
        trace.rows = result.rowCount();
        trace.truncated = result.truncated();

        llmStart = System.nanoTime();
        String answer = llmClient.complete(answerPrompt, """
                Question: %s
                SQL: %s
                Result rows (JSON): %s
                Result truncated: %s""".formatted(question, sql, result.json(), result.truncated()), until.remaining());
        trace.llmNanos += System.nanoTime() - llmStart;
        return new AskResponse(question, sql, result.rowCount(), result.truncated(), answer);
    }

    private record Result(String json, int rowCount, boolean truncated) {
    }

    // The end of one ask's time. remaining() is what the next step may use; under one second the ask stops with the
    // deadline error before that step starts (and no timeout of 0, meaning "none", is ever passed on). The clock is
    // never read as going backwards, so a wall-clock step back can't give an ask extra time.
    private static final class Deadline {

        private static final Duration MIN_STEP = Duration.ofSeconds(1);

        private final Clock clock;
        private final Instant end;
        private Instant latest;

        Deadline(Clock clock, Duration length) {
            this.clock = clock;
            this.latest = clock.instant();
            this.end = latest.plus(length);
        }

        Duration remaining() {
            Instant now = clock.instant();
            if (now.isAfter(latest)) {
                latest = now;
            }
            Duration left = Duration.between(latest, end);
            if (left.compareTo(MIN_STEP) < 0) {
                throw new AskDeadlineExceededException();
            }
            return left;
        }
    }

    // Keeps whole rows, in order, while the JSON array stays within maxResultBytes (UTF-8), and at most MAX_ROWS.
    // The validator's wrapper asks for MAX_ROWS + 1, so receiving that extra row means the result was cut off.
    //
    // Why truncate rather than reject: a broad question ("list my orders") still gets a useful, honest answer about
    // the first part, and the flag (in the response, and in the answer prompt) makes sure it's not presented as
    // complete. The one case that is rejected: not even the first row fits, so there is nothing to summarize.
    private Result capped(List<Map<String, Object>> rows) {
        boolean truncated = rows.size() > SqlValidator.MAX_ROWS;
        StringBuilder json = new StringBuilder("[");
        int bytes = 2; // "[" and "]"
        int kept = 0;
        for (Map<String, Object> row : rows.subList(0, Math.min(rows.size(), SqlValidator.MAX_ROWS))) {
            String rowJson = toJson(row);
            int rowBytes = rowJson.getBytes(StandardCharsets.UTF_8).length + (kept == 0 ? 0 : 1);
            if (bytes + rowBytes > maxResultBytes) {
                truncated = true;
                break;
            }
            json.append(kept == 0 ? "" : ",").append(rowJson);
            bytes += rowBytes;
            kept++;
        }
        if (kept == 0 && !rows.isEmpty()) {
            throw new QueryRejectedException(Reason.RESULT_TOO_LARGE);
        }
        return new Result(json.append(']').toString(), kept, truncated);
    }

    private static String extractSql(String reply) {
        String sql = reply.strip();
        Matcher fence = CODE_FENCE.matcher(sql);
        if (fence.find()) {
            sql = fence.group(1).strip();
        }
        // A single trailing ';' is harmless formatting. Any other ';' stays and the validator rejects it.
        if (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).strip();
        }
        return sql;
    }

    private String toJson(Map<String, Object> row) {
        try {
            return objectMapper.writeValueAsString(row);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize a query result row");
        }
    }

    private static String sqlState(DataAccessException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null) {
                return sql.getSQLState();
            }
        }
        return "none";
    }

    private static String read(Resource resource) {
        try {
            return resource.getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read prompt " + resource.getDescription(), e);
        }
    }

    // What one ask did, collected as it goes and logged once at the end, whatever the outcome
    private static final class Trace {

        private final long userId;
        private final long start = System.nanoTime();
        private String outcome = "UNKNOWN";
        private String sqlHash = "-";
        private int sqlLength;
        private int rows;
        private boolean truncated;
        private String sqlState = "-";
        private long llmNanos;
        private long dbNanos;

        Trace(long userId) {
            this.userId = userId;
        }

        void sql(String sql) {
            this.sqlLength = sql.length();
            this.sqlHash = sha256Prefix(sql);
        }

        void log() {
            boolean normal = outcome.equals("ANSWERED") || outcome.equals("OUT_OF_SCOPE");
            String format = "ask user={} outcome={} sql_sha256={} sql_len={} rows={} truncated={} sqlstate={} "
                    + "llm_ms={} db_ms={} total_ms={}";
            Object[] args = {userId, outcome, sqlHash, sqlLength, rows, truncated, sqlState,
                    llmNanos / 1_000_000, dbNanos / 1_000_000, (System.nanoTime() - start) / 1_000_000};
            if (normal) {
                AskService.log.info(format, args);
            } else {
                AskService.log.warn(format, args);
            }
        }

        // A fingerprint, not the text: 12 hex characters (48 bits) are plenty to tell queries apart in the logs
        private static String sha256Prefix(String sql) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(sql.getBytes(StandardCharsets.UTF_8));
                return HexFormat.of().formatHex(digest, 0, 6);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
