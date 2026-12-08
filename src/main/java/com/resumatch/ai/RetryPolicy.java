package com.resumatch.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ThreadLocalRandom;

/**
 * When an upstream chat call is worth repeating, and how long to wait first.
 *
 * <p>Written after a real run where the chat model answered HTTP 503 "high
 * demand" eight times in about two seconds and then a 429. Nothing retried, so
 * every candidate skill was silently dropped and Stage 2 reported 0 of 10
 * rescued. That is a transport problem, not a matching problem: the same prompt
 * succeeds a few seconds later.</p>
 *
 * <p>The policy:</p>
 * <ul>
 *   <li><b>Retry</b> 429 (rate limit), 500 and 503 (upstream trouble) and
 *       connection/read timeouts. These are transient by definition.</li>
 *   <li><b>Never retry</b> 400, 401, 403. A malformed request or a bad key
 *       fails identically forever, and retrying a 403 just burns the daily
 *       quota we are already out of.</li>
 *   <li><b>Back off</b> 2 s, 4 s, 8 s with small jitter, honouring
 *       {@code Retry-After} when the provider sends one (capped, see below).</li>
 * </ul>
 *
 * <p>Jitter matters more than it looks: without it, a batch of applications
 * scored at the same moment retries in lock-step and hits the overloaded
 * endpoint as one wave, which is how a temporary 503 becomes a permanent one.</p>
 */
public final class RetryPolicy {

    private static final Logger log = LoggerFactory.getLogger(RetryPolicy.class);

    /** Attempts in total, including the first one. Three retries means four attempts. */
    public static final int MAX_ATTEMPTS = 4;

    /** Retries after the first call. */
    public static final int MAX_RETRIES = MAX_ATTEMPTS - 1;

    /** Wait before the first retry; doubles each time. */
    public static final long BASE_DELAY_MS = 2000L;

    /**
     * Ceiling for a provider-supplied {@code Retry-After}. Longer than the whole
     * backoff schedule on purpose: if the provider names a number it is telling
     * us something we cannot derive ourselves - but 15 s is as long as a user
     * will wait for a score that also has a deterministic fallback.
     */
    public static final long MAX_RETRY_AFTER_MS = 15_000L;

    /** Jitter as a fraction of the step (0-25%), so retries spread out a little. */
    private static final double JITTER_FRACTION = 0.25;

    private RetryPolicy() {
    }

    /** 429, 500, 503. Everything else - including 2xx - is not retryable. */
    public static boolean isRetryableStatus(int status) {
        return status == 429 || status == 500 || status == 503;
    }

    /**
     * A read/connect timeout is transient; a cancelled request or a bad URI is
     * not. Matching on the class name keeps this independent of which HTTP
     * client threw it (java.net.http uses HttpTimeoutException,
     * HttpConnectTimeoutException, ConnectException), falling back to the
     * message for a dropped socket, which arrives as a bare IOException.
     */
    public static boolean isRetryableException(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String name = t.getClass().getSimpleName();
            if (name.contains("Timeout") || name.contains("Connect")) {
                return true;
            }
            // java.net.http reports a dropped socket as a plain IOException, so
            // the class name says nothing; the message is the only signal there.
            String msg = t.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("connection reset") || lower.contains("connection closed")
                        || lower.contains("connection refused") || lower.contains("broken pipe")) {
                    return true;
                }
            }
            if (t == t.getCause()) {
                break;
            }
        }
        return false;
    }

    /**
     * Delay before the given retry (1 = first retry), jittered upward only, so
     * the schedule is a floor rather than a target: 2.0-2.5 s, 4.0-5.0 s,
     * 8.0-10.0 s.
     */
    public static long backoffMillis(int retry) {
        return backoffMillis(retry, ThreadLocalRandom.current().nextDouble());
    }

    /** The un-jittered step: 2 s, 4 s, 8 s for retries 1, 2, 3. */
    public static long baseDelayMillis(int retry) {
        return BASE_DELAY_MS << Math.min(Math.max(1, retry) - 1, 10);
    }

    /**
     * Jittered backoff with an explicit draw in [0,1). Split out so the schedule
     * can be asserted exactly: a zero draw must reproduce the un-jittered step.
     */
    static long backoffMillis(int retry, double jitterDraw) {
        long base = baseDelayMillis(retry);
        double draw = jitterDraw < 0.0 ? 0.0 : Math.min(jitterDraw, 1.0);
        return base + (long) (base * JITTER_FRACTION * draw);
    }

    /**
     * The delay to actually sleep: {@code Retry-After} when the provider sent a
     * usable one (capped at {@link #MAX_RETRY_AFTER_MS}), otherwise the backoff.
     *
     * @param retryAfter seconds from the header, or negative when absent/unparseable
     */
    public static long delayMillis(int retry, long retryAfterSeconds) {
        return delayMillis(retry, retryAfterSeconds, ThreadLocalRandom.current().nextDouble());
    }

    /** As above with an explicit jitter draw, for exact tests. */
    static long delayMillis(int retry, long retryAfterSeconds, double jitterDraw) {
        if (retryAfterSeconds >= 0) {
            // Seconds -> ms, clamped BEFORE multiplying so a nonsense header
            // cannot overflow into a negative wait.
            long seconds = Math.min(retryAfterSeconds, MAX_RETRY_AFTER_MS / 1000L);
            return seconds * 1000L;
        }
        return backoffMillis(retry, jitterDraw);
    }

    /** {@code Retry-After} in seconds, or -1 when the header is absent or not a number. */
    public static long parseRetryAfter(String header) {
        if (header == null || header.isBlank()) {
            return -1L;
        }
        String value = header.trim();
        // The spec also allows an HTTP date; we only take the delta-seconds form,
        // because that is the only one Gemini and Groq actually send.
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return -1L;
            }
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /**
     * Where the wall is. A provider's retry loop consults this before each
     * attempt and before each wait, so a user-facing call cannot overshoot its
     * deadline no matter how many retries the schedule would normally allow.
     *
     * <p>{@link #unlimited()} keeps the old behaviour exactly, for background
     * and calibration work where nobody is watching a spinner.</p>
     */
    public interface Budget {

        /** Milliseconds left, never negative. Long.MAX_VALUE when unlimited. */
        long remainingMillis();

        /** True when an attempt of this length still fits inside what is left. */
        boolean allowsAttempt(long attemptMillis);

        /** True when waiting and then attempting both fit. */
        default boolean allows(long waitMillis, long attemptMillis) {
            return remainingMillis() >= Math.max(0L, waitMillis) + Math.max(0L, attemptMillis);
        }

        /** The timeout to give one attempt: the normal one, cut to what is left. */
        default int attemptTimeoutSeconds(int normalSeconds, int floorSeconds) {
            if (remainingMillis() == Long.MAX_VALUE) {
                return Math.max(1, normalSeconds);
            }
            long left = (remainingMillis() + 999L) / 1000L;
            if (left <= 0) {
                return Math.max(1, floorSeconds);
            }
            return (int) Math.max(Math.max(1, floorSeconds), Math.min(normalSeconds, left));
        }

        /** No deadline; every question answers yes. */
        static Budget unlimited() {
            return UNLIMITED;
        }

        Budget UNLIMITED = new Budget() {
            @Override
            public long remainingMillis() {
                return Long.MAX_VALUE;
            }

            @Override
            public boolean allowsAttempt(long attemptMillis) {
                return true;
            }

            @Override
            public boolean allows(long waitMillis, long attemptMillis) {
                return true;
            }
        };
    }

    /** Sleep hook. Tests run the schedule through here instead of waiting. */
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** Real sleeping. */
    public static final Sleeper REAL_SLEEPER = millis -> {
        if (millis > 0) {
            Thread.sleep(millis);
        }
    };

    /**
     * One line per backed-off failure. Deliberately at WARN with the wait:
     * a stream of these is the signal that the provider is overloaded, and
     * without the wait in the log nobody can tell retrying from hanging.
     */
    public static void logRetry(Logger target, String provider, String what, int attempt, long delayMs,
                               String why) {
        target.warn("{}: {} failed ({}), retry {}/{} in {} ms",
                provider, what, why, attempt, MAX_ATTEMPTS - 1, delayMs);
    }

    /** Same, against this class's logger - used by tests to prove it never throws. */
    static void logRetry(String provider, String what, int attempt, long delayMs, String why) {
        logRetry(log, provider, what, attempt, delayMs, why);
    }
}
