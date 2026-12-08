package com.resumatch.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Remembers which providers are temporarily not worth calling.
 *
 * <p>The real log this comes from had Groq answering <b>403</b> on every single
 * request. A 403 is not transient - the key is wrong, revoked, or the account is
 * out of credit - and yet every user action asked it again, waited for it again,
 * and logged the same failure again. The same is true of a provider that has
 * just timed out four times in a row: retrying it one second later mostly spends
 * the user's patience, not the provider's quota.</p>
 *
 * <p>The rules are deliberately only two, because a complicated circuit breaker
 * is harder to reason about than the failure it protects against:</p>
 * <ul>
 *   <li><b>Access denied (401/403)</b> - pause for {@value #DENIED_MINUTES}
 *       minutes. Waiting will not fix a bad key.</li>
 *   <li><b>Exhausted after its retries</b> (timeouts, 503s) - pause for
 *       {@value #FAILED_SECONDS} seconds. Long enough to stop the pile-up,
 *       short enough that a blip does not remove the provider for the session.</li>
 * </ul>
 *
 * <p>A paused provider is skipped instantly and counts as "no reply", so the
 * caller falls through to the next provider or its own deterministic fallback.
 * Any success clears the pause. In-memory only: a restart forgets everything,
 * which is the right amount of state for this.</p>
 */
@Component
public class ProviderCooldown {

    private static final Logger log = LoggerFactory.getLogger(ProviderCooldown.class);

    /** How long a 401/403 puts a provider aside. */
    public static final long DENIED_MINUTES = 5L;

    /** How long a provider that failed its whole retry schedule is put aside. */
    public static final long FAILED_SECONDS = 60L;

    /** One pause: when it ends and why it started. */
    public record Pause(Instant until, String reason, int status) {
        public boolean isActive(Instant now) {
            return now.isBefore(until);
        }
    }

    private final Map<String, Pause> pausedUntil = new ConcurrentHashMap<>();
    private final Clock clock;

    @Autowired
    public ProviderCooldown() {
        this(Clock.systemUTC());
    }

    /** Visible for tests. */
    public ProviderCooldown(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * True when this provider should not be called. Also drops an expired pause,
     * so the state never needs a sweeper thread.
     */
    public boolean isPaused(String provider) {
        if (provider == null) {
            return false;
        }
        Pause p = pausedUntil.get(provider);
        if (p == null) {
            return false;
        }
        if (p.isActive(clock.instant())) {
            return true;
        }
        // Expired: forget it so the next call is normal again.
        pausedUntil.remove(provider, p);
        return false;
    }

    /** When the pause ends, or null when the provider is not paused. */
    public Instant pausedUntil(String provider) {
        Pause p = provider == null ? null : pausedUntil.get(provider);
        return p != null && p.isActive(clock.instant()) ? p.until() : null;
    }

    /** Why it was paused, in words a person can read. Null when not paused. */
    public String pausedReason(String provider) {
        Pause p = provider == null ? null : pausedUntil.get(provider);
        return p != null && p.isActive(clock.instant()) ? p.reason() : null;
    }

    /** Whole seconds left in the pause; 0 when not paused. */
    public long secondsRemaining(String provider) {
        Instant until = pausedUntil(provider);
        if (until == null) {
            return 0L;
        }
        long s = Duration.between(clock.instant(), until).toSeconds();
        return Math.max(1L, s);
    }

    /**
     * Record that a provider answered with an HTTP status. 401/403 starts the
     * long pause; the short pause is applied by {@link #recordFailure(String)}
     * once the provider has exhausted its own retries.
     */
    public void recordStatus(String provider, int status) {
        if (status == 401 || status == 403) {
            pause(provider, Duration.ofMinutes(DENIED_MINUTES),
                    status == 403 ? "access denied (HTTP 403)" : "unauthorised (HTTP 401)", status);
        }
    }

    /**
     * The provider failed everything it was willing to try. Pause it briefly so
     * the next user action does not repeat the same wait.
     */
    public void recordFailure(String provider) {
        pause(provider, Duration.ofSeconds(FAILED_SECONDS),
                "failed after its retries", 0);
    }

    /** A successful call clears any pause and starts the count again. */
    public void recordSuccess(String provider) {
        if (provider == null) {
            return;
        }
        Pause removed = pausedUntil.remove(provider);
        if (removed != null) {
            log.info("{}: answering again, pause cleared", provider);
        }
    }

    /** Visible for tests and for the status endpoint. */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String name : pausedUntil.keySet()) {
            if (!isPaused(name)) {
                continue;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("paused", true);
            one.put("pausedUntil", pausedUntil(name));
            one.put("secondsRemaining", secondsRemaining(name));
            one.put("reason", pausedReason(name));
            out.put(name, one);
        }
        return out;
    }

    /** Forget everything. Tests only. */
    public void clear() {
        pausedUntil.clear();
    }

    private void pause(String provider, Duration howLong, String reason, int status) {
        if (provider == null || howLong == null || howLong.isNegative() || howLong.isZero()) {
            return;
        }
        Instant until = clock.instant().plus(howLong);
        Pause existing = pausedUntil.get(provider);
        if (existing != null && existing.isActive(clock.instant()) && existing.until().isAfter(until)) {
            // Already paused for longer; do not shorten it because of a later blip.
            return;
        }
        pausedUntil.put(provider, new Pause(until, reason, status));
        // Logged once per pause, not once per request: a wall of identical lines
        // is how a real outage gets missed.
        long minutes = howLong.toMinutes();
        if (minutes >= 1) {
            log.warn("{}: {}, paused for {} minute{}", provider, reason, minutes, minutes == 1 ? "" : "s");
        } else {
            log.warn("{}: {}, paused for {} seconds", provider, reason, howLong.toSeconds());
        }
    }
}
