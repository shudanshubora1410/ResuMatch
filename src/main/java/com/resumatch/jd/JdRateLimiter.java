package com.resumatch.jd;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A sliding-window limit on how many job descriptions one seeker may check.
 *
 * <p>Each check can cost an AI call, and the free tier is small. Ten per hour
 * per seeker is generous for a human pasting adverts and useless for someone
 * trying to burn the quota. In-memory is enough here: this is a single-process
 * demo app and the limit exists to protect a shared key, not to enforce a
 * contract. A restart forgets the window, which is acceptable.</p>
 */
@Component
public class JdRateLimiter {

    /** Default checks allowed per seeker per window; overridden by configuration. */
    public static final int MAX_PER_WINDOW = 10;
    /** Window length. */
    public static final Duration WINDOW = Duration.ofHours(1);

    private final Map<Long, Deque<Instant>> hits = new ConcurrentHashMap<>();
    private final java.time.Clock clock;
    private final int maxPerWindow;

    /** The constructor Spring injects; the others are for tests. */
    @org.springframework.beans.factory.annotation.Autowired
    public JdRateLimiter(
            @org.springframework.beans.factory.annotation.Value("${resumatch.jd.rate-limit-per-hour:10}")
            int maxPerWindow) {
        this(java.time.Clock.systemUTC(), maxPerWindow);
    }

    /** Visible for tests, which need to move time without sleeping. */
    /** Default limits; used by tests and by callers without configuration. */
    public JdRateLimiter() {
        this(java.time.Clock.systemUTC(), MAX_PER_WINDOW);
    }

    public JdRateLimiter(java.time.Clock clock) {
        this(clock, MAX_PER_WINDOW);
    }

    public JdRateLimiter(java.time.Clock clock, int maxPerWindow) {
        this.clock = clock;
        this.maxPerWindow = Math.max(1, maxPerWindow);
    }

    /** How many checks one seeker may make per window. */
    public int maxPerWindow() {
        return maxPerWindow;
    }

    /** True when this seeker has used up the window. Does not record a hit. */
    public boolean isLimited(Long seekerId) {
        Deque<Instant> q = hits.get(seekerId);
        if (q == null) {
            return false;
        }
        synchronized (q) {
            prune(q);
            return q.size() >= maxPerWindow;
        }
    }

    /**
     * Records a hit and returns true when the caller may proceed. A rejected call
     * does not consume anything, so a seeker who keeps pressing the button does
     * not push their own reset time further out.
     */
    public boolean tryAcquire(Long seekerId) {
        Deque<Instant> q = hits.computeIfAbsent(seekerId, k -> new ArrayDeque<>());
        synchronized (q) {
            prune(q);
            if (q.size() >= maxPerWindow) {
                return false;
            }
            q.addLast(clock.instant());
            return true;
        }
    }

    /** Seconds until the oldest hit leaves the window; 0 when not limited. */
    public long secondsUntilFree(Long seekerId) {
        Deque<Instant> q = hits.get(seekerId);
        if (q == null) {
            return 0;
        }
        synchronized (q) {
            prune(q);
            if (q.size() < maxPerWindow) {
                return 0;
            }
            Instant oldest = q.peekFirst();
            return oldest == null ? 0
                    : Math.max(1, Duration.between(clock.instant(), oldest.plus(WINDOW)).toSeconds());
        }
    }

    /** Visible for tests. */
    public void reset(Long seekerId) {
        hits.remove(seekerId);
    }

    private void prune(Deque<Instant> q) {
        Instant cutoff = clock.instant().minus(WINDOW);
        // "!isAfter" not "isBefore": a check made exactly one hour ago is
        // outside the window, and leaving it in made the hour boundary one
        // check too strict.
        while (!q.isEmpty() && !q.peekFirst().isAfter(cutoff)) {
            q.pollFirst();
        }
    }
}
