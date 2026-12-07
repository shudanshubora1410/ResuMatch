package com.resumatch.semantic;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits resume text into overlapping-free chunks that are small enough to
 * embed reliably and long enough to carry meaning.
 *
 * <p>Rules: prefer a sentence / bullet boundary at or before
 * {@link #MAX_CHARS}; never emit a chunk shorter than {@link #MIN_CHARS}
 * (it is merged into the previous chunk instead); keep at most
 * {@link #MAX_CHUNKS} chunks (the first ones win — resumes put the most
 * relevant material near the top).</p>
 */
public final class TextChunker {

    public static final int MAX_CHARS = 1200;
    public static final int MIN_CHARS = 40;
    public static final int MAX_CHUNKS = 30;

    /** Characters that end a sentence or a bullet line. */
    private static final String BOUNDARIES = ".!?;\n•";

    private TextChunker() {
    }

    public static List<String> chunk(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String normalised = text.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[ \t]+", " ")
                .trim();

        List<String> chunks = new ArrayList<>();
        int pos = 0;
        int len = normalised.length();
        while (pos < len && chunks.size() < MAX_CHUNKS) {
            int hardEnd = Math.min(len, pos + MAX_CHARS);
            int end = hardEnd;
            if (hardEnd < len) {
                // Look back for a sentence/bullet boundary, but never cut more
                // than 1/3 of the window away just to find one.
                int floor = pos + (MAX_CHARS * 2 / 3);
                int boundary = -1;
                for (int i = hardEnd - 1; i >= floor; i--) {
                    if (BOUNDARIES.indexOf(normalised.charAt(i)) >= 0) {
                        boundary = i + 1;
                        break;
                    }
                }
                if (boundary > pos) {
                    end = boundary;
                }
            }
            String piece = normalised.substring(pos, end).trim();
            pos = end;
            if (piece.isEmpty()) {
                continue;
            }
            if (piece.length() < MIN_CHARS && !chunks.isEmpty()) {
                // Too short to stand alone: glue it onto the previous chunk
                // (bounded by MAX_CHARS so we never build a monster chunk).
                String previous = chunks.get(chunks.size() - 1);
                String merged = previous + " " + piece;
                chunks.set(chunks.size() - 1, merged.length() <= MAX_CHARS ? merged : previous);
                if (merged.length() > MAX_CHARS) {
                    chunks.add(piece); // fall back to keeping it as its own chunk
                }
            } else {
                chunks.add(piece);
            }
        }
        return chunks;
    }
}
