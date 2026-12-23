package com.foliotrack.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

// Fixed-window counter per key: at most `limit` attempts per `window`, counted from a key's first attempt.
//
// Why fixed window: it is the simplest scheme that is exact and easy to test. Its known weakness is a burst at a
// window boundary (up to 2x the limit across two adjacent windows), which is acceptable for slowing down password
// guessing. A token bucket or sliding log would smooth that out at the cost of more code.
//
// Bounded memory, strictly: at most maxTrackedKeys keys, whatever the traffic.
//  - Every window has the same length, so windows expire in the order they started. The map keeps that order
//    (insertion order: a key whose window is over is removed, and comes back at the end), so expired entries are
//    always at its head. Each call removes the expired head entries and stops at the first active one: amortised
//    O(1), never a scan of the whole table.
//  - An active entry is never evicted: evicting one would reset that key's limit, which is exactly what an attacker
//    filling the table would want.
//  - When the table is full of active entries, a NEW key is refused (fail closed) until the oldest window ends;
//    keys already tracked are counted as usual. The trade-off: whoever fills the table blocks new keys for up to one
//    window. Letting new keys through untracked (fail open) would instead give anyone who fills it unlimited attempts.
//    README "Rate limits" sets out how hard filling each table is.
//
// One lock around each call. The clock is read inside it and never goes backwards (a wall-clock step back is held at
// the latest reading), so the start-order invariant above holds under concurrency. The lock is held for a few map
// operations; the slow work (BCrypt, the LLM) happens outside it.
//
// The count stops at the limit (a rejected attempt changes nothing), so it can never overflow.
//
// State lives in this JVM's memory: limits are per instance and reset on restart. With several instances behind a
// load balancer each would count separately, and a shared store (Redis, a DB table) would be needed. That's out of
// scope (SPEC addendum: single instance, no new infrastructure).
public final class RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    // Default bound per limiter. An entry is a key (an IP, an email of at most 254 characters, a user id) plus a
    // small window record: well under 1 KiB, so 10 000 entries stay within a few MiB.
    public static final int DEFAULT_MAX_TRACKED_KEYS = 10_000;

    private record Window(Instant start, int count) {
    }

    private final String name;
    private final int limit;
    private final Duration window;
    private final Clock clock;
    private final int maxTrackedKeys;
    // Guarded by this. Insertion order = window start order (see above).
    private final LinkedHashMap<String, Window> windows = new LinkedHashMap<>();
    private Instant latest = Instant.MIN;
    private boolean full;

    public RateLimiter(int limit, Duration window, Clock clock) {
        this("rate-limiter", limit, window, clock, DEFAULT_MAX_TRACKED_KEYS);
    }

    RateLimiter(int limit, Duration window, Clock clock, int maxTrackedKeys) {
        this("rate-limiter", limit, window, clock, maxTrackedKeys);
    }

    // name only labels the log line written when the table fills up
    public RateLimiter(String name, int limit, Duration window, Clock clock, int maxTrackedKeys) {
        if (limit < 1 || maxTrackedKeys < 1 || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("A rate limit needs a limit, a window and a table size above zero");
        }
        this.name = name;
        this.limit = limit;
        this.window = window;
        this.clock = clock;
        this.maxTrackedKeys = maxTrackedKeys;
    }

    // Empty when the attempt is allowed; otherwise how long until it may be tried again
    public synchronized Optional<Duration> tryAcquire(String key) {
        Instant now = now();
        removeExpired(now);

        Window current = windows.get(key);
        if (current == null) {
            if (windows.size() >= maxTrackedKeys) {
                warnOnceWhenFull();
                // The oldest window ends first; that is when a slot frees up
                return Optional.of(Duration.between(now, windows.firstEntry().getValue().start().plus(window)));
            }
            full = false;
            windows.put(key, new Window(now, 1));
            return Optional.empty();
        }
        if (current.count() < limit) {
            // Replacing the value of an existing key keeps its place in the order
            windows.put(key, new Window(current.start(), current.count() + 1));
            return Optional.empty();
        }
        // Over the limit: nothing changes, so retrying can't extend the window (or overflow the count)
        return Optional.of(Duration.between(now, current.start().plus(window)));
    }

    synchronized int trackedKeys() {
        return windows.size();
    }

    // Never earlier than a reading already used, so entries stay in start order even if the wall clock steps back
    private Instant now() {
        Instant reading = clock.instant();
        if (reading.isAfter(latest)) {
            latest = reading;
        }
        return latest;
    }

    private void removeExpired(Instant now) {
        Iterator<Map.Entry<String, Window>> oldestFirst = windows.entrySet().iterator();
        while (oldestFirst.hasNext() && !now.isBefore(oldestFirst.next().getValue().start().plus(window))) {
            oldestFirst.remove();
        }
    }

    // One line when the table fills up, not one per refused request (that would let an attacker flood the log)
    private void warnOnceWhenFull() {
        if (!full) {
            full = true;
            log.warn("rate limiter full: limiter={} max_tracked_keys={}; new keys are refused until the oldest window"
                    + " ends", name, maxTrackedKeys);
        }
    }
}
