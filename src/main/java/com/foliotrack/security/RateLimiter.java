package com.foliotrack.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

// Fixed-window counter per key: at most `limit` attempts per `window`, counted from a key's first attempt.
//
// Why fixed window: it is the simplest scheme that is exact and easy to test. Its known weakness is a burst at a
// window boundary (up to 2x the limit across two adjacent windows), which is acceptable for slowing down password
// guessing. A token bucket or sliding log would smooth that out at the cost of more code.
//
// State lives in this JVM's memory: limits are per instance and reset on restart. With several instances behind a
// load balancer each would count separately, and a shared store (Redis, a DB table) would be needed. That's out of
// scope (SPEC addendum: single instance, no new infrastructure).
public final class RateLimiter {

    // Bounds memory when an attacker cycles through endless keys (random emails). Past this size, expired windows
    // are swept out before a new key is added.
    static final int DEFAULT_MAX_TRACKED_KEYS = 10_000;

    private record Window(Instant start, int count) {
    }

    private final int limit;
    private final Duration window;
    private final Clock clock;
    private final int maxTrackedKeys;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    public RateLimiter(int limit, Duration window, Clock clock) {
        this(limit, window, clock, DEFAULT_MAX_TRACKED_KEYS);
    }

    RateLimiter(int limit, Duration window, Clock clock, int maxTrackedKeys) {
        this.limit = limit;
        this.window = window;
        this.clock = clock;
        this.maxTrackedKeys = maxTrackedKeys;
    }

    // Empty when the attempt is allowed; otherwise how long until this key's window resets.
    // compute() runs atomically per key, so concurrent requests for one key can't both slip under the limit.
    public Optional<Duration> tryAcquire(String key) {
        Instant now = clock.instant();
        if (windows.size() >= maxTrackedKeys) {
            windows.values().removeIf(w -> isOver(w, now));
        }
        Window current = windows.compute(key, (k, w) -> w == null || isOver(w, now)
                ? new Window(now, 1)
                : new Window(w.start(), w.count() + 1));
        if (current.count() <= limit) {
            return Optional.empty();
        }
        // A rejected attempt still counts but doesn't move the window, so retrying can't extend a lockout
        return Optional.of(Duration.between(now, current.start().plus(window)));
    }

    int trackedKeys() {
        return windows.size();
    }

    private boolean isOver(Window w, Instant now) {
        return !now.isBefore(w.start().plus(window));
    }
}
