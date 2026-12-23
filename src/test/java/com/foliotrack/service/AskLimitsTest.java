package com.foliotrack.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.foliotrack.exception.AskCapacityExceededException;
import com.foliotrack.exception.AskDeadlineExceededException;
import com.foliotrack.exception.LlmUnavailableException;
import com.foliotrack.exception.RateLimitExceededException;
import com.foliotrack.llm.LlmClient;
import com.foliotrack.repository.ReadOnlyQueryExecutor;
import com.foliotrack.repository.UserRepository;
import com.foliotrack.security.AskCapacity;
import com.foliotrack.security.AskLimitsProperties;
import com.foliotrack.security.AskRateLimitProperties;
import com.foliotrack.security.AskRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.io.ClassPathResource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// Phase U8: the global limits and the overall deadline of one ask, with the real AskRateLimiter and AskCapacity.
// The LLM and the database are mocks that can block or move the clock, so nothing here sleeps.
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AskLimitsTest {

    private static final String SQL = "SELECT symbol FROM v_my_holdings";
    private static final Duration DEADLINE = Duration.ofSeconds(120);

    @Mock
    private LlmClient llm;

    @Mock
    private ReadOnlyQueryExecutor queryExecutor;

    @Mock
    private UserRepository userRepository;

    private final TestClock clock = new TestClock(Instant.parse("2026-12-23T10:00:00Z"));

    @BeforeEach
    void users() {
        when(userRepository.existsById(anyLong())).thenReturn(true);
        when(queryExecutor.run(anyLong(), anyString(), any())).thenReturn(List.of(Map.of("symbol", "AAPL")));
    }

    private AskService service(AskCapacity capacity, int perMinute) {
        return new AskService(llm, new SqlValidator(), queryExecutor, userRepository, new ObjectMapper(),
                new AskRateLimiter(new AskRateLimitProperties(perMinute, 1000, 100), clock), capacity,
                limits(4, 100), clock, 32_768,
                new ClassPathResource("prompts/ask-sql-v3.txt"), new ClassPathResource("prompts/ask-answer-v2.txt"));
    }

    private static AskLimitsProperties limits(int maxConcurrent, int globalPerDay) {
        return new AskLimitsProperties(maxConcurrent, globalPerDay, DEADLINE, Duration.ofSeconds(150));
    }

    private AskCapacity capacity(int maxConcurrent, int globalPerDay) {
        return new AskCapacity(limits(maxConcurrent, globalPerDay), clock);
    }

    // ---------- Global concurrency ----------

    @Test
    void anAskBeyondTheGlobalConcurrencyLimitIsRefusedAndThePermitsComeBack() throws Exception {
        AskCapacity capacity = capacity(2, 100);
        AskService service = service(capacity, 100);
        CountDownLatch twoInside = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        when(llm.complete(anyString(), anyString(), any())).thenAnswer(call -> {
            if (call.getArgument(1, String.class).startsWith("blocking")) {
                twoInside.countDown();
                release.await(10, TimeUnit.SECONDS);
            }
            return call.getArgument(1, String.class).startsWith("Question:") ? "answer" : SQL;
        });

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> first = pool.submit(() -> service.ask(1L, "blocking 1"));
            Future<?> second = pool.submit(() -> service.ask(2L, "blocking 2"));
            assertThat(twoInside.await(10, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> service.ask(3L, "third"))
                    .isInstanceOfSatisfying(AskCapacityExceededException.class,
                            e -> assertThat(e.getRetryAfter()).isEqualTo(AskCapacity.BUSY_RETRY_AFTER));

            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        assertThat(capacity.availablePermits()).isEqualTo(2);
        assertThat(service.ask(3L, "now there is room").answer()).isNotBlank();
    }

    @Test
    void thePermitIsReleasedWhenTheLlmFails() {
        AskCapacity capacity = capacity(1, 100);
        AskService service = service(capacity, 100);
        when(llm.complete(anyString(), anyString(), any())).thenThrow(new LlmUnavailableException("down"));

        assertThatThrownBy(() -> service.ask(1L, "q")).isInstanceOf(LlmUnavailableException.class);

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    @Test
    void thePermitIsReleasedWhenTheDeadlinePasses() {
        AskCapacity capacity = capacity(1, 100);
        AskService service = service(capacity, 100);
        when(llm.complete(anyString(), anyString(), any())).thenAnswer(call -> {
            clock.advance(DEADLINE);
            return SQL;
        });

        assertThatThrownBy(() -> service.ask(1L, "q")).isInstanceOf(AskDeadlineExceededException.class);

        assertThat(capacity.availablePermits()).isEqualTo(1);
    }

    // ---------- Global budget ----------

    @Test
    void theGlobalDailyBudgetIsSharedByAllUsers() {
        when(llm.complete(anyString(), anyString(), any())).thenReturn(SQL, "answer", SQL, "answer");
        AskService service = service(capacity(4, 2), 100);
        service.ask(1L, "q");
        service.ask(2L, "q");

        assertThatThrownBy(() -> service.ask(3L, "q")).isInstanceOf(AskCapacityExceededException.class);
        verify(llm, times(4)).complete(anyString(), anyString(), any());
    }

    // The per-user limit runs first: a user hammering the endpoint can't spend everyone's daily budget
    @Test
    void asksRefusedByThePerUserLimitDoNotUseTheGlobalBudget() {
        when(llm.complete(anyString(), anyString(), any())).thenReturn(SQL, "answer", SQL, "answer", SQL, "answer");
        AskService service = service(capacity(4, 3), 1);
        service.ask(1L, "q");
        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> service.ask(1L, "q")).isInstanceOf(RateLimitExceededException.class);
        }

        service.ask(2L, "q");
        service.ask(3L, "q");
        assertThatThrownBy(() -> service.ask(4L, "q")).isInstanceOf(AskCapacityExceededException.class);
    }

    @Test
    void anUnknownUserUsesNoGlobalBudget() {
        when(userRepository.existsById(99L)).thenReturn(false);
        when(llm.complete(anyString(), anyString(), any())).thenReturn(SQL, "answer");
        AskService service = service(capacity(4, 1), 100);
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> service.ask(99L, "q")).isNotInstanceOf(AskCapacityExceededException.class);
        }

        assertThat(service.ask(1L, "q").answer()).isEqualTo("answer");
    }

    // ---------- One deadline over the whole ask ----------

    @Test
    void eachStepGetsOnlyTheTimeLeftOfOneDeadline() {
        AskService service = service(capacity(4, 100), 100);
        when(llm.complete(anyString(), anyString(), any())).thenAnswer(call -> {
            clock.advance(Duration.ofSeconds(40));
            return SQL;
        }).thenReturn("answer");
        when(queryExecutor.run(anyLong(), anyString(), any())).thenAnswer(call -> {
            clock.advance(Duration.ofSeconds(2));
            return List.of(Map.of("symbol", "AAPL"));
        });

        service.ask(1L, "q");

        verify(llm).complete(anyString(), eq("q"), eq(Duration.ofSeconds(120)));
        verify(queryExecutor).run(eq(1L), anyString(), eq(Duration.ofSeconds(80)));
        verify(llm).complete(anyString(), org.mockito.ArgumentMatchers.startsWith("Question:"),
                eq(Duration.ofSeconds(78)));
    }

    // Never pass a timeout below 1 s to the database: statement_timeout = 0 and setQueryTimeout(0) mean "no limit"
    @Test
    void lessThanOneSecondLeftBeforeTheQueryFailsWithTheDeadlineErrorAndRunsNothing() {
        AskService service = service(capacity(4, 100), 100);
        when(llm.complete(anyString(), anyString(), any())).thenAnswer(call -> {
            clock.advance(DEADLINE.minusMillis(999));
            return SQL;
        });

        assertThatThrownBy(() -> service.ask(1L, "q")).isInstanceOf(AskDeadlineExceededException.class);
        verify(queryExecutor, never()).run(anyLong(), anyString(), any());
    }

    @Test
    void exactlyOneSecondLeftStillRunsTheQueryWithOneSecond() {
        AskService service = service(capacity(4, 100), 100);
        when(llm.complete(anyString(), anyString(), any())).thenAnswer(call -> {
            clock.advance(DEADLINE.minusSeconds(1));
            return SQL;
        });
        when(queryExecutor.run(anyLong(), anyString(), any())).thenAnswer(call -> {
            clock.advance(Duration.ofMillis(10));
            return List.of(Map.of("symbol", "AAPL"));
        });

        assertThatThrownBy(() -> service.ask(1L, "q")).isInstanceOf(AskDeadlineExceededException.class);
        verify(queryExecutor).run(eq(1L), anyString(), eq(Duration.ofSeconds(1)));
        // the answer call was never made: less than a second was left for it
        verify(llm, times(1)).complete(anyString(), anyString(), any());
    }

    @Test
    void lessThanOneSecondLeftBeforeTheAnswerSkipsTheSecondLlmCall() {
        AskService service = service(capacity(4, 100), 100);
        when(llm.complete(anyString(), anyString(), any())).thenReturn(SQL);
        when(queryExecutor.run(anyLong(), anyString(), any())).thenAnswer(call -> {
            clock.advance(DEADLINE.minusMillis(500));
            return List.of(Map.of("symbol", "AAPL"));
        });

        assertThatThrownBy(() -> service.ask(1L, "q")).isInstanceOf(AskDeadlineExceededException.class);
        verify(llm, times(1)).complete(anyString(), anyString(), any());
    }

    // A wall-clock step backwards must not give an ask extra time
    @Test
    void aClockSteppingBackDoesNotExtendTheDeadline() {
        AskService service = service(capacity(4, 100), 100);
        when(llm.complete(anyString(), anyString(), any())).thenAnswer(call -> {
            clock.advance(Duration.ofSeconds(-30));
            return SQL;
        }).thenReturn("answer");

        service.ask(1L, "q");

        verify(queryExecutor).run(eq(1L), anyString(), eq(Duration.ofSeconds(120)));
    }

    @Test
    void concurrentAsksAllFinishAndReleaseEveryPermit() throws Exception {
        AskCapacity capacity = capacity(3, 1000);
        AskService service = service(capacity, 1000);
        when(llm.complete(anyString(), anyString(), any())).thenAnswer(call ->
                call.getArgument(1, String.class).startsWith("Question:") ? "answer" : SQL);
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<CompletableFuture<Void>> asks = new java.util.ArrayList<>();
            for (int i = 0; i < 200; i++) {
                long user = i % 20;
                asks.add(CompletableFuture.runAsync(() -> {
                    try {
                        service.ask(user, "q");
                    } catch (AskCapacityExceededException busy) {
                        // expected sometimes: more threads than permits
                    }
                }, pool));
            }
            CompletableFuture.allOf(asks.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
        }

        assertThat(capacity.availablePermits()).isEqualTo(3);
    }

    // Advances only when told to, from any thread
    private static final class TestClock extends Clock {
        private volatile Instant now;

        TestClock(Instant start) {
            this.now = start;
        }

        synchronized void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
