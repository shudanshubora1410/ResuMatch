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
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * What the service promises around the score: it never writes to the job or
 * application tables, it keeps only the latest 20 history rows, and it never
 * stores the job description itself.
 */
class JdCheckServiceTest {

    private static final String JD = "We are hiring a backend engineer with Java and Spring Boot. "
            + "You will build services, write tests and keep them running in production every day.";

    /** A Mockito repo that keeps whatever gets saved, so the test can inspect it. */
    private static class FakeCheckRepo {
        final List<JdCheckEntity> rows = new ArrayList<>();
        long nextId = 1;
        int deleteCalls;
        JdCheckRepository build() {
            JdCheckRepository repo = mock(JdCheckRepository.class);
            when(repo.save(any())).thenAnswer(inv -> {
                JdCheckEntity e = inv.getArgument(0);
                e.id = nextId++;
                rows.add(0, e);
                return e;
            });
            when(repo.findBySeekerIdOrderByCreatedAtDescIdDesc(anyLong()))
                    .thenAnswer(inv -> new ArrayList<>(rows));
            doAnswer(inv -> {
                deleteCalls++;
                List<Long> keep = inv.getArgument(1);
                rows.removeIf(r -> !keep.contains(r.id));
                return null;
            }).when(repo).deleteBySeekerIdAndIdNotIn(anyLong(), anyList());
            return repo;
        }
    }

    private static JdCheckService service(FakeCheckRepo repo, ApplicationService app) {
        ResumeRepository resumeRepo = mock(ResumeRepository.class);
        ResumeVersionRepository versionRepo = mock(ResumeVersionRepository.class);
        ResumeExtractionRepository extractionRepo = mock(ResumeExtractionRepository.class);

        ResumeEntity resume = new ResumeEntity();
        resume.id = 30L;
        when(resumeRepo.findFirstBySeekerId(anyLong())).thenReturn(Optional.of(resume));
        ResumeVersionEntity version = new ResumeVersionEntity();
        version.id = 40L;
        when(versionRepo.findFirstByResumeIdOrderByVersionNumberDesc(anyLong()))
                .thenReturn(Optional.of(version));
        ResumeExtractionEntity ex = new ResumeExtractionEntity();
        ex.resumeVersionId = 40L;
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(ex));

        return new JdCheckService(resumeRepo, versionRepo, extractionRepo,
                mock(JdParserService.class), app, repo.build(), new SemanticProperties());
    }

    /** An ApplicationService that answers with a fixed score and records calls. */
    private static ApplicationService appService() {
        ApplicationService app = mock(ApplicationService.class);
        CompanyScoreService.ScoreOutput out = new CompanyScoreService.ScoreOutput();
        out.total = 76;
        out.ruleScore = 70.0;
        out.semanticScore = 80.0;
        out.semanticAvailable = true;
        out.explanationJson = "{}";
        out.matchedSkillsJson = "{}";
        out.missingSkillsJson = "{}";
        when(app.computeScoreForPastedJob(any(), any(), anyString(), anyString(), anyList(), anyList()))
                .thenReturn(out);
        return app;
    }

    @Test
    void aCheckScoreIsComputedButNoJobOrApplicationIsWritten() {
        FakeCheckRepo repo = new FakeCheckRepo();
        ApplicationService app = appService();
        JdCheckService svc = service(repo, app);

        svc.check(5L, JD, "Backend Engineer", "Acme", List.of("Java"), List.of());

        // The only write is the history row, and it carries no JD text.
        assertEquals(1, repo.rows.size());
        JdCheckEntity row = repo.rows.get(0);
        assertEquals(5L, row.seekerId);
        assertEquals(76.0, row.finalScore);
        assertNotNull(row.jdHash);
        assertEquals(64, row.jdHash.length(), "SHA-256 hex, not the text");
        assertFalse(row.jdHash.contains("hiring"));
        // The transient score path was used, not the stored-job one.
        verify(app).computeScoreForPastedJob(any(), any(), anyString(), anyString(), anyList(), anyList());
        verifyNoMoreInteractions(app);
    }

    @Test
    void theJobDescriptionTextNeverReachesTheHistoryRow() {
        FakeCheckRepo repo = new FakeCheckRepo();
        JdCheckService svc = service(repo, appService());
        svc.check(5L, JD, null, null, List.of("Java"), List.of());

        String joined = String.valueOf(repo.rows.get(0));
        assertFalse(joined.contains("We are hiring"), joined);
        assertFalse(joined.contains("Spring Boot"), joined);
    }

    @Test
    void onlyTheLatestTwentyChecksAreKept() {
        FakeCheckRepo repo = new FakeCheckRepo();
        JdCheckService svc = service(repo, appService());
        for (int i = 0; i < 26; i++) {
            svc.check(5L, JD, "Job " + i, null, List.of("Java"), List.of());
        }
        assertEquals(JdCheckService.MAX_HISTORY, repo.rows.size());
        assertTrue(repo.deleteCalls > 0, "pruning must actually run");
    }

    @Test
    void aShortDescriptionIsRejectedBeforeAnyWork() {
        FakeCheckRepo repo = new FakeCheckRepo();
        JdCheckService svc = service(repo, appService());
        JdCheckService.BadRequest e = assertThrows(JdCheckService.BadRequest.class,
                () -> svc.check(5L, "too short", null, null, null, null));
        assertTrue(repo.rows.isEmpty());
        assertTrue(e.getMessage().toLowerCase().contains("at least"));
    }

    @Test
    void aSeekerWithNoResumeIsToldToUploadOne() {
        ResumeRepository resumeRepo = mock(ResumeRepository.class);
        when(resumeRepo.findFirstBySeekerId(anyLong())).thenReturn(Optional.empty());
        JdCheckService svc = new JdCheckService(resumeRepo, mock(ResumeVersionRepository.class),
                mock(ResumeExtractionRepository.class), mock(JdParserService.class),
                appService(), new FakeCheckRepo().build(), new SemanticProperties());

        JdCheckService.BadRequest e = assertThrows(JdCheckService.BadRequest.class,
                () -> svc.check(5L, JD, null, null, null, null));
        assertEquals("Upload your resume first", e.getMessage());
    }

    @Test
    void aFailedHistoryWriteStillReturnsAScore() {
        JdCheckRepository exploding = mock(JdCheckRepository.class);
        when(exploding.save(any())).thenThrow(new RuntimeException("database is unwell"));
        ResumeRepository resumeRepo = mock(ResumeRepository.class);
        ResumeEntity resume = new ResumeEntity();
        resume.id = 30L;
        when(resumeRepo.findFirstBySeekerId(anyLong())).thenReturn(Optional.of(resume));
        ResumeVersionRepository versionRepo = mock(ResumeVersionRepository.class);
        ResumeVersionEntity version = new ResumeVersionEntity();
        version.id = 40L;
        when(versionRepo.findFirstByResumeIdOrderByVersionNumberDesc(anyLong()))
                .thenReturn(Optional.of(version));
        ResumeExtractionRepository extractionRepo = mock(ResumeExtractionRepository.class);
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(new ResumeExtractionEntity()));
        JdCheckService svc = new JdCheckService(resumeRepo, versionRepo, extractionRepo,
                mock(JdParserService.class), appService(), exploding, new SemanticProperties());

        JdCheckService.CheckResult result = svc.check(5L, JD, null, null, List.of("Java"), List.of());
        assertNotNull(result);
        assertEquals(76.0, result.score().get("totalScore"),
                "bookkeeping must never cost the user their score");
        assertNull(result.checkId());
    }

    @Test
    void aJobWithNoRecognisableSkillsAsksForThemInsteadOfScoring() {
        FakeCheckRepo repo = new FakeCheckRepo();
        ApplicationService app = appService();
        ResumeRepository resumeRepo = mock(ResumeRepository.class);
        ResumeEntity resume = new ResumeEntity();
        resume.id = 30L;
        when(resumeRepo.findFirstBySeekerId(anyLong())).thenReturn(Optional.of(resume));
        ResumeVersionRepository versionRepo = mock(ResumeVersionRepository.class);
        ResumeVersionEntity version = new ResumeVersionEntity();
        version.id = 40L;
        when(versionRepo.findFirstByResumeIdOrderByVersionNumberDesc(anyLong()))
                .thenReturn(Optional.of(version));
        ResumeExtractionRepository extractionRepo = mock(ResumeExtractionRepository.class);
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(new ResumeExtractionEntity()));

        // The parser finds nothing scoreable here - a real bakery advert.
        JdParserService parserService = mock(JdParserService.class);
        ParsedJob empty = new ParsedJob();
        empty.parseMethod = "rules";
        when(parserService.parse(anyString(), any(), any())).thenReturn(empty);

        JdCheckService svc = new JdCheckService(resumeRepo, versionRepo, extractionRepo,
                parserService, app, repo.build(), new SemanticProperties());

        JdCheckService.BadRequest e = assertThrows(JdCheckService.BadRequest.class,
                () -> svc.check(5L, JD, "Head Baker", "Sunrise Bakery", null, null));
        assertTrue(e.getMessage().contains("could not find any skills"), e.getMessage());
        assertTrue(repo.rows.isEmpty(), "nothing should be recorded for a job we could not read");
        verify(app, never()).computeScoreForPastedJob(any(), any(), any(), any(), any(), any());
    }

    @Test
    void removingEveryChipByHandStillScores() {
        FakeCheckRepo repo = new FakeCheckRepo();
        JdCheckService svc = service(repo, appService());
        // Manual run: both lists present but empty. That is a request, not a failure.
        JdCheckService.CheckResult r = svc.check(5L, JD, "Backend", "Acme",
                List.of(), List.of());
        assertNotNull(r);
        assertEquals(76.0, r.score().get("totalScore"));
    }
}
