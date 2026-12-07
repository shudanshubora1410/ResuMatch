package com.resumatch.semantic;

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

/**
 * Builds the calibration table behind {@code GET /api/admin/semantic/calibration}.
 *
 * <p>It answers one question: <em>where do the thresholds actually belong?</em>
 * Two halves:</p>
 * <ol>
 *   <li><b>Real pairs</b> — every seeker's latest resume against every OPEN job
 *       (capped), with raw document cosine and, for each job skill, the best and
 *       mean chunk cosine per query form.</li>
 *   <li><b>Labelled cases</b> — hand-written paraphrases the demo resumes do
 *       imply ("relational database design" for MySQL schema work) marked
 *       {@code expected=true}, and clearly unrelated phrases (Baking, Welding)
 *       marked {@code expected=false}. These are the only cases where "should
 *       this be rescued?" has a known answer, so they drive the threshold
 *       suggestion.</li>
 * </ol>
 *
 * <p>Everything goes through {@code AiService}, so repeated runs on the same
 * resumes are served from the bounded LRU cache.</p>
 */
@Service
public class SemanticCalibrationService {

    /** Upper bound on resume x job pairs, so one call cannot burn the whole quota. */
    static final int MAX_PAIRS = 60;
    /** Skills per job we are willing to probe (batched, but still bounded). */
    static final int MAX_SKILLS_PER_JOB = 12;

    private final UserRepository userRepo;
    private final ResumeRepository resumeRepo;
    private final ResumeVersionRepository versionRepo;
    private final ResumeExtractionRepository extractionRepo;
    private final JobPostingRepository jobRepo;
    private final JobSkillRepository jobSkillRepo;
    private final AliasIndexService aliasIndexService;
    private final SemanticMatchService matcher;
    private final SemanticProperties props;

    public SemanticCalibrationService(UserRepository userRepo,
                                      ResumeRepository resumeRepo,
                                      ResumeVersionRepository versionRepo,
                                      ResumeExtractionRepository extractionRepo,
                                      JobPostingRepository jobRepo,
                                      JobSkillRepository jobSkillRepo,
                                      AliasIndexService aliasIndexService,
                                      SemanticMatchService matcher,
                                      SemanticProperties props) {
        this.userRepo = userRepo;
        this.resumeRepo = resumeRepo;
        this.versionRepo = versionRepo;
        this.extractionRepo = extractionRepo;
        this.jobRepo = jobRepo;
        this.jobSkillRepo = jobSkillRepo;
        this.aliasIndexService = aliasIndexService;
        this.matcher = matcher;
        this.props = props;
    }

    /** One resume of one seeker, ready to score. */
    private record SeekerResume(String email, String name, ResumeExtractionEntity extraction) {
    }

    /** Everything the endpoint returns. */
    public Map<String, Object> report() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thresholds", thresholds());
        out.put("queryTemplates", SemanticMatchService.BUILT_IN_QUERY_TEMPLATES);
        out.put("activeQueryTemplate", props.getSkillQueryTemplate());

        List<SeekerResume> resumes = latestSeekerResumes();
        out.put("resumes", resumes.size());

        List<Object> pairs = realPairs(resumes);
        out.put("pairs", pairs);

        List<LabelledCase> labelled = labelledCases();
        out.put("labelled", labelledReport(labelled));
        out.put("summary", summary(labelled));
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
                String text = sr.extraction().extractedText;
                if (text == null || text.isBlank()) {
                    continue;
                }
                List<String> chunks = TextChunker.chunkBody(text, false);
                if (chunks.isEmpty()) {
                    continue;
                }
                List<double[]> chunkVectors = matcher.embedChunks(chunks);
                if (chunkVectors == null || chunkVectors.size() != chunks.size()) {
                    pairs.add(errorPair(sr, job, "embed-failed"));
                    continue;
                }
                Map<String, Object> pair = new LinkedHashMap<>();
                pair.put("seekerEmail", sr.email());
                pair.put("seekerName", sr.name());
                pair.put("jobTitle", job.title);
                pair.put("jobId", job.id);
                pair.put("chunkCount", chunks.size());
                pair.put("docSimilarityRaw", documentCosine(chunkVectors, jobText));
                pair.put("docSimilarityScaled", scaled(pair.get("docSimilarityRaw")));
                pair.put("skills", skillRows(sr, job, skills, chunks, chunkVectors));
                pairs.add(pair);
            }
        }
        return pairs;
    }

    private Object errorPair(SeekerResume sr, JobPostingEntity job, String reason) {
        Map<String, Object> pair = new LinkedHashMap<>();
        pair.put("seekerEmail", sr.email());
        pair.put("jobTitle", job.title);
        pair.put("jobId", job.id);
        pair.put("error", reason);
        return pair;
    }

    private Object scaled(Object raw) {
        if (!(raw instanceof Number n)) {
            return null;
        }
        return Math.round(matcher.calibrate(n.doubleValue()) * 10.0) / 10.0;
    }

    private Object documentCosine(List<double[]> chunkVectors, String jobText) {
        double[] resumeVector = VectorMath.mean(chunkVectors);
        if (resumeVector == null) {
            return null;
        }
        String capped = jobText.length() > SemanticMatchService.MAX_JOB_TEXT_CHARS
                ? jobText.substring(0, SemanticMatchService.MAX_JOB_TEXT_CHARS)
                : jobText;
        Optional<List<double[]>> embedded = null;
        try {
            embedded = embed(List.of(capped));
        } catch (RuntimeException ignored) {
            // handled below
        }
        if (embedded == null || embedded.isEmpty() || embedded.get().isEmpty()) {
            return null;
        }
        double cos = VectorMath.cosine(resumeVector, embedded.get().get(0));
        return Math.round(cos * 10000.0) / 10000.0;
    }

    private List<Object> skillRows(SeekerResume sr, JobPostingEntity job, List<JobSkillEntity> skills,
                                   List<String> chunks, List<double[]> chunkVectors) {
        List<Object> rows = new ArrayList<>();
        if (skills == null || skills.isEmpty()) {
            return rows;
        }
        // Rule-engine exact match for each skill, exactly as CompanyScoreService decides it.
        AliasIndex.SkillScan scan = aliasIndexService.get().scan(sr.extraction().extractedText);
        int limit = Math.min(skills.size(), MAX_SKILLS_PER_JOB);
        for (int i = 0; i < limit; i++) {
            JobSkillEntity js = skills.get(i);
            if (js.rawSkillText == null || js.rawSkillText.isBlank()) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("skill", js.rawSkillText);
            row.put("importance", js.importance == null ? null : js.importance.name());
            row.put("exactMatched", exactMatch(js, scan, sr.extraction().extractedText));

            SemanticMatchService.SkillForms forms =
                    matcher.scoreSkillForms(chunks, chunkVectors, js.rawSkillText);
            if (forms.failed) {
                row.put("error", "embed-failed");
                rows.add(row);
                continue;
            }
            // Headline numbers come from the configured template; the three
            // built-in forms are reported in full underneath.
            SemanticMatchService.SkillForm active = activeForm(forms);
            row.put("bestChunkCosine", active == null ? null : active.bestChunkCosine);
            row.put("meanChunkCosine", active == null ? null : active.meanChunkCosine);
            row.put("margin", active == null ? null : active.margin);
            row.put("bestChunkSnippet", active == null ? null : active.bestChunkSnippet);
            row.put("wouldRescue", active == null ? null : active.wouldRescue);
            List<Object> formsOut = new ArrayList<>();
            for (SemanticMatchService.SkillForm f : forms.byForm) {
                Map<String, Object> fo = new LinkedHashMap<>();
                fo.put("template", f.template);
                fo.put("query", f.query);
                fo.put("bestChunkCosine", f.bestChunkCosine);
                fo.put("meanChunkCosine", f.meanChunkCosine);
                fo.put("margin", f.margin);
                fo.put("bestChunkSnippet", f.bestChunkSnippet);
                fo.put("wouldRescue", f.wouldRescue);
                formsOut.add(fo);
            }
            row.put("forms", formsOut);
            rows.add(row);
        }
        return rows;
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

    private Map<String, ResumeExtractionEntity> byResumeKey(List<SeekerResume> resumes) {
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
            List<double[]> vectors = vectorCache.computeIfAbsent(c.resumeKey(),
                    k -> matcher.embedChunks(chunks));
            if (vectors == null) {
                row.put("error", "embed-failed");
                out.add(row);
                continue;
            }
            SemanticMatchService.SkillForms forms = matcher.scoreSkillForms(chunks, vectors, c.phrase());
            if (forms.failed) {
                row.put("error", "embed-failed");
                out.add(row);
                continue;
            }
            SemanticMatchService.SkillForm active = activeForm(forms);
            row.put("bestChunkCosine", active == null ? null : active.bestChunkCosine);
            row.put("meanChunkCosine", active == null ? null : active.meanChunkCosine);
            row.put("margin", active == null ? null : active.margin);
            row.put("bestChunkSnippet", active == null ? null : active.bestChunkSnippet);
            List<Object> formsOut = new ArrayList<>();
            for (SemanticMatchService.SkillForm f : forms.byForm) {
                Map<String, Object> fo = new LinkedHashMap<>();
                fo.put("template", f.template);
                fo.put("bestChunkCosine", f.bestChunkCosine);
                fo.put("meanChunkCosine", f.meanChunkCosine);
                fo.put("margin", f.margin);
                formsOut.add(fo);
            }
            row.put("forms", formsOut);
            out.add(row);
        }
        return out;
    }

    // ----------------------------------------------------------------- summary

    /**
     * For each query form: every candidate threshold, and the best one by
     * accuracy. A threshold T rescues a case when {@code best >= T} (the margin
     * test is reported separately because it shifts the operating point).
     */
    private List<Object> summary(List<LabelledCase> cases) {
        Map<String, List<double[]>> observations = new LinkedHashMap<>();
        for (String template : SemanticMatchService.BUILT_IN_QUERY_TEMPLATES) {
            observations.put(template, new ArrayList<>());
        }
        // Recompute against cached embeddings; cheap on a second call.
        List<Object> labelled = labelledReport(cases);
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

    // ------------------------------------------------------------------ inputs

    private List<SeekerResume> latestSeekerResumes() {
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
    private Optional<List<double[]>> embed(List<String> texts) {
        return matcher.embedBatch(texts);
    }

    private Map<String, Object> thresholds() {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("floor", props.getFloor());
        t.put("ceil", props.safeCeil());
        t.put("skillThreshold", props.getSkillThreshold());
        t.put("skillMargin", props.getSkillMargin());
        t.put("hybridWeight", props.getHybridWeight());
        return t;
    }
}
