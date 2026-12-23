package com.foliotrack.security;

import com.foliotrack.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthRateLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(1);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-19T10:00:00Z"));
    // 4 logins per IP, 2 per email, 2 registrations per IP, per minute
    private final AuthRateLimiter limiter =
            new AuthRateLimiter(new AuthRateLimitProperties(WINDOW, 4, 2, 2, 100), clock);

    // Guessing one account's password from many addresses is still capped by the per-email limit
    @Test
    void loginIsLimitedPerEmailAcrossIps() {
        limiter.checkLogin("10.0.0.1", "dana@example.com");
        limiter.checkLogin("10.0.0.2", "dana@example.com");

        assertThatThrownBy(() -> limiter.checkLogin("10.0.0.3", "dana@example.com"))
                .isInstanceOf(RateLimitExceededException.class);
    }

    // The per-email bucket uses the normalized email, so case and spaces don't buy extra attempts
    @Test
    void emailVariantsShareOneBucket() {
        limiter.checkLogin("10.0.0.1", "A@x.com");
        limiter.checkLogin("10.0.0.1", " a@x.com ");

        assertThatThrownBy(() -> limiter.checkLogin("10.0.0.1", "a@X.COM"))
                .isInstanceOf(RateLimitExceededException.class);
    }

    // Spraying many accounts from one address is capped by the per-IP limit
    @Test
    void loginIsLimitedPerIpAcrossEmails() {
        for (int i = 0; i < 4; i++) {
            limiter.checkLogin("10.0.0.1", "user" + i + "@example.com");
        }

        assertThatThrownBy(() -> limiter.checkLogin("10.0.0.1", "someone-new@example.com"))
                .isInstanceOf(RateLimitExceededException.class);
        assertThatCode(() -> limiter.checkLogin("10.0.0.2", "someone-new@example.com")).doesNotThrowAnyException();
    }

    @Test
    void registrationIsLimitedPerIp() {
        limiter.checkRegister("10.0.0.1");
        limiter.checkRegister("10.0.0.1");

        assertThatThrownBy(() -> limiter.checkRegister("10.0.0.1"))
                .isInstanceOf(RateLimitExceededException.class);
        assertThatCode(() -> limiter.checkRegister("10.0.0.2")).doesNotThrowAnyException();
    }

    // Login and register attempts from one IP are separate budgets
    @Test
    void registerAndLoginBudgetsAreIndependent() {
        limiter.checkRegister("10.0.0.1");
        limiter.checkRegister("10.0.0.1");

        assertThatCode(() -> limiter.checkLogin("10.0.0.1", "dana@example.com")).doesNotThrowAnyException();
    }

    @Test
    void exceptionCarriesTheTimeUntilTheWindowResets() {
        limiter.checkRegister("10.0.0.1");
        limiter.checkRegister("10.0.0.1");
        clock.advance(Duration.ofSeconds(15));

        assertThatThrownBy(() -> limiter.checkRegister("10.0.0.1"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        ex -> assertThat(ex.getRetryAfter()).isEqualTo(Duration.ofSeconds(45)));
    }

    // The per-IP check runs first, so one address adds at most loginPerIp emails per window to the per-email table:
    // filling that table takes about maxTrackedKeys / loginPerIp distinct addresses
    @Test
    void oneAddressCannotFillThePerEmailTable() {
        for (int i = 0; i < 50; i++) {
            try {
                limiter.checkLogin("10.0.0.1", "victim" + i + "@example.com");
            } catch (RateLimitExceededException ignored) {
                // 4 allowed by the per-IP limit, the rest refused before the email is looked at
            }
        }

        // 96 slots of the per-email table are still free for everyone else
        for (int i = 0; i < 96; i++) {
            String ip = "10.1." + (i / 4) + "." + (i % 4);
            String email = "other" + i + "@example.com";
            assertThatCode(() -> limiter.checkLogin(ip, email)).doesNotThrowAnyException();
        }
    }

    // Fail closed when full: a new address is refused, addresses already tracked keep their own budgets
    @Test
    void aFullPerIpTableRefusesNewAddressesButNotTrackedOnes() {
        AuthRateLimiter small = new AuthRateLimiter(new AuthRateLimitProperties(WINDOW, 4, 2, 2, 3), clock);
        small.checkRegister("10.0.0.1");
        small.checkRegister("10.0.0.2");
        small.checkRegister("10.0.0.3");
        clock.advance(Duration.ofSeconds(20));

        assertThatThrownBy(() -> small.checkRegister("10.0.0.4"))
                .isInstanceOfSatisfying(RateLimitExceededException.class,
                        ex -> assertThat(ex.getRetryAfter()).isEqualTo(Duration.ofSeconds(40)));
        assertThatCode(() -> small.checkRegister("10.0.0.1")).doesNotThrowAnyException();
    }

    @Test
    void limitsResetAfterTheWindow() {
        limiter.checkRegister("10.0.0.1");
        limiter.checkRegister("10.0.0.1");
        clock.advance(WINDOW);

        assertThatCode(() -> limiter.checkRegister("10.0.0.1")).doesNotThrowAnyException();
    }
}
