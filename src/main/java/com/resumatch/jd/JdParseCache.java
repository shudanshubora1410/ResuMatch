package com.resumatch.jd;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A small bounded cache of parse results, keyed by a hash of the JD text.
 *
 * <p>Pasting the same advert twice should not cost a second AI call - the
 * posting is the same, so the answer is the same. The cache is an LRU with a
 * hard cap so a long-running process cannot grow without limit; the JD text
 * itself is never stored, only its SHA-256 and the parsed result.</p>
 */
public class JdParseCache {

    /** Entries kept before the least recently used is dropped. */
    public static final int DEFAULT_MAX_ENTRIES = 200;

    private final int maxEntries;
    private final Map<String, ParsedJob> entries;

    public JdParseCache() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public JdParseCache(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
        this.entries = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ParsedJob> eldest) {
                return size() > JdParseCache.this.maxEntries;
            }
        };
    }

    public synchronized ParsedJob get(String jdText, String title, String company) {
        ParsedJob hit = entries.get(key(jdText, title, company));
        return hit == null ? null : hit.copy();
    }

    public synchronized void put(String jdText, String title, String company, ParsedJob parsed) {
        entries.put(key(jdText, title, company), parsed.copy());
    }

    public synchronized int size() {
        return entries.size();
    }

    public synchronized void clear() {
        entries.clear();
    }

    /**
     * Hash of the JD text, plus the two fields a human typed. The title and
     * company are part of the key because they can change the parsed title and
     * company even when the body is identical.
     */
    static String key(String jdText, String title, String company) {
        String seed = (jdText == null ? "" : jdText) + "\u0000"
                + (title == null ? "" : title.trim()) + "\u0000"
                + (company == null ? "" : company.trim());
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
