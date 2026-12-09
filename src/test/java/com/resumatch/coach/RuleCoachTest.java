package com.resumatch.coach;

import com.resumatch.jd.ParsedJob;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every check the rule coach makes, asserted twice: once on a resume that should
 * trip it, once on a resume that should not. A one-sided test only proves the
 * coach can complain; the pair proves it can stay quiet.
 */
class RuleCoachTest {

    private static RuleCoach coach() {
        return RuleCoach.withoutDictionary();
    }

    // ----------------------------------------------------------- test fixtures

    private static final String GOOD_RESUME = """
            Priya Sharma
            Backend Developer
            Email: priya@demo.com
            Phone: +91 90000 00001

            SUMMARY
            Final year B.Tech student with strong Java fundamentals and hands-on Spring Boot experience.

            SKILLS
            Java, Spring Boot, MySQL, REST API, Git, Linux, Maven, JUnit, JavaScript, React, Docker, Kubernetes, AWS

            EXPERIENCE
            Backend Intern, AcmeSoft - June 2024 to December 2024
            Built 3 Spring Boot microservices that cut checkout time by 40%.
            Wrote 120 integration tests, raising coverage from 61% to 84%.

            Software Engineer Intern, BetaLabs - January 2025 to June 2025
            Developed 2 Kafka event pipelines processing 50,000 events a day.
            Cut release time from 25 minutes to 8 by tuning the Gradle build.

            PROJECTS
            Online Bookstore, built over 4 months with a team of 3. Full-stack Spring Boot and MySQL app with REST APIs and JWT auth used by 400 students.
            Delivered the payments module in 3 weeks, with 40 hours of load testing and a written handover for the next team before release.

            EDUCATION
            B.Tech in Computer Science, IIT, 2022-2026
            """;

    /** Same resume, with the sections and contact details stripped out. */
    private static String without(String section) {
        String[] parts = GOOD_RESUME.split("\\n(?=[A-Z ]+\\n)");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (!p.startsWith(section)) {
                sb.append(p).append('\n');
            }
        }
        return sb.toString();
    }

    private static boolean hasFix(CoachResult r, String section, String keyword) {
        return r.fixes.stream().anyMatch(f -> f.section.equals(section)
                && f.issue.toLowerCase().contains(keyword.toLowerCase()));
    }

    private static CoachResult run(String text) {
        return coach().coach(RuleCoach.Input.of(text));
    }

    // ------------------------------------------------------------ missing sections

    @Test
    void aMissingSkillsSectionIsFlagged() {
        CoachResult r = run("Priya Sharma\nEmail: priya@demo.com\nPhone: 9000000001\n\n"
                + "EXPERIENCE\nBuilt 3 services that cut latency by 40%.\n\nEDUCATION\nB.Tech 2026\n");
        assertTrue(hasFix(r, "Skills", "no Skills section"), "should name the missing section");
    }

    @Test
    void aPresentSkillsSectionIsNotFlagged() {
        CoachResult r = run(GOOD_RESUME);
        assertFalse(hasFix(r, "Skills", "no Skills section"));
    }

    @Test
    void aResumeWithNeitherExperienceNorProjectsIsFlagged() {
        CoachResult r = run("Priya Sharma\nEmail: priya@demo.com\nPhone: 9000000001\n\n"
                + "SKILLS\nJava, Docker\n\nEDUCATION\nB.Tech 2026\n");
        assertTrue(hasFix(r, "Experience", "no Experience section and no Projects"));
    }

    @Test
    void projectsAloneCountAsExperience() {
        String text = "Priya Sharma\nEmail: priya@demo.com\nPhone: 9000000001\n\n"
                + "SKILLS\nJava, Docker\n\nPROJECTS\nBuilt a booking app used by 200 people.\n\n"
                + "EDUCATION\nB.Tech 2026\n";
        CoachResult r = run(text);
        assertFalse(hasFix(r, "Experience", "no Experience section and no Projects"));
    }

    @Test
    void aMissingEducationSectionIsFlagged() {
        CoachResult r = run("Priya Sharma\nEmail: priya@demo.com\nPhone: 9000000001\n\n"
                + "SKILLS\nJava, Docker\n\nEXPERIENCE\nBuilt 3 services in 6 months.\n");
        assertTrue(hasFix(r, "Education", "no Education section"));
    }

    @Test
    void aPresentEducationSectionIsNotFlagged() {
        assertFalse(hasFix(run(GOOD_RESUME), "Education", "no Education section"));
    }

    // ------------------------------------------------------------ contact details

    @Test
    void aMissingEmailIsFlagged() {
        String text = GOOD_RESUME.replace("Email: priya@demo.com\n", "");
        assertTrue(hasFix(run(text), "Format", "No email address"));
    }

    @Test
    void aPresentEmailIsNotFlagged() {
        assertFalse(hasFix(run(GOOD_RESUME), "Format", "No email address"));
    }

    @Test
    void aMissingPhoneIsFlagged() {
        String text = GOOD_RESUME.replace("Phone: +91 90000 00001\n", "");
        assertTrue(hasFix(run(text), "Format", "No phone number"));
    }

    @Test
    void aPresentPhoneIsNotFlagged() {
        assertFalse(hasFix(run(GOOD_RESUME), "Format", "No phone number"));
    }

    // ------------------------------------------------------------------ bullets

    @Test
    void bulletsWithNoNumbersAreFlagged() {
        // Its own fixture rather than a patch on GOOD_RESUME: the claim is
        // "experience and project bullets that contain no number", and a
        // dedicated resume makes that claim checkable by eye.
        String text = """
                Priya Sharma
                Email: priya@demo.com
                Phone: +91 90000 00001

                SUMMARY
                Final year student who enjoys backend work and building small tools.

                SKILLS
                Java, Spring Boot, MySQL, Git, Docker

                EXPERIENCE
                Backend Intern, AcmeSoft
                Worked on the checkout service and the internal admin pages.
                Assisted with code reviews and the weekly release.

                PROJECTS
                Online Bookstore, a Spring Boot app with REST APIs for the course.

                EDUCATION
                B.Tech in Computer Science, IIT, 2022-2026
                """;
        CoachResult r = run(text);
        assertTrue(hasFix(r, "Experience", "no number"));
    }

    @Test
    void numberedBulletsAreNotFlagged() {
        assertFalse(hasFix(run(GOOD_RESUME), "Experience", "no number"));
    }

    @Test
    void weakOpenersAreFlagged() {
        String text = GOOD_RESUME
                .replace("Built 3 Spring Boot microservices that cut checkout time by 40%.",
                        "Responsible for building Spring Boot microservices.")
                .replace("Wrote 120 integration tests, raising coverage from 61% to 84%.",
                        "Worked on integration tests.");
        CoachResult r = run(text);
        assertTrue(hasFix(r, "Experience", "responsible for"));
    }

    @Test
    void strongOpenersAreNotFlagged() {
        String text = GOOD_RESUME.replace(
                "Built 3 Spring Boot microservices that cut checkout time by 40%.",
                "Designed 3 Spring Boot microservices that cut checkout time by 40%.");
        CoachResult r = run(text);
        assertFalse(hasFix(r, "Experience", "responsible for"));
    }

    @Test
    void bulletsLongerThanThirtyWordsAreFlagged() {
        String longBullet = "Built a service that handled requests from many users across "
                + "several regions and also wrote the deployment scripts and the monitoring "
                + "dashboards and the documentation and handled all the on call rotations "
                + "during the quarter.";
        assertTrue(RuleCoach.wordCount(longBullet) > RuleCoach.MAX_BULLET_WORDS,
                "fixture must actually be long");
        String text = GOOD_RESUME.replace(
                "Built 3 Spring Boot microservices that cut checkout time by 40%.", longBullet);
        assertTrue(hasFix(run(text), "Experience", "run past about"));
    }

    @Test
    void ordinaryBulletsAreNotFlagged() {
        assertFalse(hasFix(run(GOOD_RESUME), "Experience", "run past about"));
    }

    // ------------------------------------------------------------------- length

    @Test
    void aResumeUnderAHundredAndFiftyWordsIsFlagged() {
        String text = "Priya Sharma\nEmail: priya@demo.com\nPhone: 9000000001\n\n"
                + "SKILLS\nJava, Docker\n\nEXPERIENCE\nBuilt 3 services in 6 months.\n\n"
                + "EDUCATION\nB.Tech 2026\n";
        assertTrue(RuleCoach.wordCount(text) < RuleCoach.MIN_WORDS);
        assertTrue(hasFix(run(text), "Format", "The resume is short"));
    }

    @Test
    void aNormalLengthResumeIsNotFlaggedAsShort() {
        assertTrue(RuleCoach.wordCount(GOOD_RESUME) >= RuleCoach.MIN_WORDS,
                "fixture must be over the floor");
        assertFalse(hasFix(run(GOOD_RESUME), "Format", "The resume is short"));
    }

    @Test
    void aResumeOverNineHundredWordsIsFlagged() {
        StringBuilder sb = new StringBuilder(GOOD_RESUME);
        for (int i = 0; i < 60; i++) {
            sb.append("Built a small internal tool number ").append(i)
                    .append(" that saved the team time every week.\n");
        }
        String text = sb.toString();
        assertTrue(RuleCoach.wordCount(text) > RuleCoach.MAX_WORDS);
        assertTrue(hasFix(run(text), "Format", "The resume is long"));
    }

    @Test
    void aResumeUnderNineHundredWordsIsNotFlaggedAsLong() {
        assertFalse(hasFix(run(GOOD_RESUME), "Format", "The resume is long"));
    }

    // ------------------------------------------------------------- target skills

    @Test
    void requiredSkillsMissingFromTheResumeBecomeKeywords() {
        ParsedJob job = new ParsedJob();
        job.requiredSkills = List.of("Java", "Terraform", "GraphQL");
        CoachResult r = coach().coach(RuleCoach.Input.of(GOOD_RESUME).target(job, "Backend Engineer"));
        assertEquals(List.of("Terraform", "GraphQL"), r.missingKeywords,
                "Java is in the resume; the other two are not");
        assertEquals(CoachResult.KEYWORD_NOTE,
                r.toMap().get("missingKeywordsNote"), "the safety note must travel with the list");
    }

    @Test
    void aSkillTheResumeShowsIsNotListedAsMissing() {
        ParsedJob job = new ParsedJob();
        job.requiredSkills = List.of("Java", "Spring Boot", "MySQL");
        CoachResult r = coach().coach(RuleCoach.Input.of(GOOD_RESUME).target(job, "Backend Engineer"));
        assertTrue(r.missingKeywords.isEmpty(), "all three are in the resume");
    }

    @Test
    void generalAdviceListsNoKeywords() {
        CoachResult r = run(GOOD_RESUME);
        assertTrue(r.missingKeywords.isEmpty());
        assertNull(r.toMap().get("missingKeywordsNote"));
    }

    // ---------------------------------------------------------------- all together

    @Test
    void aGoodResumeGetsRealPraiseAndFewHighPriorityFixes() {
        CoachResult r = run(GOOD_RESUME);
        assertFalse(r.strengths.isEmpty(), "a good resume must get at least one honest strength");
        assertTrue(r.strengths.size() <= RuleCoach.MAX_STRENGTHS);
        assertTrue(r.fixes.size() <= RuleCoach.MAX_FIXES);
        long high = r.fixes.stream().filter(f -> "high".equals(f.priority)).count();
        assertTrue(high <= 1, "a good resume should not be buried in urgent fixes, got " + high);
    }

    @Test
    void theSummaryIsPlainTextAndMentionsTheLength() {
        CoachResult r = run(GOOD_RESUME);
        assertFalse(r.summary.isBlank());
        assertTrue(r.summary.contains("words"));
        assertFalse(r.summary.contains("{"), "no template leftovers");
    }

    @Test
    void fixesAreOrderedHighThenMediumThenLow() {
        CoachResult r = run("Priya\nno contact details at all\nSKILLS\nJava\n");
        List<String> order = r.fixes.stream().map(f -> f.priority).toList();
        List<String> expected = order.stream().sorted(
                (a, b) -> rank(a) - rank(b)).toList();
        assertEquals(expected, order, "fixes must be grouped by priority");
    }

    private static int rank(String p) {
        return switch (p) {
            case "high" -> 0;
            case "medium" -> 1;
            default -> 2;
        };
    }

    @Test
    void anEmptyResumeStillGetsASafeAnswer() {
        CoachResult r = run("");
        assertNotNull(r.summary);
        assertNotNull(r.fixes);
        assertNotNull(r.rewrites);
        assertEquals(CoachResult.SOURCE_RULES, r.source);
    }

    @Test
    void nullInputDoesNotThrow() {
        CoachResult r = coach().coach(null);
        assertNotNull(r);
        assertEquals(CoachResult.SOURCE_RULES, r.source);
    }

    // ------------------------------------------------------------------ rewrites

    @Test
    void aWeakOpenerIsRewrittenToStartWithTheAction() {
        String text = GOOD_RESUME.replace(
                "Built 3 Spring Boot microservices that cut checkout time by 40%.",
                "Responsible for building the checkout service.");
        CoachResult r = run(text);
        assertFalse(r.rewrites.isEmpty(), "a weak opener should produce a rewrite");
        CoachResult.Rewrite w = r.rewrites.get(0);
        assertTrue(w.original.startsWith("Responsible for"), "original must be the real line");
        assertFalse(w.improved.toLowerCase().startsWith("responsible for"));
        assertTrue(w.improved.startsWith("Built"), "expected 'Built', got: " + w.improved);
    }

    @Test
    void aCleanBulletIsNotRewritten() {
        String text = GOOD_RESUME.replace("Wrote 120 integration tests, raising coverage from "
                + "61% to 84%.", "Designed the schema.");
        CoachResult r = run(text);
        assertTrue(r.rewrites.stream().noneMatch(w -> w.original.equals("Designed the schema.")));
    }

    @Test
    void rewritesNeverAddANumberThatWasNotThere() {
        String text = GOOD_RESUME.replace(
                "Built 3 Spring Boot microservices that cut checkout time by 40%.",
                "Helped with the payments service.");
        CoachResult r = run(text);
        for (CoachResult.Rewrite w : r.rewrites) {
            String improvedNumbers = w.improved.replaceAll("\\D", "");
            String originalNumbers = w.original.replaceAll("\\D", "");
            assertEquals(originalNumbers, improvedNumbers,
                    "rewrite changed the digits: " + w.original + " -> " + w.improved);
        }
    }

    @Test
    void atMostFiveRewrites() {
        StringBuilder sb = new StringBuilder(GOOD_RESUME).append("\nEXPERIENCE\n");
        for (int i = 0; i < 12; i++) {
            sb.append("Worked on project number ").append(i).append(".\n");
        }
        CoachResult r = run(sb.toString());
        assertTrue(r.rewrites.size() <= RuleCoach.MAX_REWRITES);
    }
}
