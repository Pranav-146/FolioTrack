package com.foliotrack.security;

import com.foliotrack.exception.RateLimitExceededException;
import com.foliotrack.service.AuthService;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

// Slows down password guessing and mass account creation on the public auth endpoints.
//
// Login has two budgets, and an attempt must fit both:
//  - per client IP: one address trying many accounts (credential stuffing, password spraying);
//  - per normalized email: many addresses (a botnet) guessing one account's password.
// Registration is limited per IP only. Every attempt counts, successful or not: counting only failures would need
// the limiter to run after the password check, and the point is to refuse before doing that (slow) work.
//
// The client IP is the TCP peer address. X-Forwarded-For is NOT trusted, because any client can set it and pick
// a fresh "IP" per request. Behind a reverse proxy, all traffic would then share the proxy's address; the fix is
// to configure the proxy as trusted (server.forward-headers-strategy), not to read the header blindly.
//
// In-memory and per instance (see RateLimiter): suitable for this single-instance app only.
@Component
public class AuthRateLimiter {

    private final RateLimiter loginByIp;
    private final RateLimiter loginByEmail;
    private final RateLimiter registerByIp;

    public AuthRateLimiter(AuthRateLimitProperties properties, Clock clock) {
        Duration window = properties.window();
        this.loginByIp = new RateLimiter(properties.loginPerIp(), window, clock);
        this.loginByEmail = new RateLimiter(properties.loginPerEmail(), window, clock);
        this.registerByIp = new RateLimiter(properties.registerPerIp(), window, clock);
    }

    public void checkLogin(String clientIp, String email) {
        enforce(loginByIp.tryAcquire(clientIp));
        // Normalized like the account lookup, so "A@x.com" and " a@x.com " can't be used for extra attempts
        enforce(loginByEmail.tryAcquire(AuthService.normalizeEmail(email)));
    }

    public void checkRegister(String clientIp) {
        enforce(registerByIp.tryAcquire(clientIp));
    }

    private static void enforce(Optional<Duration> retryAfter) {
        retryAfter.ifPresent(wait -> {
            throw new RateLimitExceededException(wait);
        });
    }
}
