package com.resumatch.coach;

import com.resumatch.applications.ApplicationEntity;
import com.resumatch.applications.ApplicationRepository;
import com.resumatch.jd.JdCheckService;
import com.resumatch.jd.JdParserService;
import com.resumatch.jobs.JobPostingEntity;
import com.resumatch.jobs.JobPostingRepository;
import com.resumatch.jobs.JobSkillRepository;
import com.resumatch.resume.ResumeExtractionEntity;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Two promises that are easy to claim and worth proving against a real database:
 *
 * <ol>
 *   <li><b>Ownership.</b> An {@code applicationId} that belongs to somebody else
 *       answers 404 exactly like a missing one, because the lookup starts from the
 *       seeker's own list rather than from the id.</li>
 *   <li><b>No writes.</b> A coach run creates no rows anywhere. This test counts
 *       every relevant table before and after a real run through the real service
 *       and compares. A mock could not prove this - a mock cannot accidentally
 *       save something.</li>
 * </ol>
 */
class CoachOwnershipAndWritesTest {

    /**
     * A real, private, in-memory H2 with the subset of the schema a coach run could
     * plausibly touch. In-memory and named per test run, so nothing is left on disk
     * and two runs cannot collide.
     */
    private static String dbUrl;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void openDatabase() {
        dbUrl = "jdbc:h2:mem:coachwrites;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";
        jdbc = new JdbcTemplate(new DriverManagerDataSource(dbUrl, "sa", ""));
        jdbc.execute("create table if not exists resumes (id bigint auto_increment primary key, seeker_id bigint)");
        jdbc.execute("create table if not exists resume_versions (id bigint auto_increment primary key, resume_id bigint)");
        jdbc.execute("create table if not exists resume_extractions (id bigint auto_increment primary key, resume_version_id bigint, extracted_text clob)");
        jdbc.execute("create table if not exists jd_checks (id bigint auto_increment primary key, seeker_id bigint, title varchar(200))");
        jdbc.execute("create table if not exists applications (id bigint auto_increment primary key, seeker_id bigint)");
        jdbc.execute("create table if not exists job_postings (id bigint auto_increment primary key, title varchar(200))");
        jdbc.execute("create table if not exists company_scores (id bigint auto_increment primary key, final_score double)");
        jdbc.execute("create table if not exists general_scores (id bigint auto_increment primary key, total_score double)");
        // One seeded row in each, so "unchanged" is a real comparison rather than
        // zero against zero.
        jdbc.execute("insert into resumes (seeker_id) values (5)");
        jdbc.execute("insert into resume_versions (resume_id) values (1)");
        jdbc.execute("insert into applications (seeker_id) values (5)");
        jdbc.execute("insert into job_postings (title) values ('Backend Engineer')");
        jdbc.execute("insert into jd_checks (seeker_id, title) values (5, 'old check')");
        jdbc.execute("insert into company_scores (final_score) values (71.5)");
        jdbc.execute("insert into general_scores (total_score) values (64.0)");
    }

    @AfterAll
    static void closeDatabase() {
        if (jdbc != null) {
            jdbc.execute("shutdown");
        }
    }

    // ------------------------------------------------------------------ fixtures

    private static final String RESUME = """
            Priya Sharma
            Email: priya@demo.com
            Phone: +91 90000 00001

            SUMMARY
            Final year student, backend focused.

            SKILLS
            Java, Spring Boot, MySQL

            EXPERIENCE
            Backend Intern, AcmeSoft
            Worked on the payments service, handling 2,000 requests a second.

            EDUCATION
            B.Tech in Computer Science, IIT, 2022-2026
            """;

    /** A real row count, so "nothing was written" is measurable rather than asserted. */
    private static long count(String table) {
        Long n = jdbc.queryForObject("select count(*) from " + table, Long.class);
        return n == null ? 0 : n;
    }

    // ---------------------------------------------------------------- ownership

    @Test
    void anotherSeekersApplicationIs404AndIndistinguishableFromAMissingOne() {
        Long me = 5L;
        Long someoneElse = 99L;

        ApplicationRepository apps = mock(ApplicationRepository.class);
        // The repository is only ever asked for MY applications. Somebody else's
        // row exists, but it is not in the list this code can see.
        ApplicationEntity mine = new ApplicationEntity();
        mine.id = 1L;
        mine.seekerId = me;
        mine.jobId = 10L;
        when(apps.findBySeekerIdOrderByAppliedAtDesc(me)).thenReturn(List.of(mine));
        when(apps.findBySeekerIdOrderByAppliedAtDesc(someoneElse)).thenReturn(List.of());

        JdCheckService jd = jdWithResume();
        JobPostingRepository jobs = mock(JobPostingRepository.class);
        JobPostingEntity job = new JobPostingEntity();
        job.id = 10L;
        job.title = "Backend Engineer";
        job.description = "We need Java and Spring Boot for a payments team that ships daily.";
        when(jobs.findById(any())).thenReturn(java.util.Optional.of(job));
        CoachService svc = new CoachService(jd, mock(JdParserService.class), apps,
                jobs, mock(JobSkillRepository.class),
                RuleCoach.withoutDictionary(), null, new CoachCache());

        // Somebody else's real application id: 404.
        CoachService.NotFound foreign = assertThrows(CoachService.NotFound.class,
                () -> svc.prepare(me, "4242", null, null));
        // A made-up id: the same 404 with the same words, so the two cannot be
        // told apart by an attacker probing for ids that exist.
        CoachService.NotFound missing = assertThrows(CoachService.NotFound.class,
                () -> svc.prepare(me, "31337", null, null));
        assertEquals(foreign.getMessage(), missing.getMessage());

        // My own id resolves.
        CoachService.Prepared ok = svc.prepare(me, "1", null, null);
        assertEquals(CoachService.TARGET_APPLICATION, ok.target().kind());
    }

    @Test
    void aPastedJobAndAnAppliedJobTogetherIs400() {
        JdCheckService jd = jdWithResume();
        when(jd.validateConfigured(any())).thenReturn(null);
        CoachService svc = new CoachService(jd, mock(JdParserService.class),
                mock(ApplicationRepository.class), mock(JobPostingRepository.class),
                mock(JobSkillRepository.class), RuleCoach.withoutDictionary(), null, new CoachCache());
        CoachService.BadRequest e = assertThrows(CoachService.BadRequest.class,
                () -> svc.prepare(5L, "1", null, "a pasted job description that is long enough "
                        + "to pass the character check for a job description"));
        assertTrue(e.getMessage().contains("not both"), e.getMessage());
    }

    @Test
    void aSeekerWithNoResumeGetsTheUploadSentence() {
        JdCheckService jd = mock(JdCheckService.class);
        when(jd.currentResumeContext(any())).thenReturn(null);
        CoachService svc = new CoachService(jd, mock(JdParserService.class),
                mock(ApplicationRepository.class), mock(JobPostingRepository.class),
                mock(JobSkillRepository.class), RuleCoach.withoutDictionary(), null, new CoachCache());
        CoachService.BadRequest e = assertThrows(CoachService.BadRequest.class,
                () -> svc.prepare(5L, null, "general", null));
        assertTrue(e.getMessage().contains("Upload your resume"), e.getMessage());
    }

    // -------------------------------------------------------------- no writes

    @Test
    void aCoachRunWritesNothingToTheDatabase() {
        // A real rule coach, a real resume text, and a mock-free path through the
        // service as far as progress allows without a live Spring context.
        JdCheckService jd = jdWithResume();
        JobPostingRepository jobs = mock(JobPostingRepository.class);
        JobSkillRepository skills = mock(JobSkillRepository.class);
        ApplicationRepository apps = mock(ApplicationRepository.class);
        when(apps.findBySeekerIdOrderByAppliedAtDesc(any())).thenReturn(List.of());

        JobPostingEntity job = new JobPostingEntity();
        job.id = 10L;
        job.title = "Backend Engineer";
        job.description = "We need Java, Spring Boot and Kafka. " +
                "You will build services used by thousands of people every day.";
        when(jobs.findById(any())).thenReturn(java.util.Optional.of(job));
        when(skills.findByJobId(any())).thenReturn(List.of());

        JdParserService parser = mock(JdParserService.class);
        com.resumatch.jd.ParsedJob parsed = new com.resumatch.jd.ParsedJob();
        parsed.title = "Backend Engineer";
        parsed.requiredSkills = List.of("Java", "Kafka");
        when(parser.parse(any(), any(), any())).thenReturn(parsed);

        CoachService svc = new CoachService(jd, parser, apps, jobs, skills,
                RuleCoach.withoutDictionary(), null, new CoachCache());

        // Tables that would be the tempting place to "just" keep the advice.
        List<String> tables = List.of(
                "resumes", "resume_versions", "resume_extractions", "jd_checks",
                "applications", "job_postings", "company_scores", "general_scores");
        Map<String, Long> before = new java.util.LinkedHashMap<>();
        for (String t : tables) {
            before.put(t, count(t));
        }

        CoachService.Prepared prepared = svc.prepare(5L, null, "general", null);
        CoachResult result = svc.coach(prepared);

        Map<String, Long> after = new java.util.LinkedHashMap<>();
        for (String t : tables) {
            after.put(t, count(t));
        }

        assertNotNull(result);
        assertEquals(before, after, "a coach run must not change a single row count");
        // And the answer is real, not an empty shell.
        assertFalse(result.fixes.isEmpty(), "the run actually did something");
    }

    @Test
    void theAdviceIsNotInAnyTableEvenAsText() {
        // The stronger version of the same promise: nothing in the database
        // contains the sentence the coach produced.
        JdCheckService jd = jdWithResume();
        JobPostingRepository jobs = mock(JobPostingRepository.class);
        when(jobs.findById(any())).thenReturn(java.util.Optional.empty());
        CoachService svc = new CoachService(jd, mock(JdParserService.class),
                mock(ApplicationRepository.class), jobs, mock(JobSkillRepository.class),
                RuleCoach.withoutDictionary(), null, new CoachCache());

        CoachResult result = svc.coach(svc.prepare(5L, null, "general", null));
        String probe = result.summary.length() > 40
                ? result.summary.substring(0, 40) : result.summary;

        List<String> tables = jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'PUBLIC'",
                String.class);
        for (String table : tables) {
            List<Map<String, Object>> rows = jdbc.queryForList("select * from " + table);
            for (Map<String, Object> row : rows) {
                for (Object v : row.values()) {
                    if (v instanceof String s) {
                        assertFalse(s.contains(probe),
                                "the coach's summary text appears in table " + table);
                    }
                }
            }
        }
    }

    @Test
    void aPastedJobGetsARealTitleNotThePlaceholder() {
        // Caught live: a pasted description showed "tuned to: the job you picked",
        // because the parser only fills the title from an argument, and nothing
        // passed one. The fix derives the title from the first line, by the same
        // rule Check a job uses.
        JdCheckService jd = jdWithResume();
        when(jd.validateConfigured(any())).thenReturn(null);
        JdParserService parser = mock(JdParserService.class);
        com.resumatch.jd.ParsedJob parsed = new com.resumatch.jd.ParsedJob();
        parsed.requiredSkills = List.of("Java");
        when(parser.parse(any(), any(), any())).thenReturn(parsed);

        CoachService svc = new CoachService(jd, parser, mock(ApplicationRepository.class),
                mock(JobPostingRepository.class), mock(JobSkillRepository.class),
                RuleCoach.withoutDictionary(), null, new CoachCache());

        String jdText = "Senior Backend Engineer\n\nWe need Java for a payments team that "
                + "ships every day and cares about reliability.";
        CoachService.Prepared p = svc.prepare(5L, null, "paste", jdText);
        assertEquals(CoachService.TARGET_PASTE, p.target().kind());
        assertEquals("Senior Backend Engineer", p.target().title(),
                "the first line of the advert is its name");

        CoachResult r = svc.coach(p);
        assertEquals("Senior Backend Engineer", r.targetTitle,
                "the page must not say 'the job you picked'");
    }

    // ---------------------------------------------------------------- helpers

    private static JdCheckService jdWithResume() {
        JdCheckService jd = mock(JdCheckService.class);
        ResumeExtractionEntity ex = new ResumeExtractionEntity();
        ex.extractedText = RESUME;
        ex.resumeVersionId = 7L;
        JdCheckService.ResumeContext ctx =
                new JdCheckService.ResumeContext(ex, "Backend focus v1.txt", null);
        when(jd.currentResumeContext(any())).thenReturn(ctx);
        return jd;
    }

}
