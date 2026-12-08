package com.resumatch.jd;

import com.resumatch.applications.ApplicationService;
import com.resumatch.ats.CompanyScoreService;
import com.resumatch.resume.ResumeEntity;
import com.resumatch.resume.ResumeExtractionEntity;
import com.resumatch.resume.ResumeExtractionRepository;
import com.resumatch.resume.ResumeRepository;
import com.resumatch.resume.ResumeVersionEntity;
import com.resumatch.resume.ResumeVersionRepository;
import com.resumatch.semantic.SemanticProperties;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The response fields the revamped page relies on, and the rule that a re-score
 * never inherits the previous check's title.
 */
class JdCheckUxTest {

    private static final String JD = "Senior Java Backend Engineer\n"
            + "We are hiring a backend engineer with Java and Spring Boot.\n"
            + "Requirements: Java and Spring Boot. 3+ years of experience.";

    private static ApplicationService appService() {
        ApplicationService app = mock(ApplicationService.class);
        CompanyScoreService.ScoreOutput out = new CompanyScoreService.ScoreOutput();
        out.total = 88;
        out.ruleScore = 88.0;
        out.semanticScore = null;
        out.semanticAvailable = false;
        out.explanationJson = "{}";
        out.matchedSkillsJson = "{}";
        out.missingSkillsJson = "{}";
        when(app.computeScoreForPastedJob(any(), any(), anyString(), anyString(), anyList(), anyList()))
                .thenReturn(out);
        return app;
    }

    /** Service wired to a resume whose file name and upload date are known. */
    private static JdCheckService service(String storedFileName, JdCheckRepository repo) {
        ResumeRepository resumeRepo = mock(ResumeRepository.class);
        ResumeEntity resume = new ResumeEntity();
        resume.id = 30L;
        when(resumeRepo.findFirstBySeekerId(anyLong())).thenReturn(Optional.of(resume));

        ResumeVersionRepository versionRepo = mock(ResumeVersionRepository.class);
        ResumeVersionEntity version = new ResumeVersionEntity();
        version.id = 40L;
        version.originalFileName = storedFileName;
        version.uploadedAt = Instant.parse("2026-03-04T10:15:30Z");
        when(versionRepo.findFirstByResumeIdOrderByVersionNumberDesc(anyLong()))
                .thenReturn(Optional.of(version));

        ResumeExtractionRepository extractionRepo = mock(ResumeExtractionRepository.class);
        ResumeExtractionEntity ex = new ResumeExtractionEntity();
        ex.resumeVersionId = 40L;
        ex.extractedText = "Priya Sharma. Java. Spring Boot. MySQL.";
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(ex));

        // A parser that returns a real ParsedJob, so the check() path is the one
        // production uses rather than a null that fails with an NPE.
        JdParserService parserService = mock(JdParserService.class);
        when(parserService.parse(anyString(), any(), any())).thenAnswer(inv -> {
            String text = inv.getArgument(0);
            ParsedJob p = new ParsedJob();
            p.requiredSkills = new java.util.ArrayList<>(List.of("Java", "Spring Boot"));
            p.bonusSkills = new java.util.ArrayList<>();
            p.parseMethod = "rules";
            p.title = null;   // let the service derive it, as production does
            return p;
        });

        return new JdCheckService(resumeRepo, versionRepo, extractionRepo,
                parserService, appService(), repo, new SemanticProperties());
    }

    private static JdCheckRepository repo() {
        JdCheckRepository repo = mock(JdCheckRepository.class);
        when(repo.save(any())).thenAnswer(inv -> {
            JdCheckEntity e = inv.getArgument(0);
            e.id = 1L;
            return e;
        });
        when(repo.findBySeekerIdOrderByCreatedAtDescIdDesc(anyLong())).thenReturn(List.of());
        return repo;
    }

    // ------------------------------------------------------------- resume block

    @Test
    void theResponseSaysWhichResumeWasScored() {
        JdCheckRepository repo = repo();
        JdCheckService svc = service("priya-resume.pdf", repo);

        JdCheckService.CheckResult r = svc.check(5L, JD, null, null, null, null);

        assertEquals("priya-resume.pdf", r.resume().get("fileName"));
        assertEquals("2026-03-04T10:15:30Z", r.resume().get("uploadedAt"));
        assertEquals(40L, r.resume().get("resumeVersionId"));
    }

    @Test
    void aSeededFileNamesTimestampPrefixIsNotShownToPeople() {
        // Demo rows are stored as "<epoch>_Backend_focus_v1.txt"; the number is
        // storage plumbing and would look like a bug in the UI.
        assertEquals("Backend focus v1.txt",
                JdCheckService.displayFileName("1796728125977_Backend_focus_v1.txt"));
    }

    @Test
    void ordinaryFileNamesAreLeftAlone() {
        assertEquals("priya-resume.pdf", JdCheckService.displayFileName("priya-resume.pdf"));
        // An underscore that is part of the name must survive.
        assertEquals("final_version_2.pdf", JdCheckService.displayFileName("final_version_2.pdf"));
        // A four-digit year is part of the name, not an epoch timestamp, so it
        // survives intact. Only a 10+ digit prefix is treated as plumbing.
        assertEquals("2025_cv.pdf", JdCheckService.displayFileName("2025_cv.pdf"));
        assertNull(JdCheckService.displayFileName(null));
        assertNull(JdCheckService.displayFileName("   "));
    }

    // ------------------------------------------------- title / company on re-score

    @Test
    void aReScoreUsesTheCurrentDescriptionNotTheEarlierTitle() {
        JdCheckRepository repo = repo();
        JdCheckService svc = service("cv.pdf", repo);

        // First check: the Java advert.
        JdCheckService.CheckResult first = svc.check(5L, JD, null, null, null, null);
        assertEquals("Senior Java Backend Engineer", capturedRow(repo, 0).title);

        // Re-score, but the seeker has replaced the description with a bakery job.
        String bakery = "Bakery Assistant needed\nWe need help with bread and pastries.\n"
                + "Requirements: Customer Service. 1+ years of experience.";
        svc.check(5L, bakery, null, null, List.of("Customer Service"), List.of());

        JdCheckEntity second = capturedRow(repo, 1);
        assertEquals("Bakery Assistant needed", second.title,
                "the second row must not inherit the first check's title");
    }

    @Test
    void aTypedTitleAlwaysWins() {
        JdCheckRepository repo = repo();
        JdCheckService svc = service("cv.pdf", repo);
        svc.check(5L, JD, "Backend Engineer (Payments)", "Acme", null, null);
        JdCheckEntity row = capturedRow(repo, 0);
        assertEquals("Backend Engineer (Payments)", row.title);
        assertEquals("Acme", row.company);
    }

    @Test
    void aReScoreWithNoCompanyDoesNotInheritTheEarlierOne() {
        JdCheckRepository repo = repo();
        JdCheckService svc = service("cv.pdf", repo);
        svc.check(5L, JD, "Backend Engineer", "Acme", null, null);
        assertEquals("Acme", capturedRow(repo, 0).company);

        svc.check(5L, JD, "Backend Engineer", "", List.of("Java"), List.of());
        assertNull(capturedRow(repo, 1).company,
                "an empty company field means no company, not the previous one");
    }

    /** The n-th row the service saved, in order. */
    private static JdCheckEntity capturedRow(JdCheckRepository repo, int index) {
        org.mockito.ArgumentCaptor<JdCheckEntity> cap =
                org.mockito.ArgumentCaptor.forClass(JdCheckEntity.class);
        verify(repo, atLeast(index + 1)).save(cap.capture());
        return cap.getAllValues().get(index);
    }
}
