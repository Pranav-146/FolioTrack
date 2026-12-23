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
// Each limiter tracks at most maxTrackedKeys keys and, when full of active windows, refuses NEW keys (see RateLimiter).
// How hard that is to cause, per table, with the default 10 000 keys and one-minute windows:
//  - per email: the per-IP check runs first, so one address adds at most loginPerIp (20) emails a minute; filling
//    the table takes about 500 addresses within one minute. Then new emails are refused, known ones still work.
//  - per IP (login and register): it takes 10 000 distinct client addresses within one minute, i.e. a botnet, or a
//    single IPv6 network if the app is exposed to IPv6 clients directly (one /64 holds 2^64 addresses). While it is
//    full, logins and registrations from addresses not yet seen in the last minute are refused.
// The alternative, letting new keys through untracked, would give whoever fills a table unlimited attempts, so a
// temporary lockout of new clients is the lesser harm. It lifts as soon as the oldest window ends.
//
// In-memory and per instance (see RateLimiter): suitable for this single-instance app only.
@Component
public class AuthRateLimiter {

    private final RateLimiter loginByIp;
    private final RateLimiter loginByEmail;
    private final RateLimiter registerByIp;

    public AuthRateLimiter(AuthRateLimitProperties properties, Clock clock) {
        Duration window = properties.window();
        int maxKeys = properties.maxTrackedKeys();
        this.loginByIp = new RateLimiter("login-per-ip", properties.loginPerIp(), window, clock, maxKeys);
        this.loginByEmail = new RateLimiter("login-per-email", properties.loginPerEmail(), window, clock, maxKeys);
        this.registerByIp = new RateLimiter("register-per-ip", properties.registerPerIp(), window, clock, maxKeys);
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
