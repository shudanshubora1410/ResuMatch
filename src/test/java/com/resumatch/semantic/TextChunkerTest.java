package com.resumatch.semantic;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TextChunkerTest {

    /** Shaped like the demo seed resume: identity block, contact lines, sections. */
    private static final String DEMO_RESUME = """
            Priya Sharma
            Backend Developer
            Email: priya@demo.com
            Phone: +91 90000 00001

            SUMMARY
            Final year B.Tech student with strong Java fundamentals and hands-on Spring Boot project experience.

            SKILLS
            Java, Spring Boot, MySQL, REST API, Git, Linux, Maven, JUnit, HTML, CSS, JavaScript, React, Docker, Kubernetes, AWS, MongoDB, Redis, Kafka, Python, Hibernate, Gradle, PostgreSQL, Go, Microservices

            PROJECTS
            Online Bookstore — Built a full-stack Spring Boot + MySQL app with REST APIs and JWT auth.
            URL Shortener — Node.js + Redis service handling 5k req/s.

            EXPERIENCE
            Backend Intern, AcmeSoft — June 2024 to December 2024
            Built Spring Boot microservices, optimized MySQL queries by 40%.

            Software Engineer Intern, BetaLabs — January 2025 to June 2025
            Developed Kafka-based event pipelines; introduced Docker and CI/CD.

            EDUCATION
            B.Tech in Computer Science, IIT, 2022-2026
            """;

    // ------------------------------------------------------------------ basics

    @Test
    void emptyOrBlankTextYieldsNoChunks() {
        assertTrue(TextChunker.chunk(null).isEmpty());
        assertTrue(TextChunker.chunk("").isEmpty());
        assertTrue(TextChunker.chunk("   \n\t ").isEmpty());
    }

    @Test
    void shortTextStaysOneChunk() {
        String text = "Backend developer. Built payment services with Java and Spring Boot for two years.";
        List<String> chunks = TextChunker.chunk(text);
        assertEquals(1, chunks.size());
        assertEquals(text, chunks.get(0));
    }

    @Test
    void noChunkExceedsMaxSizeOrFallsBelowMin() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            sb.append("Built a distributed service number ").append(i).append(" handling traffic. ");
        }
        List<String> chunks = TextChunker.chunk(sb.toString());
        assertFalse(chunks.isEmpty());
        for (String c : chunks) {
            assertTrue(c.length() <= TextChunker.MAX_CHARS, "chunk too long: " + c.length());
            assertTrue(c.length() >= TextChunker.MIN_CHARS, "chunk too short: " + c);
        }
    }

    @Test
    void neverMoreThanMaxChunks() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5000; i++) {
            sb.append("Line ").append(i).append(" about something technical and fairly long to fill space. ");
        }
        assertEquals(TextChunker.MAX_CHUNKS, TextChunker.chunk(sb.toString()).size());
    }

    @Test
    void chunksAreBuiltFromWholeLinesNotCutMidSentence() {
        List<String> chunks = TextChunker.chunk(DEMO_RESUME);
        assertFalse(chunks.isEmpty());
        for (String c : chunks) {
            // Every piece ends at a real line end, so it never stops mid-word.
            assertFalse(c.endsWith(" "), "trailing space in: " + c);
            assertFalse(c.matches("(?s).*\\b[a-zA-Z]{1,3}$"), "looks cut mid-phrase: " + c);
        }
    }

    @Test
    void chunksAreInTheTargetSizeRange() {
        List<String> chunks = TextChunker.chunk(DEMO_RESUME);
        assertTrue(chunks.size() >= 2, "the demo resume should produce several chunks");
        for (String c : chunks) {
            assertTrue(c.length() >= TextChunker.MIN_CHARS, "too short: " + c.length());
            assertTrue(c.length() <= TextChunker.MAX_CHARS, "too long: " + c.length());
        }
    }

    // ---------------------------------------------------------- contact strip

    @Test
    void emailAndPhoneNeverAppearInAnyChunk() {
        List<String> chunks = TextChunker.chunk(DEMO_RESUME);
        for (String c : chunks) {
            assertFalse(c.contains("@"), "email leaked into chunk: " + c);
            assertFalse(c.contains("90000"), "phone leaked into chunk: " + c);
            assertFalse(TextChunker.containsContactInfo(c), "contact info leaked: " + c);
        }
    }

    @Test
    void nameLineIsDroppedFromTheBody() {
        List<String> chunks = TextChunker.chunk(DEMO_RESUME);
        assertFalse(chunks.get(0).startsWith("Priya Sharma"),
                "the identity line must not open the first chunk: " + chunks.get(0));
    }

    @Test
    void irrelevantHeaderBlockNoLongerBecomesItsOwnChunk() {
        // This is the exact shape that produced the Baking false positive: a
        // header-only chunk that every unrelated skill matched.
        String header = "Priya Sharma\nBackend Developer\nEmail: priya@demo.com\n"
                + "Phone: +91 90000 00001\nLinkedIn: linkedin.com/in/priya\n";
        List<String> chunks = TextChunker.chunk(header);
        assertTrue(chunks.isEmpty(), "a contact block on its own must produce no chunks: " + chunks);
    }

    @Test
    void urlAndHandleLinesAreDropped() {
        String text = "Built REST APIs and microservices for payments.\n"
                + "github.com/priyasharma\n@priya_backend\n"
                + "Handled 5k requests per second with Redis and Node.js.";
        List<String> chunks = TextChunker.chunk(text);
        for (String c : chunks) {
            assertFalse(c.contains("github.com"), c);
            assertFalse(c.contains("@priya_backend"), c);
        }
    }

    // -------------------------------------------------------------- sections

    @Test
    void substanceSectionsArePreferredWhenDetected() {
        String text = DEMO_RESUME + "\nHOBBIES\nBaking cakes, decorating pastries, food safety courses.\n";
        List<String> chunks = TextChunker.chunk(text);
        String all = String.join(" ", chunks);
        assertTrue(all.contains("REST"), "experience/projects must survive: " + all);
        assertFalse(all.toLowerCase().contains("baking"),
                "a non-substance section must not be chunked when substance sections exist");
    }

    @Test
    void chunkBodyCanOptOutOfSectionFiltering() {
        String text = DEMO_RESUME + "\nHOBBIES\nBaking cakes and decorating pastries.\n";
        String all = String.join(" ", TextChunker.chunkBody(text, false));
        assertTrue(all.toLowerCase().contains("baking"),
                "calibration needs the whole document, including non-substance sections");
    }

    // --------------------------------------------------------------- snippets

    @Test
    void snippetIsAtMost140CharsAndCutAtAWordBoundary() {
        String longChunk = "Built event-driven pipelines with Kafka and Redis for high throughput systems "
                + "and then continued into a very long sentence that must be truncated cleanly somewhere.";
        String snippet = TextChunker.snippet(longChunk);
        assertTrue(snippet.length() <= TextChunker.SNIPPET_CHARS + 1, "too long: " + snippet.length());
        assertTrue(snippet.endsWith("\u2026"), "truncation must be visible");
        assertFalse(snippet.contains("  "), "double space means a bad cut");
        // No half-word before the ellipsis.
        String body = snippet.substring(0, snippet.length() - 1);
        assertTrue(body.equals(body.trim()));
    }

    @Test
    void snippetNeverContainsContactDetails() {
        String chunk = "Built REST APIs with Spring Boot. Email: priya@demo.com Phone: +91 90000 00001 "
                + "https://github.com/priya";
        String snippet = TextChunker.snippet(chunk);
        assertFalse(snippet.contains("@"), snippet);
        assertFalse(snippet.contains("90000"), snippet);
        assertFalse(snippet.toLowerCase().contains("http"), snippet);
        assertFalse(TextChunker.containsContactInfo(snippet), snippet);
    }

    @Test
    void shortSnippetIsReturnedWhole() {
        assertEquals("Built REST APIs for payments.",
                TextChunker.snippet("Built REST APIs for payments."));
    }

    @Test
    void distinctKeepsFirstOccurrenceOrder() {
        assertEquals(List.of("a", "b"), TextChunker.distinct(List.of("a", "b", "a")));
    }
}
