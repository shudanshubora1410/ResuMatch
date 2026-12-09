package com.resumatch.common;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A sliding-window limit on how many expensive actions one user may take.
 *
 * <p>Generalised from the "Check a job" limiter when the resume coach needed the
 * same thing with a different number and a different window. The behaviour that
 * matters is identical and was easy to get wrong the first time, so it lives
 * here once:</p>
 * <ul>
 *   <li>The window slides: an action made exactly one window ago has expired.</li>
 *   <li>A <em>rejected</em> action records nothing, so somebody hammering the
 *       button does not push their own reset time further into the future.</li>
 *   <li>Counting is per user and per feature: the same seeker id has a separate
 *       queue for each action name.</li>
 * </ul>
 *
 * <p>In-memory on purpose. This is a single-process demo app and the limit
 * protects a shared free-tier key, not a paid contract. A restart forgets the
 * window, which is the right amount of state for that job.</p>
 */
@Component
public class SlidingWindowRateLimiter {

    /** How long one window is; the same for every action. */
    private final Duration window;
    private final java.time.Clock clock;
    /** action key ("jd-check:5") -> timestamps of accepted actions, oldest first. */
    private final Map<String, Deque<Instant>> hits = new ConcurrentHashMap<>();

    /** The constructor Spring injects: one hour, per-action limits passed by callers. */
    public SlidingWindowRateLimiter() {
        this(Clock.systemUTC(), Duration.ofHours(1));
    }

    /** Visible for tests, which need to move time without sleeping. */
    public SlidingWindowRateLimiter(Clock clock) {
        this(clock == null ? Clock.systemUTC() : clock, Duration.ofHours(1));
    }

    public SlidingWindowRateLimiter(Clock clock, Duration window) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.window = window == null || window.isNegative() || window.isZero()
                ? Duration.ofHours(1) : window;
    }

    /** The window length, for the "try again in N minutes" sentence. */
    public Duration window() {
        return window;
    }

    /** True when this user has used up the window. Does not record anything. */
    public boolean isLimited(String action, Long userId, int limit) {
        Deque<Instant> q = hits.get(key(action, userId));
        if (q == null) {
            return false;
        }
        synchronized (q) {
            prune(q);
            return q.size() >= Math.max(1, limit);
        }
    }

    /**
     * Records a hit and returns true when the caller may proceed. A rejected
     * call consumes nothing.
     */
    public boolean tryAcquire(String action, Long userId, int limit) {
        int max = Math.max(1, limit);
        Deque<Instant> q = hits.computeIfAbsent(key(action, userId), k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q);
            if (q.size() >= max) {
                return false;
            }
            q.addLast(clock.instant());
            return true;
        }
    }

    /** Seconds until the oldest accepted action leaves the window; 0 when not limited. */
    public long secondsUntilFree(String action, Long userId, int limit) {
        Deque<Instant> q = hits.get(key(action, userId));
        if (q == null) {
            return 0;
        }
        synchronized (q) {
            prune(q);
            if (q.size() < Math.max(1, limit)) {
                return 0;
            }
            Instant oldest = q.peekFirst();
            return oldest == null ? 0
                    : Math.max(1, Duration.between(clock.instant(), oldest.plus(window)).toSeconds());
        }
    }

    /** How many accepted actions are currently inside the window. */
    public int countInWindow(String action, Long userId) {
        Deque<Instant> q = hits.get(key(action, userId));
        if (q == null) {
            return 0;
        }
        synchronized (q) {
            prune(q);
            return q.size();
        }
    }

    /** Forget one user's history for one action. Tests and demos only. */
    public void reset(String action, Long userId) {
        hits.remove(key(action, userId));
    }

    private static String key(String action, Long userId) {
        return (action == null ? "" : action) + ":" + (userId == null ? "*" : userId);
    }

    private void prune(Deque<Instant> q) {
        Instant cutoff = clock.instant().minus(window);
        // "!isAfter", not "isBefore": a hit made exactly one window ago is
        // outside the window. Leaving it in made the boundary one hit too strict.
        while (!q.isEmpty() && !q.peekFirst().isAfter(cutoff)) {
            q.pollFirst();
        }
    }
}
