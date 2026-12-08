package com.resumatch.ai;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The retry policy is pure arithmetic and classification, so it can be pinned
 * exactly - no sleeps, no server, no clock.
 */
class RetryPolicyTest {

    // ------------------------------------------------------------ what to retry

    @Test
    void transientStatusesAreRetryable() {
        assertTrue(RetryPolicy.isRetryableStatus(429), "rate limit is transient");
        assertTrue(RetryPolicy.isRetryableStatus(500), "upstream fault is transient");
        assertTrue(RetryPolicy.isRetryableStatus(503), "the status a real Gemini run returned");
    }

    @Test
    void clientMistakesAreNeverRetryable() {
        assertFalse(RetryPolicy.isRetryableStatus(400), "a bad request stays bad");
        assertFalse(RetryPolicy.isRetryableStatus(401), "a bad key stays bad");
        assertFalse(RetryPolicy.isRetryableStatus(403), "retrying a 403 only burns quota");
        assertFalse(RetryPolicy.isRetryableStatus(404));
        assertFalse(RetryPolicy.isRetryableStatus(200));
        assertFalse(RetryPolicy.isRetryableStatus(0));
    }

    @Test
    void timeoutAndConnectFailuresAreRetryableButApplicationBugsAreNot() {
        assertTrue(RetryPolicy.isRetryableException(new SocketTimeoutException("read timed out")));
        assertTrue(RetryPolicy.isRetryableException(new HttpTimeoutException("request timed out")));
        assertTrue(RetryPolicy.isRetryableException(new HttpConnectTimeoutException("connect timed out")));
        assertTrue(RetryPolicy.isRetryableException(new ConnectException("connection refused")));
        assertTrue(RetryPolicy.isRetryableException(new IOException("connection reset by peer")));

        assertFalse(RetryPolicy.isRetryableException(new IllegalArgumentException("bad body")),
                "a bug in our own code must fail immediately, not four times");
        assertFalse(RetryPolicy.isRetryableException(new IllegalStateException("boom")));
        assertFalse(RetryPolicy.isRetryableException(new NullPointerException()));
        assertFalse(RetryPolicy.isRetryableException(null));
    }

    // ------------------------------------------------------------ backoff maths

    @Test
    void backoffDoublesFromTwoSeconds() {
        assertEquals(2_000L, RetryPolicy.baseDelayMillis(1), "first retry waits 2 s");
        assertEquals(4_000L, RetryPolicy.baseDelayMillis(2), "second retry waits 4 s");
        assertEquals(8_000L, RetryPolicy.baseDelayMillis(3), "third retry waits 8 s");
    }

    @Test
    void zeroJitterDrawReproducesTheExactSchedule() {
        assertEquals(2_000L, RetryPolicy.backoffMillis(1, 0.0));
        assertEquals(4_000L, RetryPolicy.backoffMillis(2, 0.0));
        assertEquals(8_000L, RetryPolicy.backoffMillis(3, 0.0));
        assertEquals(2_500L, RetryPolicy.backoffMillis(1, 1.0), "a full draw adds the whole 25%");
    }

    @Test
    void jitterStaysWithinAQuarterOfTheStepAndNeverShortensBelowTheStep() {
        // 0-25% ADDED, so a retry never comes back faster than the schedule says
        // (which would defeat the point) but a fleet of clients does not sync up.
        for (int retry = 1; retry <= 3; retry++) {
            long base = RetryPolicy.baseDelayMillis(retry);
            for (int i = 0; i < 200; i++) {
                long wait = RetryPolicy.delayMillis(retry, -1L);
                assertTrue(wait >= base, "wait " + wait + " must not undercut the " + base + " ms step");
                assertTrue(wait <= base + base / 4, "wait " + wait + " exceeds base + 25%");
            }
        }
    }

    @Test
    void retryAfterIsHonouredWhenItIsReasonable() {
        assertEquals(5_000L, RetryPolicy.delayMillis(1, 5),
                "a provider-supplied Retry-After beats our own schedule");
    }

    @Test
    void retryAfterIsCapped() {
        // Providers occasionally return absurd values; the cap keeps a request
        // from hanging for minutes when the caller has a deadline.
        assertEquals(RetryPolicy.MAX_RETRY_AFTER_MS, RetryPolicy.delayMillis(1, 600));
        assertEquals(RetryPolicy.MAX_RETRY_AFTER_MS, RetryPolicy.delayMillis(1, Long.MAX_VALUE));
    }

    @Test
    void absentOrNegativeRetryAfterFallsBackToTheSchedule() {
        long base = RetryPolicy.baseDelayMillis(2);
        long wait = RetryPolicy.delayMillis(2, -1L);
        assertTrue(wait >= base && wait <= base + base / 4);
        assertEquals(base, RetryPolicy.delayMillis(2, -1L, 0.0),
                "a zero jitter draw reproduces the exact schedule");
    }

    @Test
    void retryAfterOfZeroOrSecondsIsRespected() {
        assertEquals(0L, RetryPolicy.delayMillis(1, 0),
                "Retry-After: 0 means 'now', not 'ignore me'");
        long base = RetryPolicy.baseDelayMillis(1);
        assertTrue(RetryPolicy.delayMillis(1, 0) <= base,
                "and it must not fall back to the longer schedule");
    }

    @Test
    void retryAfterHeaderParsing() {
        assertEquals(7, RetryPolicy.parseRetryAfter("7"));
        assertEquals(0, RetryPolicy.parseRetryAfter(" 0 "));
        assertEquals(-1, RetryPolicy.parseRetryAfter(null), "absent header");
        assertEquals(-1, RetryPolicy.parseRetryAfter(""));
        assertEquals(-1, RetryPolicy.parseRetryAfter("later"),
                "only delta-seconds is understood; HTTP-dates fall back to our schedule");
        // A huge number must not overflow into a negative wait.
        assertTrue(RetryPolicy.parseRetryAfter("999999999999999999999") <= 86_400L,
                "absurd Retry-After is clamped, not wrapped");
    }

    @Test
    void delayIsNeverNegative() {
        for (int retry = 0; retry <= RetryPolicy.MAX_ATTEMPTS; retry++) {
            assertTrue(RetryPolicy.delayMillis(retry, -1L) >= 0L);
        }
        assertTrue(RetryPolicy.delayMillis(-5, -1L) >= 0L, "a nonsense retry index must not throw");
    }

    @Test
    void attemptBudgetIsThreeRetries() {
        assertEquals(4, RetryPolicy.MAX_ATTEMPTS, "first call plus three retries");
        assertEquals(3, RetryPolicy.MAX_RETRIES);
    }

    @Test
    void retryLoggingNamesTheReasonAndTheWait() {
        // A stream of these lines is how an overloaded provider becomes visible;
        // without the wait in the line nobody can tell retrying from hanging.
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RetryPolicy.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertDoesNotThrow(() -> RetryPolicy.logRetry("gemini", "chat", 1, 2000L, "HTTP 503"));
            String line = appender.list.get(0).getFormattedMessage();
            assertTrue(line.contains("HTTP 503"), line);
            assertTrue(line.contains("2000 ms"), line);
            assertDoesNotThrow(() -> RetryPolicy.logRetry("gemini", "embed", 2, 0L, null));
        } finally {
            logger.detachAppender(appender);
        }
    }
}
