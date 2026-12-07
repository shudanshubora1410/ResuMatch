package com.resumatch.ai;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Why the last upstream call failed, in words a person can act on.
 *
 * <p>A real calibration run reported 8 of 20 cases as "embed-failed", which told
 * nobody anything: it could have been a rate limit, a bad key, a network drop or
 * a timeout, and each has a different fix. Providers used to return
 * {@code Optional.empty()} and log, so the reason existed only in the log.</p>
 *
 * <p>Providers now report here whenever they give up. The information is
 * best-effort by design — a miss only costs a less specific message, never a
 * wrong score — so nothing in the scoring path depends on it.</p>
 */
@Component
public class AiFailureRecorder {

    /** One recorded failure. {@code status} is 0 when no HTTP response was seen. */
    public record Failure(String reason, int status, Instant at) {
    }

    private final Map<String, Failure> byOperation = new ConcurrentHashMap<>();

    public static String chatKey() {
        return "chat";
    }

    public static String embedKey() {
        return "embed";
    }

    /** Record a failure. Never throws. */
    public void record(String operation, String reason, int status) {
        if (operation == null) {
            return;
        }
        String safeReason = reason == null || reason.isBlank() ? "unknown error" : reason;
        byOperation.put(operation, new Failure(safeReason, status, Instant.now()));
    }

    /** The last failure for an operation, or null. */
    public Failure last(String operation) {
        return operation == null ? null : byOperation.get(operation);
    }

    /** "HTTP 429 (embed)" style summary, or the bare reason when no status was seen. */
    public String describe(String operation) {
        Failure f = last(operation);
        if (f == null) {
            return null;
        }
        String label = embedKey().equals(operation) ? "embed" : "chat";
        if (f.status() > 0) {
            // Providers format their own reason as "HTTP <status>: <detail>";
            // strip the prefix so the status is not repeated.
            String detail = f.reason() == null ? "" : f.reason();
            String httpPrefix = "HTTP " + f.status();
            if (detail.startsWith(httpPrefix)) {
                detail = detail.substring(httpPrefix.length()).replaceFirst("^\\s*:?\\s*", "");
            }
            return "HTTP " + f.status() + " (" + label + ")"
                    + (detail.isBlank() ? "" : ": " + detail);
        }
        return f.reason() + " (" + label + ")";
    }

    /** Clear before a batch so a cached old failure is never reported as new. */
    public void clear(String operation) {
        if (operation != null) {
            byOperation.remove(operation);
        }
    }

    /** HTTP status carried by a reason string produced by {@link #http(int, String)}, else 0. */
    public static int statusOf(String reason) {
        if (reason == null) {
            return 0;
        }
        String lower = reason.toLowerCase(Locale.ROOT);
        int at = lower.indexOf("http ");
        if (at < 0) {
            return 0;
        }
        int i = at + 5;
        int start = i;
        while (i < lower.length() && Character.isDigit(lower.charAt(i))) {
            i++;
        }
        if (i == start) {
            return 0;
        }
        try {
            return Integer.parseInt(lower.substring(start, i));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Canonical reason string for an HTTP failure; parseable by {@link #statusOf(String)}. */
    public static String http(int status, String detail) {
        String clean = detail == null || detail.isBlank() ? "" : ": " + detail.trim();
        return "HTTP " + status + clean;
    }
}
