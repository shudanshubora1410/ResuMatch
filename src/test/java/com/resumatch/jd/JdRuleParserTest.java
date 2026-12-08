package com.resumatch.jd;

import com.resumatch.ats.AliasIndex;
import com.resumatch.skills.AliasIndexService;
import com.resumatch.skills.SkillAliasEntity;
import com.resumatch.skills.SkillAliasRepository;
import com.resumatch.skills.SkillEntity;
import com.resumatch.skills.SkillRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The rule parser on its own: skills, synonyms, required-vs-bonus cues, years,
 * education, and the inputs a human can actually paste by accident.
 *
 * <p>Uses the real {@link AliasIndex} loaded from the same skill rows the seed
 * writes, so a synonym that works here works in the app - there is one
 * dictionary, and these tests exercise it rather than a stand-in.</p>
 */
class JdRuleParserTest {

    private JdRuleParser parser;

    @BeforeEach
    void setUp() {
        parser = new JdRuleParser(aliasService());
    }

    /** The dictionary rows the app seeds, loaded into a real index. */
    static AliasIndexService aliasService() {
        record Seed(String canonical, String... aliases) {
        }
        List<Seed> seeds = List.of(
                new Seed("Java", "java", "core java"),
                new Seed("Spring Boot", "spring boot", "springboot", "spring"),
                new Seed("JavaScript", "javascript", "js", "es6"),
                new Seed("Python", "python"),
                new Seed("Docker", "docker", "containers"),
                new Seed("Kubernetes", "kubernetes", "k8s"),
                new Seed("MySQL", "mysql", "my sql"),
                new Seed("PostgreSQL", "postgresql", "postgres", "psql"),
                new Seed("AWS", "aws", "amazon web services"),
                new Seed("React", "react", "reactjs", "react.js"),
                new Seed("C#", "c#", "csharp", "c sharp"),
                new Seed("C++", "c++", "cpp"),
                new Seed("Unity", "unity", "unity3d"),
                new Seed("Baking", "baking", "bakery", "pastry"),
                new Seed("Customer Service", "customer service"));

        List<SkillEntity> skills = new ArrayList<>();
        List<SkillAliasEntity> aliases = new ArrayList<>();
        long id = 1;
        for (Seed s : seeds) {
            SkillEntity e = new SkillEntity();
            e.id = id;
            e.canonicalName = s.canonical();
            skills.add(e);
            for (String a : s.aliases()) {
                SkillAliasEntity al = new SkillAliasEntity();
                al.skillId = id;
                al.aliasText = a;
                aliases.add(al);
            }
            id++;
        }
        SkillRepository skillRepo = mock(SkillRepository.class);
        SkillAliasRepository aliasRepo = mock(SkillAliasRepository.class);
        when(skillRepo.findAll()).thenReturn(skills);
        when(aliasRepo.findAll()).thenReturn(aliases);
        AliasIndexService svc = new AliasIndexService(skillRepo, aliasRepo);
        svc.init();
        return svc;
    }

    // ----------------------------------------------------------------- skills

    @Test
    void findsSkillsAndResolvesSynonymsToTheCanonicalName() {
        ParsedJob p = parser.parse(
                "We need someone who knows JS, k8s and postgres for our platform team. "
                        + "You will write JavaScript every day.", "Engineer", "Acme");

        assertTrue(p.requiredSkills.contains("JavaScript"), "JS must resolve to JavaScript: " + p.requiredSkills);
        assertTrue(p.requiredSkills.contains("Kubernetes"), "k8s must resolve: " + p.requiredSkills);
        assertTrue(p.requiredSkills.contains("PostgreSQL"), "postgres must resolve: " + p.requiredSkills);
        assertEquals(1, p.requiredSkills.stream().filter("JavaScript"::equals).count(),
                "the same skill mentioned twice appears once");
    }

    @Test
    void aSkillThatIsNotInTheTextIsNeverReported() {
        ParsedJob p = parser.parse("We are hiring a baker to join our small neighbourhood bakery.",
                null, null);
        assertFalse(p.requiredSkills.contains("Kubernetes"));
        assertFalse(p.requiredSkills.contains("Java"));
        assertTrue(p.requiredSkills.contains("Baking"), p.requiredSkills.toString());
    }

    @Test
    void javascriptIsNotReportedAsJava() {
        // The same regression the ATS guards: substring matching would see
        // "java" inside "javascript" and score the wrong skill.
        ParsedJob p = parser.parse("Requirements: strong JavaScript and React experience.", null, null);
        assertFalse(p.requiredSkills.contains("Java"),
                "JavaScript must not drag Java in: " + p.requiredSkills);
        assertTrue(p.requiredSkills.contains("JavaScript"));
        assertTrue(p.requiredSkills.contains("React"));
    }

    // ---------------------------------------------------------- required/bonus

    @Test
    void aBonusCueMakesASkillBonus() {
        ParsedJob p = parser.parse(
                "Requirements: Java and Spring Boot. Nice to have: Docker and Kubernetes.",
                null, null);
        assertTrue(p.requiredSkills.contains("Java"), p.toString());
        assertTrue(p.requiredSkills.contains("Spring Boot"), p.toString());
        assertTrue(p.bonusSkills.contains("Docker"), p.toString());
        assertTrue(p.bonusSkills.contains("Kubernetes"), p.toString());
    }

    @Test
    void aBonusHeadingMakesEverythingUnderItBonus() {
        ParsedJob p = parser.parse("""
                Requirements
                - Java
                - Spring Boot
                - MySQL

                Nice to have
                - Docker
                - AWS
                """, null, null);
        assertTrue(p.requiredSkills.containsAll(List.of("Java", "Spring Boot", "MySQL")), p.toString());
        assertTrue(p.bonusSkills.containsAll(List.of("Docker", "AWS")), p.toString());
    }

    @Test
    void aSkillWithNoCueDefaultsToRequired() {
        ParsedJob p = parser.parse(
                "You will work with Python and React on a small product team in a friendly office.",
                null, null);
        assertTrue(p.requiredSkills.contains("Python"), p.toString());
        assertTrue(p.requiredSkills.contains("React"), p.toString());
        assertTrue(p.bonusSkills.isEmpty(), "no cue means required: " + p.toString());
    }

    @Test
    void aBonusCueOnOneSentenceDoesNotLeakToTheNext() {
        ParsedJob p = parser.parse(
                "Docker is nice to have. Java is required.", null, null);
        assertTrue(p.bonusSkills.contains("Docker"), p.toString());
        assertTrue(p.requiredSkills.contains("Java"), p.toString());
    }

    @Test
    void aSkillListedBothWaysIsRequired() {
        // Stricter reading: if any mention calls it required, it is required.
        ParsedJob p = parser.parse(
                "Nice to have: Docker.\nRequirements: Docker and Java.", null, null);
        assertTrue(p.requiredSkills.contains("Docker"), p.toString());
        assertFalse(p.bonusSkills.contains("Docker"), p.toString());
    }

    // ------------------------------------------------------------------ years

    @Test
    void parsesAPlussedMinimum() {
        assertEquals(3, parser.parse("Requirements: Java. 3+ years of backend experience.", null, null)
                .minYearsExperience);
    }

    @Test
    void parsesARangeAsItsLowerBound() {
        assertEquals(2, parser.parse("We ask for 2-4 years of relevant experience.", null, null)
                .minYearsExperience);
    }

    @Test
    void parsesMinimumWording() {
        assertEquals(5, parser.parse("A minimum of 5 years building production systems.", null, null)
                .minYearsExperience);
    }

    @Test
    void saysZeroForEntryLevelWording() {
        assertEquals(0, parser.parse("This is an entry level role; freshers are welcome.", null, null)
                .minYearsExperience);
        assertEquals(0, parser.parse("Paid internship, 0-1 years experience.", null, null)
                .minYearsExperience);
    }

    @Test
    void leavesYearsNullWhenTheTextDoesNotSay() {
        assertNull(parser.parse("We are hiring a Java developer for our team.", null, null)
                .minYearsExperience);
    }

    // -------------------------------------------------------------- education

    @Test
    void detectsBachelorAndMaster() {
        assertEquals("bachelor",
                parser.parse("Requirements: Java. B.Tech or equivalent degree required.", null, null)
                        .educationLevel);
        assertEquals("master",
                parser.parse("Requirements: Java. M.Tech or MBA preferred.", null, null).educationLevel);
        assertNull(parser.parse("Requirements: Java or Python. Apply within.", null, null).educationLevel);
    }

    // ------------------------------------------------------------- bad input

    @Test
    void emptyTextReturnsAnEmptyParseWithAWarningNotAnException() {
        ParsedJob p = parser.parse("", null, null);
        assertTrue(p.requiredSkills.isEmpty());
        assertTrue(p.bonusSkills.isEmpty());
        assertFalse(p.warnings.isEmpty());
        assertEquals("rules", p.parseMethod);
    }

    @Test
    void garbageTextIsHarmless() {
        ParsedJob p = parser.parse("\u0000\u0001!!! ??? %%%% \n\n\t\t 12345 " + "xyz ".repeat(200),
                null, null);
        assertNotNull(p);
        assertEquals("rules", p.parseMethod);
        assertTrue(p.requiredSkills.size() <= ParsedJob.MAX_REQUIRED);
    }

    @Test
    void nullTitleAndCompanySurvive() {
        ParsedJob p = parser.parse("Requirements: Java and Spring Boot for a backend role.", null, null);
        assertNull(p.title);
        assertNull(p.company);
    }

    @Test
    void typedTitleAndCompanyAreKept() {
        ParsedJob p = parser.parse("Requirements: Java and Spring Boot.", "  Backend Engineer ", " Acme ");
        assertEquals("Backend Engineer", p.title);
        assertEquals("Acme", p.company);
    }

    // ------------------------------------------------------------------ caps

    @Test
    void skillListsAreCapped() {
        ParsedJob p = new ParsedJob();
        for (int i = 0; i < 40; i++) {
            p.requiredSkills.add("Skill" + i);
            p.bonusSkills.add("Bonus" + i);
        }
        p.sanitise();
        assertEquals(ParsedJob.MAX_REQUIRED, p.requiredSkills.size());
        assertEquals(ParsedJob.MAX_BONUS, p.bonusSkills.size());
    }

    @Test
    void impossibleYearsAreDroppedWithAWarning() {
        ParsedJob p = new ParsedJob();
        p.minYearsExperience = 99;
        p.sanitise();
        assertNull(p.minYearsExperience);
        assertFalse(p.warnings.isEmpty());
    }
}
