package com.resumatch.jd;

import com.resumatch.common.SlidingWindowRateLimiter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * The "Check a job" limit: 10 checks per seeker per hour.
 *
 * <p>Phase 4 added a second feature ("Resume coach") that needs exactly the same
 * sliding-window behaviour with a different number, so the mechanism moved to
 * {@link SlidingWindowRateLimiter} and this class became the thin,
 * feature-specific front of it. The public API is unchanged - every existing
 * caller and test still compiles and behaves the same - and both features now
 * share one implementation instead of drifting apart.</p>
 */
@Component
public class JdRateLimiter {

    /** Default checks allowed per seeker per window; overridden by configuration. */
    public static final int MAX_PER_WINDOW = 10;
    /** Window length. */
    public static final Duration WINDOW = Duration.ofHours(1);

    /** The name this feature's hits are filed under in the shared limiter. */
    static final String ACTION = "jd-check";

    private final SlidingWindowRateLimiter limiter;
    private final java.time.Clock clock;
    private final int maxPerWindow;

    /** The constructor Spring injects; the others are for tests. */
    @Autowired
    public JdRateLimiter(
            SlidingWindowRateLimiter limiter,
            @Value("${resumatch.jd.rate-limit-per-hour:10}") int maxPerWindow) {
        this(limiter, java.time.Clock.systemUTC(), maxPerWindow);
    }

    /** Default limits; used by tests and by callers without configuration. */
    public JdRateLimiter() {
        this(new SlidingWindowRateLimiter(), java.time.Clock.systemUTC(), MAX_PER_WINDOW);
    }

    /** A limiter driven by a clock the caller can wind forward. */
    public JdRateLimiter(java.time.Clock clock) {
        this(new SlidingWindowRateLimiter(clock, WINDOW), clock, MAX_PER_WINDOW);
    }

    public JdRateLimiter(java.time.Clock clock, int maxPerWindow) {
        this(new SlidingWindowRateLimiter(clock, WINDOW), clock, maxPerWindow);
    }

    /** Visible for tests and for wiring: share one limiter, choose a ceiling. */
    public JdRateLimiter(SlidingWindowRateLimiter limiter, java.time.Clock clock, int maxPerWindow) {
        this.limiter = limiter == null ? new SlidingWindowRateLimiter() : limiter;
        this.clock = clock == null ? java.time.Clock.systemUTC() : clock;
        this.maxPerWindow = Math.max(1, maxPerWindow);
    }

    /** How many checks one seeker may make per window. */
    public int maxPerWindow() {
        return maxPerWindow;
    }

    /** True when this seeker has used up the window. Does not record a hit. */
    public boolean isLimited(Long seekerId) {
        return limiter.isLimited(ACTION, seekerId, maxPerWindow);
    }

    /**
     * Records a hit and returns true when the caller may proceed. A rejected
     * call does not consume anything, so a seeker who keeps pressing the button
     * does not push their own reset time further out.
     */
    public boolean tryAcquire(Long seekerId) {
        return limiter.tryAcquire(ACTION, seekerId, maxPerWindow);
    }

    /** Seconds until the oldest hit leaves the window; 0 when not limited. */
    public long secondsUntilFree(Long seekerId) {
        return limiter.secondsUntilFree(ACTION, seekerId, maxPerWindow);
    }

    /** Visible for tests. */
    public void reset(Long seekerId) {
        limiter.reset(ACTION, seekerId);
    }

    /** Kept so the class can describe itself without exposing the shared limiter. */
    public Duration window() {
        return limiter.window();
    }

    /** The clock this limiter reads. Only the tests care. */
    Instant now() {
        return clock.instant();
    }
}
