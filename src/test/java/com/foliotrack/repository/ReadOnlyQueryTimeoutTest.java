package com.foliotrack.repository;

import com.foliotrack.exception.AskDeadlineExceededException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// The query gets the smaller of its own timeouts and what is left of the ask's deadline. Both PostgreSQL's
// statement_timeout and JDBC's setQueryTimeout read 0 as "no limit", so a budget under 1 s is refused instead of
// ever producing a 0.
class ReadOnlyQueryTimeoutTest {

    private static final Duration STATEMENT = Duration.ofSeconds(5);
    private static final Duration QUERY = Duration.ofSeconds(6);

    @ParameterizedTest
    @CsvSource({
            // budget ms, statement_timeout ms, JDBC seconds
            "90000, 5000, 6",
            "6000,  5000, 6",
            "5500,  5000, 5",
            "3500,  3500, 3",
            "1999,  1999, 1",
            "1000,  1000, 1",
    })
    void usesTheSmallerOfTheConfiguredTimeoutAndTheBudget(long budgetMillis, long statementMillis, int jdbcSeconds) {
        Duration budget = Duration.ofMillis(budgetMillis);

        assertThat(ReadOnlyQueryExecutor.statementTimeoutMillis(STATEMENT, budget)).isEqualTo(statementMillis);
        assertThat(ReadOnlyQueryExecutor.jdbcTimeoutSeconds(QUERY, budget)).isEqualTo(jdbcSeconds);
    }

    @ParameterizedTest
    @ValueSource(longs = {999, 500, 1, 0, -1000})
    void aBudgetUnderOneSecondIsTheDeadlineErrorNeverAZeroTimeout(long budgetMillis) {
        Duration budget = Duration.ofMillis(budgetMillis);

        assertThatThrownBy(() -> ReadOnlyQueryExecutor.statementTimeoutMillis(STATEMENT, budget))
                .isInstanceOf(AskDeadlineExceededException.class);
        assertThatThrownBy(() -> ReadOnlyQueryExecutor.jdbcTimeoutSeconds(QUERY, budget))
                .isInstanceOf(AskDeadlineExceededException.class);
    }
}
