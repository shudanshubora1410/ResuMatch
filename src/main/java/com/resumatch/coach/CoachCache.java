package com.resumatch.coach;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers recent coaching answers so the same question does not buy the same
 * AI call twice.
 *
 * <p>The key is a SHA-256 of the resume text and the target text together. The
 * texts themselves are never kept - only their hash and the finished advice -
 * which is the same contract the rest of the app follows: the resume is personal
 * data and this cache lives in memory, where a restart erases it.</p>
 *
 * <p>Bounded LRU (access-ordered map, oldest entry evicted at the cap). Coaching
 * answers are a few KB each, so 100 entries is well under a megabyte and enough
 * to cover one person trying the same resume against several jobs.</p>
 */
public class CoachCache {

    /** Entries kept before the least recently used is dropped. */
    public static final int DEFAULT_MAX_ENTRIES = 100;

    private final int maxEntries;
    private final Map<String, CoachResult> entries;

    public CoachCache() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public CoachCache(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CoachResult> eldest) {
                return size() > CoachCache.this.maxEntries;
            }
        };
    }

    /** The cached answer, or null. Returns a copy so a caller cannot mutate the entry. */
    public synchronized CoachResult get(String resumeText, String targetText) {
        CoachResult hit = entries.get(key(resumeText, targetText));
        return hit == null ? null : hit.copy();
    }

    public synchronized void put(String resumeText, String targetText, CoachResult result) {
        if (result == null) {
            return;
        }
        entries.put(key(resumeText, targetText), result.copy());
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized void clear() {
        entries.clear();
    }

    /**
     * Hash of resume + target. The two are separated by a NUL so that
     * ("ab","c") and ("a","bc") cannot collide.
     */
    static String key(String resumeText, String targetText) {
        String seed = (resumeText == null ? "" : resumeText) + "\u0000"
                + (targetText == null ? "" : targetText);
        return sha256(seed);
    }

    static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 is required of every JVM; this cannot happen.
            return Integer.toHexString(s.hashCode());
        }
    }
}
