package com.resumatch.semantic;

import com.resumatch.ai.AiFailureRecorder;
import com.resumatch.ai.AiService;
import com.resumatch.ats.AliasIndex;
import com.resumatch.ats.TextNormalizer;
import com.resumatch.common.JobStatus;
import com.resumatch.common.Role;
import com.resumatch.skills.AliasIndexService;
import com.resumatch.jobs.JobPostingEntity;
import com.resumatch.jobs.JobPostingRepository;
import com.resumatch.jobs.JobSkillEntity;
import com.resumatch.jobs.JobSkillRepository;
import com.resumatch.resume.ResumeEntity;
import com.resumatch.resume.ResumeExtractionEntity;
import com.resumatch.resume.ResumeExtractionRepository;
import com.resumatch.resume.ResumeRepository;
import com.resumatch.resume.ResumeVersionEntity;
import com.resumatch.resume.ResumeVersionRepository;
import com.resumatch.user.UserEntity;
import com.resumatch.user.UserRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Builds the calibration table behind {@code GET /api/admin/semantic/calibration}.
 *
 * <p>It answers one question: <em>where do the thresholds actually belong?</em>
 * Four halves, because a real run showed the earlier two were not enough:</p>
 * <ol>
 *   <li><b>Real pairs</b> - every seeker's latest resume against every OPEN job
 *       (capped), with both document cosines (top-K and plain mean) and, per job
 *       skill, the best/mean chunk cosine per query form.</li>
 *   <li><b>Unrelated pairs</b> - the same resumes against eight built-in job
 *       texts nobody in the demo data could plausibly hold (Registered Nurse,
 *       Truck Driver, Welder, Pastry Chef, Primary School Teacher, Accountant,
 *       Hairdresser, Veterinary Assistant). The seeded jobs are all tech jobs,
 *       so "related" had no negative control and FLOOR was unfounded.</li>
 *   <li><b>Labelled cases</b> - hand-written paraphrases the demo resumes do
 *       imply, marked {@code expected=true}, and clearly unrelated phrases marked
 *       {@code expected=false}. These drive the threshold suggestion.</li>
 *   <li><b>Two-stage outcome</b> - the labelled cases run end to end through
 *       retrieval + chat verification, reported as TP/FP/FN/TN. Retrieval alone
 *       cannot separate the classes (real cosines overlapped), so measuring it
 *       alone was measuring the wrong thing.</li>
 * </ol>
 *
 * <p>Everything goes through {@code AiService}, so repeated runs on the same
 * resumes are served from the bounded LRU caches - except the deliberate
 * leakage check, which re-embeds two texts uncached.</p>
 */
@Service
public class SemanticCalibrationService {

    /** Upper bound on resume x job pairs, so one call cannot burn the whole quota. */
    static final int MAX_PAIRS = 60;
    /** Skills per job we are willing to probe (batched, but still bounded). */
    static final int MAX_SKILLS_PER_JOB = 12;
    /** Tries per chunk after a 429: the first attempt plus up to two retries. */
    static final int MAX_ATTEMPTS = 3;
    /** Texts mixed into one embed call. Small enough to keep a 429 cheap to retry. */
    static final int EMBED_BATCH = 8;
    /** Longest wait we will honour from Retry-After. */
    static final long RETRY_MAX_WAIT_MS = 60_000L;
    /** Pacing sleeps in slices so an interrupt is honoured quickly. */
    static final long PACING_SLICE_MS = 250L;

    private final UserRepository userRepo;
    private final ResumeRepository resumeRepo;
    private final ResumeVersionRepository versionRepo;
    private final ResumeExtractionRepository extractionRepo;
    private final JobPostingRepository jobRepo;
    private final JobSkillRepository jobSkillRepo;
    private final AliasIndexService aliasIndexService;
    private final SemanticMatchService matcher;
    private final SemanticProperties props;
    private final AiService ai;
    private final SkillVerifier verifier;

    /** Upstream calls made by the current sweep; reset at the start of report(). */
    private final AtomicInteger embedCalls = new AtomicInteger();
    /** Bumped by every retry, so a 429-heavy run is visible in the output. */
    private final AtomicInteger retries = new AtomicInteger();
    /** Stage-2 chat calls this sweep that were preceded by a pacing wait. */
    private final AtomicInteger pacedChatGaps = new AtomicInteger();
    /** Provider embed calls at the start of the sweep, so counts are per-report. */
    private int providerCallsAtStart;
    /** Provider chat calls at the start of the sweep, for the same reason. */
    private int chatCallsAtStart;
    /**
     * Set when a slice exhausted its retries. The rest of the sweep then fails
     * fast with the same reason instead of spending three more calls per pair
     * on a quota that is plainly gone.
     */
    private volatile String sweepAbortReason;


    public SemanticCalibrationService(UserRepository userRepo,
                                      ResumeRepository resumeRepo,
                                      ResumeVersionRepository versionRepo,
                                      ResumeExtractionRepository extractionRepo,
                                      JobPostingRepository jobRepo,
                                      JobSkillRepository jobSkillRepo,
                                      AliasIndexService aliasIndexService,
                                      SemanticMatchService matcher,
                                      SemanticProperties props,
                                      AiService ai,
                                      SkillVerifier verifier) {
        this.userRepo = userRepo;
        this.resumeRepo = resumeRepo;
        this.versionRepo = versionRepo;
        this.extractionRepo = extractionRepo;
        this.jobRepo = jobRepo;
        this.jobSkillRepo = jobSkillRepo;
        this.aliasIndexService = aliasIndexService;
        this.matcher = matcher;
        this.props = props;
        this.ai = ai;
        this.verifier = verifier;
    }

    /** Sleep hook, overridable in tests so a 429 test does not take seconds. */
    void sleepMillis(long ms) throws InterruptedException {
        Thread.sleep(Math.min(ms, RETRY_MAX_WAIT_MS));
    }

    /**
     * Waits out the configured gap before the next Stage-2 chat call.
     *
     * <p>The free Gemini tier rate-limits per minute, not per burst: a real sweep
     * sent ~8 verification calls in about two seconds, was answered with 503s and
     * then a 429, and rescued nothing. {@code calibration-chat-gap-ms} (default
     * 7000) spaces them; tests set it to 0 and assert on this method instead of
     * on wall-clock time.</p>
     */
    void paceBeforeChat() throws InterruptedException {
        long gap = Math.max(0L, props.getCalibrationChatGapMs());
        if (gap <= 0) {
            return;
        }
        // Never sleep longer than the gap, even if the clock jumps backwards.
        long waited = 0L;
        while (waited < gap) {
            long step = Math.min(gap - waited, PACING_SLICE_MS);
            sleepMillis(step);
            waited += step;
        }
        pacedChatGaps.incrementAndGet();
    }

    /** {@link #paceBeforeChat()} without the checked exception. False = interrupted. */
    private boolean paceQuietly() {
        try {
            paceBeforeChat();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** First backoff step, from {@code resumatch.semantic.retry-base-ms}. */
    long retryBaseMs() {
        return Math.max(0L, props.getRetryBaseMs());
    }

    /** One resume of one seeker, ready to score. */
    record SeekerResume(String email, String name, ResumeExtractionEntity extraction) {
    }

    /** Everything the endpoint returns. */
    public Map<String, Object> report() {
        embedCalls.set(0);
        retries.set(0);
        pacedChatGaps.set(0);
        sweepAbortReason = null;
        providerCallsAtStart = ai.providerEmbeddingCalls();
        chatCallsAtStart = ai.chatCalls();
        ai.resetFailures();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thresholds", thresholds());
        out.put("queryTemplates", SemanticMatchService.BUILT_IN_QUERY_TEMPLATES);
        out.put("activeQueryTemplate", props.getSkillQueryTemplate());
        out.put("compareTemplates", props.isCalibrationCompareTemplates());

        List<SeekerResume> resumes = latestSeekerResumes();
        out.put("resumes", resumes.size());

        List<Object> pairs = realPairs(resumes);
        out.put("pairs", pairs);

        List<Object> unrelated = unrelatedPairs(resumes);
        out.put("unrelatedPairs", unrelated);

        List<LabelledCase> labelled = labelledCases();
        out.put("labelled", labelledReport(labelled));
        out.put("summary", summary(labelled, out));
        out.put("stage2", stage2Report(labelled));
        out.put("leakage", leakageCheck());
        out.put("calls", callCounts());
        return out;
    }

    // -------------------------------------------------------------- real pairs

    private List<Object> realPairs(List<SeekerResume> resumes) {
        List<Object> pairs = new ArrayList<>();
        if (resumes.isEmpty()) {
            return pairs;
        }
        List<JobPostingEntity> jobs = jobRepo.findByStatusOrderByCreatedAtDesc(JobStatus.OPEN);
        for (JobPostingEntity job : jobs) {
            if (pairs.size() >= MAX_PAIRS) {
                break;
            }
            List<JobSkillEntity> skills = jobSkillRepo.findByJobId(job.id);
            String jobText = jobText(job, skills);
            for (SeekerResume sr : resumes) {
                if (pairs.size() >= MAX_PAIRS) {
                    break;
                }
                Map<String, Object> pair = pair(sr, job.title, job.id, jobText,
                        skills, null, true);
                if (pair != null) {
                    pairs.add(pair);
                }
            }
        }
        return pairs;
    }

    /**
     * The same resumes against jobs nobody in the demo data could hold. Without
     * these, FLOOR had no negative control: every seeded job is a tech job, so
     * "related" was whatever the only samples happened to be.
     */
    private List<Object> unrelatedPairs(List<SeekerResume> resumes) {
        List<Object> pairs = new ArrayList<>();
        if (resumes.isEmpty()) {
            return pairs;
        }
        for (UnrelatedJob job : UNRELATED_JOBS) {
            for (SeekerResume sr : resumes) {
                if (pairs.size() >= MAX_PAIRS) {
                    return pairs;
                }
                Map<String, Object> pair = pair(sr, job.title(), null, job.text(), List.of(),
                        job.skills(), false);
                if (pair != null) {
                    pairs.add(pair);
                }
            }
        }
        return pairs;
    }

    /**
     * One resume x job measurement. Returns null only when the resume itself is
     * unusable; an embedding failure is reported as a pair with a real reason.
     *
     * @param related true for a seeded job, false for a built-in unrelated job
     * @param extraSkills skill names to measure besides the job's own (unrelated jobs)
     */
    private Map<String, Object> pair(SeekerResume sr, String title, Long jobId, String jobText,
                                     List<JobSkillEntity> skills, List<String> extraSkills,
                                     boolean related) {
        String text = sr.extraction().extractedText;
        if (text == null || text.isBlank()) {
            return null;
        }
        List<String> chunks = TextChunker.chunkBody(text, false);
        if (chunks.isEmpty()) {
            return null;
        }
        int capped = Math.min(jobText.length(), SemanticMatchService.MAX_JOB_TEXT_CHARS);
        String cappedJobText = jobText.substring(0, capped);

        Optional<List<double[]>> embedded = embedWithRetry(chunks);
        if (embedded.isEmpty() || embedded.get().size() != chunks.size()) {
            return errorPair(sr, title, jobId, related, "chunks", embedFailureReason());
        }
        List<double[]> chunkVectors = embedded.get();
        Optional<List<double[]>> jobVec = embedWithRetry(List.of(cappedJobText));
        if (jobVec.isEmpty() || jobVec.get().isEmpty()) {
            return errorPair(sr, title, jobId, related, "job", embedFailureReason());
        }
        double[] vector = jobVec.get().get(0);

        Map<String, Object> pair = new LinkedHashMap<>();
        pair.put("seekerEmail", sr.email());
        pair.put("seekerName", sr.name());
        pair.put("jobTitle", title);
        pair.put("jobId", jobId);
        pair.put("related", related);
        pair.put("chunkCount", chunks.size());
        double topK = VectorMath.topKMean(chunkVectors, vector, props.getDocTopK());
        double meanPool = VectorMath.meanPool(chunkVectors, vector);
        pair.put("docTopKRaw", round4(topK));
        pair.put("docMeanPoolRaw", round4(meanPool));
        pair.put("docSimilarityRaw", round4(topK));
        pair.put("docSimilarityScaled", scaled(topK));
        pair.put("docTopK", props.getDocTopK());
        pair.put("skills", skillRows(sr, skills, extraSkills, chunks, chunkVectors));
        return pair;
    }

    private Map<String, Object> errorPair(SeekerResume sr, String title, Long jobId, boolean related,
                                          String stage, String reason) {
        Map<String, Object> pair = new LinkedHashMap<>();
        pair.put("seekerEmail", sr.email());
        pair.put("jobTitle", title);
        pair.put("jobId", jobId);
        pair.put("related", related);
        pair.put("error", reason);
        pair.put("errorStage", stage);
        return pair;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private Object scaled(double raw) {
        return Math.round(matcher.calibrate(raw) * 10.0) / 10.0;
    }

    private List<Object> skillRows(SeekerResume sr, List<JobSkillEntity> skills, List<String> extraSkills,
                                   List<String> chunks, List<double[]> chunkVectors) {
        List<Object> rows = new ArrayList<>();
        if ((skills == null || skills.isEmpty()) && (extraSkills == null || extraSkills.isEmpty())) {
            return rows;
        }
        // Rule-engine exact match for each skill, exactly as CompanyScoreService decides it.
        AliasIndex.SkillScan scan = aliasIndexService.get().scan(sr.extraction().extractedText);

        List<JobSkillEntity> capped = skills == null ? List.of()
                : skills.subList(0, Math.min(skills.size(), MAX_SKILLS_PER_JOB));
        for (JobSkillEntity js : capped) {
            if (js.rawSkillText == null || js.rawSkillText.isBlank()) {
                continue;
            }
            rows.add(skillRow(js.rawSkillText, js.importance == null ? null : js.importance.name(),
                    exactMatch(js, scan, sr.extraction().extractedText), chunks, chunkVectors));
        }
        if (extraSkills != null) {
            for (String name : extraSkills.subList(0, Math.min(extraSkills.size(), MAX_SKILLS_PER_JOB))) {
                rows.add(skillRow(name, null,
                        isExactPhrase(name, scan, sr.extraction().extractedText), chunks, chunkVectors));
            }
        }
        return rows;
    }

    /** One skill row: retrieval cosines for every query form, plus the candidate flag. */
    private Map<String, Object> skillRow(String skill, String importance, boolean exact,
                                         List<String> chunks, List<double[]> chunkVectors) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("skill", skill);
        row.put("importance", importance);
        row.put("exactMatched", exact);
        SemanticMatchService.SkillForms forms = scoreForms(chunks, chunkVectors, skill);
        if (forms.failed) {
            // The forms share the chunk vectors, so this is one embed failure, not four.
            row.put("error", embedFailureReason());
            return row;
        }
        SemanticMatchService.SkillForm active = activeForm(forms);
        row.put("bestChunkCosine", active == null ? null : active.bestChunkCosine);
        row.put("meanChunkCosine", active == null ? null : active.meanChunkCosine);
        // Retrieval is not a decision any more: this says "would be sent to the
        // chat model", not "would be credited". The margin is gone entirely.
        row.put("candidate", active != null && active.candidate);
        List<Object> formsOut = new ArrayList<>();
        for (SemanticMatchService.SkillForm f : forms.byForm) {
            Map<String, Object> fo = new LinkedHashMap<>();
            fo.put("template", f.template);
            fo.put("query", f.query);
            fo.put("bestChunkCosine", f.bestChunkCosine);
            fo.put("meanChunkCosine", f.meanChunkCosine);
            fo.put("candidate", f.candidate);
            formsOut.add(fo);
        }
        row.put("forms", formsOut);
        return row;
    }

    /** Exact-phrase test for skills that have no entity (the built-in unrelated jobs). */
    private boolean isExactPhrase(String skill, AliasIndex.SkillScan scan, String resumeText) {
        String norm = TextNormalizer.normalize(skill);
        if (norm.isBlank()) {
            return false;
        }
        if (!scan.canonicalNames.isEmpty() && scan.canonicalNames.stream()
                .anyMatch(n -> TextNormalizer.normalize(n).equals(norm))) {
            return true;
        }
        if (resumeText == null || resumeText.isBlank()) {
            return false;
        }
        String text = " " + TextNormalizer.normalize(resumeText) + " ";
        for (String tok : norm.split(" ")) {
            if (tok.length() < 2) {
                continue;
            }
            if (!text.contains(" " + tok + " ") && !text.contains(tok)) {
                return false;
            }
        }
        return true;
    }

    /**
     * All three templates when the comparison is switched on, the active one
     * otherwise. The default is the active one only: comparing templates was a
     * one-off experiment and three forms cost three embeddings per skill.
     */
    private SemanticMatchService.SkillForms scoreForms(List<String> chunks,
                                                       List<double[]> chunkVectors, String skill) {
        return props.isCalibrationCompareTemplates()
                ? matcher.scoreSkillForms(chunks, chunkVectors, skill)
                : matcher.scoreActiveForm(chunks, chunkVectors, skill);
    }

    private SemanticMatchService.SkillForm activeForm(SemanticMatchService.SkillForms forms) {
        if (forms.byForm.isEmpty()) {
            return null;
        }
        for (SemanticMatchService.SkillForm f : forms.byForm) {
            if (f.template.equals(props.getSkillQueryTemplate())) {
                return f;
            }
        }
        return forms.byForm.get(0);
    }

    /** Mirrors CompanyScoreService.matches() so "exactMatched" means the same thing. */
    private boolean exactMatch(JobSkillEntity js, AliasIndex.SkillScan scan, String resumeText) {
        if (js.skillId != null && scan.skillIds.contains(js.skillId)) {
            return true;
        }
        String canonicalNorm = TextNormalizer.normalize(js.normalizedSkillText);
        if (!canonicalNorm.isBlank() && scan.canonicalNames.stream()
                .anyMatch(n -> TextNormalizer.normalize(n).equals(canonicalNorm))) {
            return true;
        }
        if (resumeText == null || resumeText.isBlank()) {
            return false;
        }
        String text = " " + TextNormalizer.normalize(resumeText) + " ";
        for (String tok : canonicalNorm.split(" ")) {
            if (tok.length() < 2) {
                continue;
            }
            if (!text.contains(" " + tok + " ") && !text.contains(tok)) {
                return false;
            }
        }
        return !canonicalNorm.isBlank();
    }

    private String jobText(JobPostingEntity job, List<JobSkillEntity> skills) {
        StringBuilder sb = new StringBuilder();
        sb.append(job.title == null ? "" : job.title).append('\n');
        if (job.description != null) {
            sb.append(job.description).append('\n');
        }
        List<String> names = new ArrayList<>();
        for (JobSkillEntity js : skills) {
            if (js.rawSkillText != null) {
                names.add(js.rawSkillText);
            }
        }
        if (!names.isEmpty()) {
            sb.append("Skills: ").append(String.join(", ", names));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------- labelled cases

    /** One hand-written probe: a phrase, and whether the resume implies it. */
    record LabelledCase(String resumeKey, String phrase, boolean expected, String why) {
    }

    /**
     * Built from the three demo resumes. {@code expected=true} phrases are things
     * the resume demonstrates without using the exact words — that is exactly the
     * case rescue exists for. {@code expected=false} phrases are plainly absent.
     */
    static List<LabelledCase> labelledCases() {
        return List.of(
                // --- expected TRUE: implied but not stated verbatim -----------------
                new LabelledCase("priya", "API development", true,
                        "bullet: 'Built ... app with REST APIs'"),
                new LabelledCase("priya", "relational database design", true,
                        "bullet: MySQL schema/query work"),
                new LabelledCase("priya", "containerization", true,
                        "bullet: 'introduced Docker'"),
                new LabelledCase("priya", "event streaming pipelines", true,
                        "bullet: 'Kafka-based event pipelines'"),
                new LabelledCase("priya", "distributed caching", true,
                        "bullet: Node.js + Redis handling 5k req/s"),
                new LabelledCase("rohan", "realtime bidirectional communication", true,
                        "bullet: WebSocket-based chat"),
                new LabelledCase("rohan", "payment processing integration", true,
                        "bullet: Stripe integration"),
                new LabelledCase("aisha", "machine learning model deployment", true,
                        "bullet: low-latency ML serving"),
                new LabelledCase("aisha", "workflow orchestration", true,
                        "bullet: Airflow + dbt pipeline"),
                new LabelledCase("aisha", "infrastructure as code", true,
                        "bullet: Terraform in skills"),
                // --- expected FALSE: genuinely unrelated ------------------------
                new LabelledCase("priya", "Baking", false, "no culinary content"),
                new LabelledCase("priya", "Cake Decorating", false, "no culinary content"),
                new LabelledCase("priya", "Food Safety", false, "no culinary content"),
                new LabelledCase("priya", "Welding", false, "no fabrication content"),
                new LabelledCase("rohan", "Pastry", false, "no culinary content"),
                new LabelledCase("rohan", "Veterinary Medicine", false, "no animal care content"),
                new LabelledCase("rohan", "Truck Driving", false, "no logistics content"),
                new LabelledCase("aisha", "Unity", false, "no game engine content"),
                new LabelledCase("aisha", "Hairdressing", false, "no personal care content"),
                new LabelledCase("aisha", "Construction Site Supervision", false, "no construction content")
        );
    }

    Map<String, ResumeExtractionEntity> byResumeKey(List<SeekerResume> resumes) {
        Map<String, ResumeExtractionEntity> map = new LinkedHashMap<>();
        for (SeekerResume sr : resumes) {
            String email = sr.email() == null ? "" : sr.email().toLowerCase();
            if (email.startsWith("priya")) {
                map.putIfAbsent("priya", sr.extraction());
            } else if (email.startsWith("rohan")) {
                map.putIfAbsent("rohan", sr.extraction());
            } else if (email.startsWith("aisha")) {
                map.putIfAbsent("aisha", sr.extraction());
            }
        }
        return map;
    }

    private List<Object> labelledReport(List<LabelledCase> cases) {
        List<Object> out = new ArrayList<>();
        Map<String, ResumeExtractionEntity> resumes = byResumeKey(latestSeekerResumes());
        Map<String, List<String>> chunkCache = new LinkedHashMap<>();
        Map<String, List<double[]>> vectorCache = new LinkedHashMap<>();

        for (LabelledCase c : cases) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("resume", c.resumeKey());
            row.put("phrase", c.phrase());
            row.put("expected", c.expected());
            row.put("why", c.why());
            ResumeExtractionEntity ex = resumes.get(c.resumeKey());
            if (ex == null || ex.extractedText == null || ex.extractedText.isBlank()) {
                row.put("error", "resume-not-found");
                out.add(row);
                continue;
            }
            List<String> chunks = chunkCache.computeIfAbsent(c.resumeKey(),
                    k -> TextChunker.chunkBody(ex.extractedText, false));
            if (!vectorCache.containsKey(c.resumeKey())) {
                Optional<List<double[]>> got = embedWithRetry(chunks);
                if (got.isEmpty() || got.get().size() != chunks.size()) {
                    row.put("error", embedFailureReason());
                    out.add(row);
                    continue;
                }
                vectorCache.put(c.resumeKey(), got.get());
            }
            List<double[]> vectors = vectorCache.get(c.resumeKey());
            SemanticMatchService.SkillForms forms = scoreForms(chunks, vectors, c.phrase());
            if (forms.failed) {
                // The skill query itself failed to embed; say why, not "embed-failed".
                row.put("error", ai.embeddingProviderName().equals(AiService.NONE)
                        ? "embeddings disabled (resumatch.ai.embedding-provider=none)"
                        : "embedding the skill query failed: "
                        + (ai.lastEmbedFailure() == null ? "no reason reported" : ai.lastEmbedFailure()));
                out.add(row);
                continue;
            }
            SemanticMatchService.SkillForm active = activeForm(forms);
            row.put("bestChunkCosine", active == null ? null : active.bestChunkCosine);
            row.put("meanChunkCosine", active == null ? null : active.meanChunkCosine);
            row.put("spread", active == null ? null : active.spread);
            row.put("bestChunkSnippet", active == null ? null : active.bestChunkSnippet);
            row.put("candidate", active != null && active.candidate);
            List<Object> formsOut = new ArrayList<>();
            for (SemanticMatchService.SkillForm f : forms.byForm) {
                Map<String, Object> fo = new LinkedHashMap<>();
                fo.put("template", f.template);
                fo.put("bestChunkCosine", f.bestChunkCosine);
                fo.put("meanChunkCosine", f.meanChunkCosine);
                fo.put("spread", f.spread);
                formsOut.add(fo);
            }
            row.put("forms", formsOut);
            out.add(row);
        }
        return out;
    }

    // ----------------------------------------------------------------- summary

    /**
     * The whole report's summary:
     * <ol>
     *   <li><b>retrievalPerTemplate</b> - per query form, the best accuracy a
     *       single cosine threshold can reach on the labelled cases, with the
     *       threshold that achieves it. This is the history, not the plan: it
     *       shows why no threshold works.</li>
     *   <li><b>documentSimilarity</b> - related vs unrelated document cosines for
     *       both pooling methods: min/median/max and the resulting FLOOR (the
     *       unrelated 95th percentile) and CEIL (the related 90th percentile).</li>
     * </ol>
     */
    private Map<String, Object> summary(List<LabelledCase> cases, Map<String, Object> report) {
        Map<String, Object> out = new LinkedHashMap<>();
        Object labelledObj = report.get("labelled");
        List<Object> labelled = labelledObj instanceof List<?> l ? new ArrayList<>(l) : labelledReport(cases);
        out.put("retrievalPerTemplate", retrievalSummary(labelled));
        out.put("documentSimilarity", documentSummary(report));
        Object stage2 = report.get("stage2");
        if (stage2 instanceof Map<?, ?> m && m.get("available") != null) {
            out.put("stage2Available", m.get("available"));
        }
        return out;
    }

    private List<Object> retrievalSummary(List<Object> labelled) {
        Map<String, List<double[]>> observations = new LinkedHashMap<>();
        for (String template : SemanticMatchService.BUILT_IN_QUERY_TEMPLATES) {
            observations.put(template, new ArrayList<>());
        }
        for (Object o : labelled) {
            if (!(o instanceof Map<?, ?> row) || row.get("error") != null) {
                continue;
            }
            Object formsObj = row.get("forms");
            if (!(formsObj instanceof List<?> forms)) {
                continue;
            }
            boolean expected = Boolean.TRUE.equals(row.get("expected"));
            for (Object f : forms) {
                if (!(f instanceof Map<?, ?> form)) {
                    continue;
                }
                String template = String.valueOf(form.get("template"));
                Object best = form.get("bestChunkCosine");
                if (best instanceof Number n) {
                    observations.computeIfAbsent(template, k -> new ArrayList<>())
                            .add(new double[]{n.doubleValue(), expected ? 1 : 0});
                }
            }
        }

        List<Object> out = new ArrayList<>();
        for (Map.Entry<String, List<double[]>> e : observations.entrySet()) {
            List<double[]> obs = e.getValue();
            if (obs.isEmpty()) {
                continue;
            }
            Map<String, Object> formSummary = new LinkedHashMap<>();
            formSummary.put("template", e.getKey());
            formSummary.put("cases", obs.size());
            formSummary.put("bestThreshold", bestThreshold(obs));
            formSummary.put("accuracyAtBest", accuracy(obs, bestThreshold(obs)));
            out.add(formSummary);
        }
        return out;
    }

    // ------------------------------------------------------- document summary

    /**
     * Related vs unrelated document cosines, both pooling methods. This is what
     * FLOOR and CEIL should come from: FLOOR has to sit above the unrelated
     * distribution, CEIL below the top of the related one.
     */
    private Map<String, Object> documentSummary(Map<String, Object> report) {
        List<Double> relatedTop = new ArrayList<>();
        List<Double> relatedMean = new ArrayList<>();
        List<Double> unrelatedTop = new ArrayList<>();
        List<Double> unrelatedMean = new ArrayList<>();
        collectPairs(report.get("pairs"), true, relatedTop, relatedMean);
        collectPairs(report.get("unrelatedPairs"), false, unrelatedTop, unrelatedMean);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("relatedPairs", relatedTop.size());
        out.put("unrelatedPairs", unrelatedTop.size());
        out.put("topK", props.getDocTopK());
        out.put("relatedTopK", describe(relatedTop));
        out.put("relatedMeanPool", describe(relatedMean));
        out.put("unrelatedTopK", describe(unrelatedTop));
        out.put("unrelatedMeanPool", describe(unrelatedMean));
        out.put("suggestedFloor", nullable(percentile(unrelatedTop, 0.95)));
        out.put("suggestedCeil", nullable(percentile(relatedTop, 0.90)));
        out.put("currentFloor", props.getFloor());
        out.put("currentCeil", props.safeCeil());
        if (relatedTop.isEmpty() || unrelatedTop.isEmpty()) {
            out.put("note", "need at least one related and one unrelated pair to suggest thresholds");
        } else if (props.safeCeil() <= props.getFloor()) {
            out.put("warning", "CEIL is not above FLOOR - the suggestion is meaningless here");
        }
        return out;
    }

    private void collectPairs(Object pairsObj, boolean related,
                              List<Double> top, List<Double> mean) {
        if (!(pairsObj instanceof List<?> pairs)) {
            return;
        }
        for (Object o : pairs) {
            if (!(o instanceof Map<?, ?> pair) || pair.get("error") != null) {
                continue;
            }
            Object topV = pair.get("docTopKRaw");
            Object meanV = pair.get("docMeanPoolRaw");
            if (topV instanceof Number a) {
                top.add(a.doubleValue());
            }
            if (meanV instanceof Number b) {
                mean.add(b.doubleValue());
            }
        }
    }

    /** min / median / max, doubled so JSON gets null instead of NaN on empty input. */
    private static Map<String, Object> describe(List<Double> values) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (values.isEmpty()) {
            m.put("count", 0);
            m.put("min", null);
            m.put("median", null);
            m.put("max", null);
            return m;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        m.put("count", sorted.size());
        m.put("min", round4(sorted.get(0)));
        m.put("median", round4(percentileOfSorted(sorted, 0.50)));
        m.put("max", round4(sorted.get(sorted.size() - 1)));
        return m;
    }

    /** JSON has no NaN; an empty sample becomes null. */
    private static Object nullable(double v) {
        return Double.isNaN(v) ? null : v;
    }

    private static double percentile(List<Double> values, double p) {
        if (values == null || values.isEmpty()) {
            return Double.NaN;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        return round4(percentileOfSorted(sorted, p));
    }

    /** Nearest-rank percentile: the smallest value with at least p of the data below it. */
    private static double percentileOfSorted(List<Double> sorted, double p) {
        if (sorted.isEmpty()) {
            return Double.NaN;
        }
        int rank = (int) Math.ceil(p * sorted.size());
        int idx = Math.min(sorted.size() - 1, Math.max(0, rank - 1));
        return sorted.get(idx);
    }

    private double bestThreshold(List<double[]> obs) {
        double bestT = 0.9;
        int bestCorrect = -1;
        for (double t = 0.50; t <= 0.90; t += 0.01) {
            int correct = accuracy(obs, t);
            if (correct > bestCorrect || (correct == bestCorrect && t > bestT)) {
                bestCorrect = correct;
                bestT = t;
            }
        }
        return Math.round(bestT * 100.0) / 100.0;
    }

    private int accuracy(List<double[]> obs, double threshold) {
        int correct = 0;
        for (double[] o : obs) {
            boolean predicted = o[0] >= threshold;
            boolean actual = o[1] == 1.0;
            if (predicted == actual) {
                correct++;
            }
        }
        return correct;
    }

    // ------------------------------------------------------- stage-2 evaluation

    /**
     * Runs the labelled cases end to end: candidate retrieval, then one batched
     * chat verification, then TP/FP/FN/TN at the current CANDIDATE_THRESHOLD.
     *
     * <p>Skipped with a clear reason when there is no chat key, because retrieval
     * alone cannot answer the question - that is the whole point of Stage 2.</p>
     */
    Map<String, Object> stage2Report(List<LabelledCase> cases) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("candidateThreshold", props.getCandidateThreshold());
        if (!ai.isChatConfigured()) {
            out.put("available", false);
            out.put("skippedReason", "no chat provider configured (resumatch.ai.chat-provider="
                    + ai.chatProviderName() + ") - Stage 2 needs a chat key");
            return out;
        }
        Map<String, ResumeExtractionEntity> resumes = byResumeKey(latestSeekerResumes());
        Map<String, List<String>> chunkCache = new LinkedHashMap<>();
        Map<String, List<double[]>> vectorCache = new LinkedHashMap<>();
        int tp = 0, fp = 0, fn = 0, tn = 0;
        boolean interrupted = false;
        List<Object> rows = new ArrayList<>();

        for (LabelledCase c : cases) {
            ResumeExtractionEntity ex = resumes.get(c.resumeKey());
            if (ex == null || ex.extractedText == null || ex.extractedText.isBlank()) {
                continue;
            }
            List<String> chunks = chunkCache.computeIfAbsent(c.resumeKey(),
                    k -> TextChunker.chunkBody(ex.extractedText, false));
            if (!vectorCache.containsKey(c.resumeKey())) {
                Optional<List<double[]>> got = embedWithRetry(chunks);
                if (got.isEmpty() || got.get().size() != chunks.size()) {
                    continue;
                }
                vectorCache.put(c.resumeKey(), got.get());
            }
            SemanticMatchService.SkillForms forms =
                    scoreForms(chunks, vectorCache.get(c.resumeKey()), c.phrase());
            if (forms.failed) {
                continue;
            }
            SemanticMatchService.SkillForm active = activeForm(forms);
            if (active == null) {
                continue;
            }
            boolean candidate = active.bestChunkCosine >= props.getCandidateThreshold();
            // The same accept rule the scoring path uses: verify, then require a quote.
            boolean rescued = false;
            String evidence = null;
            String verifyError = null;
            if (candidate) {
                // Space the calls out; a burst is what drew the 503s and the 429.
                if (!paceQuietly()) {
                    // Cancelled mid-sweep: stop asking and report what we have.
                    interrupted = true;
                    break;
                }
                Map<String, SkillVerifier.Verification> verdicts = verifier.verify(
                        List.of(new SkillVerifier.Candidate(c.phrase(),
                                chunks.get(active.bestChunkIndex), active.bestChunkCosine)));
                SkillVerifier.Verification v = verdicts.get(c.phrase());
                if (v != null && v.supported()) {
                    rescued = true;
                    evidence = v.evidence();
                } else if (v != null) {
                    // Why not: the transport reason ("HTTP 503 (chat)") or the
                    // model's own answer ("model said no", "quote not found in resume").
                    verifyError = v.reason();
                } else {
                    // No row at all: the whole batch failed. The verifier knows why.
                    String why = verifier.lastBatchReason();
                    verifyError = why == null ? "model did not answer for this skill" : why;
                }
            }
            if (rescued && c.expected()) {
                tp++;
            } else if (rescued) {
                fp++;
            } else if (c.expected()) {
                fn++;
            } else {
                tn++;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("resume", c.resumeKey());
            row.put("phrase", c.phrase());
            row.put("expected", c.expected());
            row.put("bestChunkCosine", round4(active.bestChunkCosine));
            row.put("candidate", candidate);
            row.put("rescued", rescued);
            row.put("evidence", evidence);
            // Only set when the skill WAS a candidate and was not rescued; a
            // skill below the gate never asked the model, so there is no error.
            row.put("verifyError", verifyError);
            rows.add(row);
        }

        out.put("available", true);
        if (interrupted) {
            out.put("interrupted", true);
        }
        out.put("cases", rows.size());
        out.put("tp", tp);
        out.put("fp", fp);
        out.put("fn", fn);
        out.put("tn", tn);
        out.put("precision", round4(safeDivide(tp, tp + fp)));
        out.put("recall", round4(safeDivide(tp, tp + fn)));
        out.put("rows", rows);
        return out;
    }

    private static double safeDivide(int a, int b) {
        return b == 0 ? 0.0 : (double) a / b;
    }

    // ---------------------------------------------------------- leakage check

    /**
     * Proves the embedding cache actually saves quota: a text is embedded, then
     * the same text is embedded again (and a combined call is made), and the
     * upstream call ceiling is reported. Expected: the second pass adds none.
     */
    private Map<String, Object> leakageCheck() {
        Map<String, Object> out = new LinkedHashMap<>();
        String probe = "cache probe " + java.util.UUID.randomUUID();
        out.put("cachedBeforeFirstCall", ai.hasCachedEmbedding(probe));
        embedWithRetry(List.of(probe));
        out.put("cachedAfterFirstCall", ai.hasCachedEmbedding(probe));
        int before = ai.providerEmbeddingCalls();
        Optional<List<double[]>> second = embedWithRetry(List.of(probe));
        int again = ai.providerEmbeddingCalls() - before;
        out.put("upstreamCallsSecondTime", again);
        out.put("cacheWorking", second.isPresent() && again == 0);
        return out;
    }

    // ---------------------------------------------------------- unrelated jobs

    /** A built-in job that no demo seeker could plausibly hold. */
    record UnrelatedJob(String title, String text, List<String> skills) {
    }

    /** Eight plainly-unrelated job ads: two sentences and four skills each. */
    static final List<UnrelatedJob> UNRELATED_JOBS = List.of(
            new UnrelatedJob("Registered Nurse",
                    "Provide direct patient care on a busy medical-surgical ward, administer medication, "
                            + "monitor vital signs and coordinate with physicians on care plans. "
                            + "Maintain accurate clinical documentation and support patients and families through discharge.",
                    List.of("Patient Care", "Medication Administration", "Clinical Documentation", "Triage")),
            new UnrelatedJob("Truck Driver",
                    "Drive a long-haul articulated truck on scheduled interstate routes, completing pre-trip "
                            + "inspections and keeping an accurate electronic logbook. "
                            + "Load and secure freight safely and deliver on time while meeting fatigue-management rules.",
                    List.of("CDL Class A License", "Route Planning", "Vehicle Inspection", "Load Securing")),
            new UnrelatedJob("Welder",
                    "Fabricate and repair steel structures using MIG and TIG welding on shop and site work. "
                            + "Read engineering drawings, prepare joints and inspect finished welds for defects.",
                    List.of("MIG Welding", "TIG Welding", "Blueprint Reading", "Metal Fabrication")),
            new UnrelatedJob("Pastry Chef",
                    "Run the pastry section of a busy restaurant, producing breads, laminated doughs and "
                            + "plated desserts to a consistent standard. "
                            + "Manage stock rotation, cost recipes and keep the kitchen compliant with food-safety rules.",
                    List.of("Baking", "Cake Decorating", "Food Safety", "Menu Costing")),
            new UnrelatedJob("Primary School Teacher",
                    "Teach a Year 3 class across the national curriculum, planning differentiated lessons and "
                            + "assessing progress against learning objectives. "
                            + "Manage classroom behaviour and communicate regularly with parents and carers.",
                    List.of("Lesson Planning", "Classroom Management", "Student Assessment", "Curriculum Design")),
            new UnrelatedJob("Accountant",
                    "Prepare monthly management accounts, reconcile balance-sheet accounts and support the "
                            + "year-end audit. "
                            + "Maintain the fixed-asset register and file accurate VAT returns on schedule.",
                    List.of("Financial Reporting", "Bookkeeping", "Tax Compliance", "Auditing")),
            new UnrelatedJob("Hairdresser",
                    "Cut, colour and style hair for a varied clientele in a busy salon, advising on aftercare "
                            + "and retail products. "
                            + "Keep tools sterilised and the station clean to salon hygiene standards.",
                    List.of("Hair Cutting", "Colouring", "Customer Service", "Salon Hygiene")),
            new UnrelatedJob("Veterinary Assistant",
                    "Support veterinarians during consultations and surgery, restraining animals safely and "
                            + "preparing instruments. "
                            + "Clean kennels, feed inpatients and explain aftercare to pet owners.",
                    List.of("Animal Handling", "Veterinary Care", "Kennel Management", "Client Communication"))
    );

    // ------------------------------------------------------------------ inputs

    /** Latest extraction per seeker. Package-private so the stage-2 test can replace it. */
    List<SeekerResume> latestSeekerResumes() {
        List<SeekerResume> out = new ArrayList<>();
        List<UserEntity> seekers = userRepo.findByRole(Role.SEEKER);
        seekers.sort(Comparator.comparing(u -> u.email == null ? "" : u.email));
        for (UserEntity u : seekers) {
            ResumeEntity resume = resumeRepo.findFirstBySeekerId(u.id).orElse(null);
            if (resume == null) {
                continue;
            }
            ResumeVersionEntity version = resume.activeVersionId != null
                    ? versionRepo.findById(resume.activeVersionId).orElse(null)
                    : null;
            if (version == null) {
                version = versionRepo.findFirstByResumeIdOrderByVersionNumberDesc(resume.id).orElse(null);
            }
            if (version == null) {
                continue;
            }
            ResumeExtractionEntity ex =
                    extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(version.id).orElse(null);
            if (ex == null) {
                continue;
            }
            out.add(new SeekerResume(u.email, u.displayName, ex));
        }
        return out;
    }

    /** Small helper so the optional-returning embed call reads cleanly above. */
    Optional<List<double[]>> embed(List<String> texts) {
        return matcher.embedBatch(texts);
    }

    /**
     * Embed with retry on HTTP 429 only.
     *
     * <p>A real run lost 8 of 20 cases to the free tier's rate limit, and the
     * old code gave up on the first 429 with the useless reason
     * "embed-failed". 429 is transient; a bad key or a malformed request is not,
     * so everything else fails immediately and is reported with its real cause
     * ({@link #embedFailureReason()}).</p>
     */
    Optional<List<double[]>> embedWithRetry(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return Optional.of(List.of());
        }
        if (sweepAbortReason != null) {
            return Optional.empty();
        }
        List<double[]> out = new ArrayList<>(texts.size());
        for (int from = 0; from < texts.size(); from += EMBED_BATCH) {
            List<String> slice = texts.subList(from, Math.min(from + EMBED_BATCH, texts.size()));
            Optional<List<double[]>> part = embedSlice(slice);
            if (part.isEmpty()) {
                if (sweepAbortReason == null) {
                    sweepAbortReason = embedFailureReason();
                }
                return Optional.empty();
            }
            out.addAll(part.get());
        }
        return Optional.of(out);
    }

    /** One chunk of texts, retried while the failure is a 429. */
    private Optional<List<double[]>> embedSlice(List<String> slice) {
        long wait = retryBaseMs();
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            ai.resetFailures();
            embedCalls.incrementAndGet();
            Optional<List<double[]>> got = embed(slice);
            if (got.isPresent()) {
                return got;
            }
            int status = AiFailureRecorder.statusOf(ai.lastEmbedFailure());
            if (status != 429 || attempt == MAX_ATTEMPTS) {
                return Optional.empty();
            }
            long sleepFor = Math.min(retryAfterMillis(ai.lastEmbedFailure(), wait), RETRY_MAX_WAIT_MS);
            sleepFor = Math.max(0L, Math.min(sleepFor, RETRY_MAX_WAIT_MS));
            retries.incrementAndGet();
            org.slf4j.LoggerFactory.getLogger(SemanticCalibrationService.class)
                    .warn("semantic calibration: embed rate-limited (429), attempt {}/{} failed, "
                            + "retrying in {} ms", attempt, MAX_ATTEMPTS, sleepFor);
            try {
                sleepMillis(sleepFor);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            wait = Math.min(wait * 2, RETRY_MAX_WAIT_MS);
        }
        return Optional.empty();
    }

    /** The real reason the last embed attempt failed - never a bare "embed-failed". */
    String embedFailureReason() {
        if (sweepAbortReason != null) {
            return sweepAbortReason;
        }
        String reason = ai.lastEmbedFailure();
        return reason == null || reason.isBlank() ? "embedding provider returned no vectors" : reason;
    }

    /** "Retry-After: 5" (seconds) if the provider sent one, else the given fallback. */
    static long retryAfterMillis(String reason, long fallbackMs) {
        if (reason == null) {
            return fallbackMs;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)retry[- ]?after[^0-9]{0,3}(\\d+)")
                .matcher(reason);
        if (m.find()) {
            try {
                long seconds = Long.parseLong(m.group(1));
                return Math.max(0L, Math.min(seconds * 1000L, RETRY_MAX_WAIT_MS));
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return fallbackMs;
    }

    private Map<String, Object> callCounts() {
        Map<String, Object> c = new LinkedHashMap<>();
        // Provider calls this sweep. Cache hits are free and excluded; a retried
        // 429 counts twice, because it cost quota twice.
        c.put("embeddingCalls", ai.providerEmbeddingCalls() - providerCallsAtStart);
        c.put("embedAttempts", embedCalls.get());
        // Provider chat calls this sweep (cache hits and failed batches excluded),
        // not since JVM start - the sweep is what the report is about.
        c.put("chatCalls", ai.chatCalls() - chatCallsAtStart);
        c.put("retries", retries.get());
        c.put("chatConfigured", ai.isChatConfigured());
        c.put("pacedChatGaps", pacedChatGaps.get());
        c.put("calibrationChatGapMs", props.getCalibrationChatGapMs());
        return c;
    }

    private Map<String, Object> thresholds() {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("floor", props.getFloor());
        t.put("ceil", props.safeCeil());
        t.put("candidateThreshold", props.getCandidateThreshold());
        t.put("docTopK", props.getDocTopK());
        t.put("maxCandidates", props.getMaxCandidates());
        t.put("hybridWeight", props.getHybridWeight());
        t.put("provisional", props.isProvisional());
        return t;
    }
}
