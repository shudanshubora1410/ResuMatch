package com.resumatch.semantic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TextChunkerTest {

    @Test
    void emptyOrBlankTextYieldsNoChunks() {
        assertTrue(TextChunker.chunk(null).isEmpty());
        assertTrue(TextChunker.chunk("").isEmpty());
        assertTrue(TextChunker.chunk("   \n\t ").isEmpty());
    }

    @Test
    void shortTextStaysOneChunk() {
        List<String> chunks = TextChunker.chunk("Backend developer with Java and Spring Boot experience.");
        assertEquals(1, chunks.size());
        assertEquals("Backend developer with Java and Spring Boot experience.", chunks.get(0));
    }

    @Test
    void noChunkExceedsMaxSize() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            sb.append("Built a distributed service number ").append(i).append(" handling traffic. ");
        }
        List<String> chunks = TextChunker.chunk(sb.toString());
        assertFalse(chunks.isEmpty());
        for (String c : chunks) {
            assertTrue(c.length() <= TextChunker.MAX_CHARS, "chunk too long: " + c.length());
        }
    }

    @Test
    void chunksPreferSentenceBoundaries() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append("Sentence number ").append(i).append(" is exactly about databases and queues. ");
        }
        List<String> chunks = TextChunker.chunk(sb.toString());
        assertTrue(chunks.size() > 1);
        for (String c : chunks) {
            // Cut on ". " (kept '.') or end-of-text - never mid-word.
            assertTrue(c.endsWith(".") || c.equals(chunks.get(chunks.size() - 1)),
                    "chunk should end on a sentence boundary: ..." + c.substring(Math.max(0, c.length() - 30)));
        }
    }

    @Test
    void tinyTrailingPieceIsMergedNotEmittedAlone() {
        String longSentence = "A".repeat(TextChunker.MAX_CHARS - 10) + ". Ok";
        List<String> chunks = TextChunker.chunk(longSentence);
        assertEquals(1, chunks.size(), "the 2-char tail must be merged, not a chunk of its own");
    }

    @Test
    void neverMoreThanMaxChunks() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            sb.append("Line ").append(i).append(" about something technical and fairly long to fill space. ");
        }
        List<String> chunks = TextChunker.chunk(sb.toString());
        assertEquals(TextChunker.MAX_CHUNKS, chunks.size());
    }

    @Test
    void keepsTheBeginningOfTheResume() {
        String head = "HEAD-MARKER Backend engineer. ";
        StringBuilder sb = new StringBuilder(head);
        for (int i = 0; i < 5000; i++) {
            sb.append("Filler line ").append(i).append(" with plenty of words to push past the chunk cap. ");
        }
        List<String> chunks = TextChunker.chunk(sb.toString());
        assertTrue(chunks.get(0).startsWith("HEAD-MARKER"));
    }

    @Test
    void windowsCoverTheWholeText() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            sb.append("Chunk-window line ").append(i).append(" with enough characters to matter. ");
        }
        List<String> chunks = TextChunker.chunk(sb.toString());
        // No characters silently dropped: concatenation length is close to input
        // (we only remove duplicated whitespace at the seams).
        int total = chunks.stream().mapToInt(String::length).sum();
        assertTrue(total >= sb.length() * 0.95, "lost too much text: " + total + " vs " + sb.length());
    }
}
