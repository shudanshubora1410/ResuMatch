# Phase 2 — semantic (embedding) scoring notes

Companion to the README's *Hybrid score* section. Written for whoever tunes this
next; everything here is reproducible without guessing.

---

## 1. What changed, in one screen

| Layer | Before | After |
|---|---|---|
| `ai/AiProvider` | `embed(text)` only | + `embedBatch(List<String>)` (default loops `embed`) |
| `ai/GeminiProvider` | `embedContent`, no task hint | `batchEmbedContents` with `taskType=SEMANTIC_SIMILARITY` + `outputDimensionality` |
| `ai/AiService` | per-text cache for single embeds | `embedBatch` reuses the same SHA-256 cache; only *uncached* texts go upstream |
| `com.resumatch.semantic` | — | `TextChunker`, `VectorMath`, `SemanticProperties`, `SemanticResult`, `SkillQuery`, `SemanticMatchService`, `HybridScoreService` |
| `CompanyScoreEntity` | `total_score` | + `rule_score`, `semantic_score`, `semantic_available` (all nullable) |
| `CompanyScoreService` | rule engine | **untouched** — only `ScoreOutput` gained 4 fields |
| `ApplicationService` | rule → store | rule → semantic → hybrid → explanation/recommendations → store |
| API | `totalScore` | + `ruleScore`, `semanticScore`, `semanticAvailable`, `semanticMatches` |
| `semantic/SkillVerifier` | — | Stage 2: one batched chat call verifies candidates, evidence must be a verbatim quote |
| `semantic/SemanticMatchService` | best-chunk rescue on cosine | top-K document pooling; retrieve -> verify; rescue only on a verified quote |
| `ai/AiFailureRecorder` | (`Optional.empty()`, reason in the log only) | last chat/embed failure with HTTP status, surfaced in the calibration report |

`total_score` still holds the number everything sorts and filters on; it is now
the hybrid when semantic data exists and the rule score otherwise.

---

## 2. Where the numbers live

Single source of truth: `semantic/SemanticProperties.java`, bound to
`resumatch.semantic.*` and every field overridable by env var.

| Constant | Field | Env | Default |
|---|---|---|---|
| `W` | `hybridWeight` | `SEMANTIC_HYBRID_WEIGHT` | 0.30 |
| `FLOOR` | `floor` | `SEMANTIC_FLOOR` | 0.77 |
| `CEIL` | `ceil` | `SEMANTIC_CEIL` | 0.85 |
| `DOC_TOP_K` | `docTopK` | `SEMANTIC_DOC_TOP_K` | 3 |
| `CANDIDATE_THRESHOLD` | `candidateThreshold` | `SEMANTIC_CANDIDATE_THRESHOLD` | 0.75 |
| `MAX_CANDIDATES` | `maxCandidates` | `SEMANTIC_MAX_CANDIDATES` | 8 |
| `VERIFY_TIMEOUT` | `verifyTimeoutSeconds` | `SEMANTIC_VERIFY_TIMEOUT_SECONDS` | 20 |
| `VERIFY_CACHE` | `verifyCacheEntries` | `SEMANTIC_VERIFY_CACHE_ENTRIES` | 500 |
| `RETRY_BASE_MS` | `retryBaseMs` | `SEMANTIC_RETRY_BASE_MS` | 2000 |
| `CALIBRATION_CHAT_GAP_MS` | `calibrationChatGapMs` | `SEMANTIC_CALIBRATION_CHAT_GAP_MS` | 7000 |
| `COMPARE_TEMPLATES` | `calibrationCompareTemplates` | `SEMANTIC_COMPARE_TEMPLATES` | false |
| query form | `skillQueryTemplate` | `SEMANTIC_SKILL_QUERY_TEMPLATE` | `{skill}` |
| `SEMANTIC_CREDIT` | `semanticCredit` | `SEMANTIC_CREDIT` | 0.60 |
| `DOC_WEIGHT` | `docWeight` | `SEMANTIC_DOC_WEIGHT` | 0.40 |
| `COVERAGE_WEIGHT` | `coverageWeight` | `SEMANTIC_COVERAGE_WEIGHT` | 0.60 |
| on/off | `enabled` | `SEMANTIC_ENABLED` | true |

**Status of these values: PROVISIONAL.** Every number above comes from ONE real
`gemini-embedding-001` run (28 resume/job pairs, 20 labelled cases) plus the
reasoning in §2c. They are placeholders, not calibrations - the code comments,
the README and `.env.example` all say so. To replace them, run the calibration
endpoint on your own key and resumes (§2b).

---

## 2a. Why the matcher changed after real-embedding testing

Three problems showed up the first time this ran against real Gemini
embeddings. They are recorded because each fix is deliberate and easy to undo by
accident.

**1. "Baking" was semantically supported by a Java resume.** With
`SKILL_THRESHOLD=0.65` a skill was rescued on best-chunk cosine alone, and
unrelated phrases scored 0.69–0.74. The first fix was a threshold raise to 0.78
plus a **margin rule** (best chunk must beat the mean chunk cosine by 0.05).
**That margin rule has since been removed** - it rejected every true paraphrase
on the real run, and cosine cannot separate the classes at all. See §2c for the
measurements and the two-stage replacement. The `spread` value (`best - mean`)
is still reported by the calibration endpoint for diagnosis, but nothing decides
anything on it.

**2. The snippet for all four false positives was the resume header.** The old
chunker was a fixed 1,200-character window, so the name / email / phone block at
the top became one chunk and outranked real content. Fixed by stripping contact
lines (email, phone, URL, `@handle`, "Phone: …" style labels) and the identity
line before chunking, then grouping whole bullets into 200–450-character
chunks, preferring summary / experience / projects / skills. Snippets go through
`TextChunker.snippet`, which strips contact details again and cuts at a word
boundary at 140 characters.

**3. Document similarity was compressed.** FLOOR 0.55 meant an unrelated
resume/job pair (raw 0.71) scaled to ~55 and the hybrid came out *higher* than
the rule score. FLOOR moved to 0.70 / CEIL 0.86 at that point, then to
0.76 / 0.87 with top-K pooling (§2c), and to 0.77 / 0.85 once the third real
run measured the bands (§2d). `HybridScoreService` also emits a DEBUG
line when the hybrid beats the rule score by more than 15 points, which is the
signature of this failure.

---

## 2b. Calibration workflow

`GET /api/admin/semantic/calibration` exists so these numbers can be derived
instead of guessed. It is disabled unless `SEMANTIC_CALIBRATION=true` and returns
404 when off (it should not advertise itself), and requires the ADMIN role.

```bash
SEMANTIC_CALIBRATION=true GEMINI_API_KEY=... AI_EMBEDDING_PROVIDER=gemini \
  java -jar target/resumatch.jar
# log in as admin in a browser, reuse that cookie jar:
curl -b cookies.txt -s localhost:8080/api/admin/semantic/calibration | jq . > calib.json
```

What comes back:

| Block | Meaning |
|---|---|
| `pairs[]` | every seeker's latest resume × every OPEN job, capped at 60. `docTopKRaw` and `docMeanPoolRaw` are the two document numbers; `skills[]` carries `exactMatched` and, per query form, `bestChunkCosine` / `meanChunkCosine` / `spread` / `candidate` |
| `unrelatedPairs[]` | the same resumes against eight built-in unrelated job ads (Registered Nurse, Truck Driver, Welder, Pastry Chef, Primary School Teacher, Accountant, Hairdresser, Veterinary Assistant), each with 4 skills. These are the negative control - without them "related" was just "the only jobs we had" |
| `labelled[]` | 20 hand-written cases built from the demo resumes. 10 paraphrases the resume implies (`expected=true`) and 10 unrelated (`expected=false`) |
| `summary.retrievalPerTemplate[]` | per query form: the threshold `T` that best separates `true` from `false` on cosine alone, and how many of the 20 it gets right. Historical interest only - see §2c for why no such threshold works |
| `summary.documentSimilarity` | related vs unrelated document cosines for both pooling methods (`min`/`median`/`max`) plus `suggestedFloor` (unrelated 95th percentile) and `suggestedCeil` (related 90th percentile) |
| `stage2` | the labelled cases run end to end through retrieval + verification: `tp`/`fp`/`fn`/`tn`, `precision`, `recall`, and per case `candidate`, `rescued`, `evidence`. Skipped with an explicit reason when no chat key is configured |
| `leakage` | proof the embedding cache works: the same probe text is embedded twice and the second pass must make 0 upstream calls |
| `calls` | `embeddingCalls` (provider calls), `embedAttempts` (including retries), `chatCalls`, `retries` |

Reading it:

1. **FLOOR**: take `summary.documentSimilarity.suggestedFloor` (the unrelated
   95th percentile of `docTopKRaw`) and round up a little. **CEIL**:
   `suggestedCeil` (the related 90th percentile). If the unrelated and related
   ranges overlap heavily, the corpus is too small or the embeddings are too
   anisotropic for this job - lower `W` rather than squeezing the window.
2. **CANDIDATE_THRESHOLD**: it only nominates candidates for the chat model, so
   err low-ish - a candidate that is verified and rejected costs one prompt line,
   a candidate that is never retrieved is invisible. Read `stage2.precision` and
   `stage2.recall` at the current value before moving it.
3. Read `labelled[]` / `stage2.rows` directly rather than trusting
   `bestThreshold`: on a small corpus the optimum is a narrow spike and the
   "best" threshold can be one that merely gets 15/20.
4. Re-run and confirm unrelated jobs land near 0 on `docSimilarityScaled` and
   strong matches near 100.

The endpoint reuses the embedding cache, so a second call is nearly free -
`leakage.cacheWorking` should be `true` on every call after the first.

---

## 2c. What the second real run changed (28 pairs, 20 labelled cases)

The margin fix from §2a was validated against a handful of pairs. A full pass -
28 resume/job pairs, 20 labelled cases, `gemini-embedding-001` - produced four
findings that reshaped the matcher. All numbers below are measured, not
estimated; everything that follows from them is marked PROVISIONAL in code.

**1. The margin rule rejected every true paraphrase.** Real positive margins
(cos(best chunk) - mean chunk cosine) were **0.005-0.035**. `SKILL_MARGIN` was
0.05. So the rule that was added to stop "Baking" was also rejecting essentially
every genuine paraphrase - it was not trading recall for precision, it was
trading recall for nothing. **The margin is deleted**, property and all.
The calibration endpoint still reports the number as `spread` because it is
useful diagnostics, but no decision reads it.

**2. Skill cosine cannot separate the classes at all.** Measured best-chunk
cosines:

| Group | Range |
|---|---|
| paraphrase positives ("implies it, does not say it") | 0.756-0.811 |
| literally present | 0.713-0.814 |
| unrelated (Baking, Welding, Truck Driving, ...) | 0.692-0.762 |

The ranges overlap. No single threshold separates them, and the calibration
endpoint's `summary.retrievalPerTemplate[].bestThreshold` was a narrow spike at
15/20 - which is why the notes now tell you to read `labelled[]` and
`stage2.rows` instead of trusting it. **Conclusion: cosine is good at finding
plausible excerpts and bad at deciding whether they count.** Hence two stages -
retrieval nominates, a chat model verifies.

**3. Document similarity was resume-length dependent.** Mean pooling (average
all chunk vectors, then cosine with the job) gave:

| Resume | Job | Raw cosine |
|---|---|---|
| 3-chunk resumes | unrelated Pastry Chef | 0.746-0.761 |
| 14-chunk resume | unrelated Pastry Chef | **0.789** |
| any | related (Java/backend) | 0.79-0.88 |

A longer resume's mean vector drifts toward *everything*: averaging more chunks
washes out the ones that matter and leaves the common tone. That is why a
14-chunk resume looked as related to a pastry job as a real match did.
**Fixed by top-K pooling**: `docSimilarityRaw` is now the mean of the top
`DOC_TOP_K` (3) chunk-to-job cosines, which asks "does anything in this resume
match this job?" instead of "on average does this resume sound like this job?".
The plain mean is still computed and reported as `docSimilarityMeanPool`, so the
comparison stays visible in every payload - it just no longer drives the score.
A resume with fewer than K chunks falls back to using all of them.

**4. 8 of 20 labelled cases reported "embed-failed" and nothing else.** Almost
certainly free-tier HTTP 429. That string told nobody anything: it could have
been a rate limit, a bad key, a network drop or a timeout, each with a different
fix. Two changes:

* `AiFailureRecorder` - providers now report *why* they gave up (HTTP status, or
  the exception class), and the calibration sweep reports it per case instead of
  a bare `embed-failed`. Diagnostics only; the scoring path never depends on it.
* The sweep retries **429 only**, up to three tries, exponential backoff
  honouring `Retry-After` (capped at 60 s), with the first step configurable via
  `SEMANTIC_RETRY_BASE_MS`. A 400 or a bad key still fails immediately - those
  are not transient. If a whole slice still fails, the sweep aborts and reports
  the same reason for the rest rather than burning three calls per pair on a
  quota that is plainly gone.

### The method now

```
docSimilarity = clamp((mean(topK(chunk-to-job cosines)) - FLOOR) / (CEIL - FLOOR)) * 100

for each skill not exactly matched:
  best = max cosine(skill query, chunk)          # Stage 1: retrieve
  if best < CANDIDATE_THRESHOLD: not supported
  else: candidate (best first, at most MAX_CANDIDATES)

one chat call for all candidates                 # Stage 2: verify
  -> [{"skill","supported","evidence"}]  (JSON only, temperature 0, 20 s timeout)
  accepted only if supported == true
    AND evidence is a case-insensitive substring of the excerpt shown
```

Rescued skills keep `SEMANTIC_CREDIT`, and the UI and recommendation line show
the **verified quote**, not the chunk opening. Verdicts are cached in a bounded
LRU keyed by `SHA-256(skill + excerpt)`, so What-if and re-scoring cost nothing.
If verification cannot happen - no chat key, timeout, HTTP error, unparseable
JSON - **nothing is rescued** and a WARN records the reason without the prompt
text; the document score is still returned. Wrong in that direction costs a
suggestion; wrong in the other direction credits a skill the user does not have.

### Cost

One application now makes 1 embedding batch (unchanged) plus **at most one** chat
call, and none at all when every skill is either exactly matched or below
`CANDIDATE_THRESHOLD`. That is the deliberate trade: the chat call only happens
when cosine found something worth reading.

---

## 2d. Hardening after a real run where Stage 2 rescued nothing

The third real run produced a clean set of numbers and one hard failure. The
numbers moved the thresholds; the failure was a transport problem, not a
matching problem.

**1. The verifier never succeeded - the chat API was being hammered.** The
calibration sweep sent its Stage-2 verification calls in a burst: **about eight
chat calls in two seconds**, answered with **HTTP 503 "high demand" eight times**
and then one **429**. Nothing retried and nothing paced, so Stage 2 rescued
**0 of 10** skills. The same prompts succeed a few seconds later, which is what
makes this a transport story: a rate-limited free tier treated as if it were a
matching failure. Two fixes, one per side:

* **Retry with backoff in both chat providers** (`GeminiProvider`,
  `GroqProvider`, and the Gemini embedding paths). 429, 500, 503 and
  connect/read timeouts are retried up to **3 times**, waiting **2 s, 4 s,
  8 s** plus 0-25% jitter; a provider's `Retry-After` is honoured verbatim but
  capped at **15 s**. 400, 401 and 403 are **never** retried - they fail
  identically forever and only burn the quota we are already out of. When the
  retries run out, the existing fallback to the other provider still applies.
  See `RetryPolicy`.
* **Pacing in the calibration sweep.** Stage-2 chat calls are now spaced at
  least `calibration-chat-gap-ms` apart (**7000 ms** by default, 0 in tests).
  Only the sweep paces: production makes one verification call per application,
  and overlapping applications are absorbed by the retry policy above rather
  than by a sleep in a request the user is waiting on.

**2. "0 of 10 rescued" now says why.** Every Stage-2 row that was a candidate
and was not rescued carries a `verifyError`: `"HTTP 503 (chat)"` (transport),
`"unusable JSON"` (the model answered, unparseably), `"quote not found in
resume"` (the model invented its evidence), `"model said no"`, or
`"no evidence quoted"`. `lastBatchReason()` covers the batch-level failures
(no chat provider, no reply) where no row exists to carry a reason. Under the
old code all of these collapsed into `rescued: false`.

**3. Thresholds, from the measured distributions.** Top-K pooling on this run:

| Measurement | Value |
|---|---|
| unrelated resume x job pairs, max over 32 pairs | **0.7677** |
| genuine matches | **0.80-0.85** |
| labelled-true paraphrases, minimum | **0.7562** |
| labelled-false phrases, maximum | **0.7433** |

That gives **FLOOR 0.77**, **CEIL 0.85** and **CANDIDATE_THRESHOLD 0.75** - the
last one sits inside the 0.7433-0.7562 gap. All three remain PROVISIONAL; they
are measured against one embedding model on one set of resumes.

**4. The verifier is not optional, and a long resume proves it.** A 14-chunk
resume reached **0.816** against an unrelated job - above every genuine match
band in the table above. No single cosine can be trusted on a long resume, which
is exactly why Stage 2 exists and why the document score is one input among
several rather than a verdict. Keep `doc-top-k` at 3: it is the pooling that
keeps this from being worse.

**5. Query template comparison finished; the sweep got cheaper.** In the
template test `"{skill}"` scored **16/16** labelled cases at threshold 0.75,
`"Skills and experience: {skill}"` also scored **16/16** (at 0.81), and
`"Experience with {skill}"` scored **15/16**. Plain `"{skill}"` stays: it is the
cheapest and it ties on accuracy. Because the comparison is over,
`calibration-compare-templates` now defaults to **false**, so the sweep scores
the active template only - **3x fewer embedding calls**. Set it to `true` to get
the three-way table back.

**6. `/favicon.ico` is a 404, not a server error.** `NoResourceFoundException`
is now handled quietly; the catch-all was logging a stack trace at ERROR for
every browser page load, which made a healthy app look broken in the logs.

---

## 3. Calibration procedure (needs a real `GEMINI_API_KEY`)

The procedure below still works by hand; the endpoint above automates steps 2–3.

1. Start the app with a real key:
   ```bash
   GEMINI_API_KEY=... AI_EMBEDDING_PROVIDER=gemini java -jar target/resumatch.jar
   ```
2. Create 3 clearly matching resume/job pairs and 3 clearly unrelated ones
   (different field entirely). Apply each resume to each job — 6+ applications.
3. For every application, read `semantic.docSimilarityRaw` out of
   `explanation_json` (or the `/api/seeker/company-scores` payload):
   ```sql
   SELECT application_id, JSON_EXTRACT(explanation_json, '$.semantic.docSimilarityRaw')
     FROM company_scores ORDER BY application_id DESC LIMIT 20;
   ```
4. Set `SEMANTIC_FLOOR` ≈ the **highest** raw cosine among the non-matching pairs
   and `SEMANTIC_CEIL` ≈ the **lowest** raw cosine among the matching pairs. If
   the two clusters overlap, the corpus is too small — add pairs instead of
   squeezing the window, or accept worse separation and lower `W`.
5. Rerun and confirm: non-match applications land around 10–30 and matches around
   70–90 on `semanticScore`.
6. For `SEMANTIC_CANDIDATE_THRESHOLD`: take 3 missing skills whose evidence
   genuinely *is* in the resume (paraphrased) and 3 whose evidence is not,
   and compare their best-chunk cosines. On real embeddings these clusters
   **overlap** (see §2c), so expect to set this by "how many candidates am I
   willing to spend chat tokens verifying", not by separation.

Record the resulting table in this file when you do it.

### 3a. What the offline mock can and cannot tell you

The dev sandbox has no `GEMINI_API_KEY`, so nothing here is a real measurement.
A mock serving the real wire format verifies plumbing — request shape, one batch
per application, cache reuse, the fallback contract — but its cosine geometry is
hand-built, so any threshold derived from it is fiction. That is why the shipped
values are marked PROVISIONAL and why the calibration endpoint exists: run it on
a machine with a key and replace them with the numbers it reports.

---

## 4. Failure behaviour (by design)

| Situation | Result |
|---|---|
| No key / `AI_EMBEDDING_PROVIDER=none` | `available=false`, all semantic fields `null`, `totalScore = ruleScore` |
| `SEMANTIC_ENABLED=false` | same, and **zero** provider calls attempted |
| HTTP 429 / 500 / 503 on embed or chat | WARN per attempt, retried up to 3 times (2 s, 4 s, 8 s + jitter, `Retry-After` honoured, capped at 15 s); when retries run out, rule fallback |
| HTTP 400 / 401 / 403 | no retry - fails on the first try with the reason recorded |
| Embedding timeout (15 s) | one WARN `HttpTimeoutException`, rule fallback. Chat keeps its own 60 s timeout, so a slow job-description generation is not affected |
| Response with wrong vector count / empty list | treated as failure, rule fallback |
| Chat verification fails (no key, timeout, HTTP error, bad JSON) | **nothing rescued**, WARN with the reason (never the prompt), document score still returned |
| Model returns `supported=true` with a quote not in the excerpt | rejected - a hallucinated quote grants nothing |
| Calibration sweep hits a 429 | retried up to 3 tries with exponential backoff honouring `Retry-After`; then a real reason per case and the rest of the sweep aborts |
| Stage 2 chat calls in a sweep | spaced at least `calibration-chat-gap-ms` (7000) apart; a burst drew eight 503s and a 429 on a real run |
| A candidate not rescued | `verifyError` says why: `HTTP 503 (chat)`, `unusable JSON`, `quote not found in resume`, `model said no`, `no evidence quoted` |

Verified in the acceptance run: 429 → application still saved with
`totalScore == ruleScore`; a deliberately slow mock (70 s) → request returns after
60 s with the rule score and HTTP 200.

---

## 5. Quota maths

One new application costs **one** `batchEmbedContents` call: chunks + job text +
skill names for skills that did not match exactly. It costs **at most one**
chat call, and only when at least one skill cleared `CANDIDATE_THRESHOLD`
(verified verdicts are cached by `SHA-256(skill + excerpt)`, so a What-if rerun
with the same skills costs zero). Measured on the demo data:
`last_batch_size = 3` for a short resume, `5` for a longer one — one HTTP request
either way.

Re-scoring is free: every text is keyed by SHA-256 in `AiService`, so
* the what-if simulator reuses the cached resume chunks and job text — measured
  **0** embedding requests across repeated simulations (including hypothetically
  adding 3 skills);
* applying to the same job again, or viewing scores, never re-embeds.

Cache is a **bounded LRU of 2000 entries** (`AI_EMBED_CACHE_ENTRIES`,
`AiService.DEFAULT_EMBED_CACHE_ENTRIES`). At 768 floats an entry is ~6 KB of
payload, so the ceiling is around 12 MB — flat, no matter how many resumes the
process scores. Past the cap the least-recently-used vector is evicted; a later
request for it simply re-embeds, which costs quota but never memory. Verified
with the cap forced to 5: six applications with distinct job texts produced six
embedding calls (constant, as expected under thrashing) and no memory growth.

The cache is per process and dies with it; vectors are never persisted to the DB.

---

## 6. Schema

* H2 (`ddl-auto=update`): columns appear automatically on boot, no manual step.
* MySQL (`ddl-auto=validate`): fresh databases get them from `schema-mysql.sql`;
  **existing** databases must run `migrations/phase2-company-scores.sql` first,
  otherwise Hibernate fails validation on startup.
* All three columns are nullable on purpose: rows written before Phase 2 keep
  `NULL` and their `total_score` was already the rule score, so old data stays
  honest. There is **no backfill by default** — old rows are left exactly as
  scored. For a clean demo, delete `data/` and let the seed run again.

---

## 7. Deliberate non-goals

* `CompanyScoreService` logic untouched — its 4 tests pass unmodified.
* No vector storage, no pgvector, no approximate search: resumes are short and
  scoring happens once per application.
* Snippets are display-only. They are not fed to the rule engine, and they are
  trimmed to 140 chars so they cannot leak a whole paragraph into the UI.
* Retries are transport-level only (`RetryPolicy`); the scoring logic itself
  never retries and never changes a decision based on how often it was retried.

---

## 8. Phase 2e — the My Scores page, in plain words

Phase 2e changed **no scoring formula, threshold or weight**. It changed what the
page says and how it says it. `CompanyScoreService` is byte-for-byte untouched,
and its tests still pass unmodified.

### What the page shows now

* **Left column**, one card per applied job: job title, company, the score as a
  whole number, and a coloured label — 85+ Strong match, 70–84 Good match,
  50–69 Fair match, below 50 Weak match. The old `MUST 50.0 · NICE 20.0` line is
  gone; it was internal weighting leaking into a job seeker's screen.
* **Detail panel**: one big whole number, the same label, and one sentence
  ("You have 2 of 3 required skills. Biggest gap: Docker."). Everything else —
  rule score, semantic score, per-part breakdown — lives behind a
  collapsed-by-default **How was this calculated?**, which opens with the
  weight sentence read from `resumatch.semantic.hybrid-weight` (70/30 by
  default) rather than a hardcoded claim.
* **Required / Bonus skills** replace must-have / nice-to-have, with
  "Required skills: you have 2 of 3" and matched / missing chips.
* **Skills the AI found in your resume** appears only when at least one skill
  was *verified* by the chat model. Each row is a chip plus the verbatim quote
  the checker read. A skill with no usable quote shows the chip alone — never a
  resume chunk, never a similarity percentage.
* **What would raise this score**: at most five lines, de-duplicated, no resume
  snippets. Missing required skills are chips; the sentences are plain
  ("Add Docker to your Skills section if you have used it - this job requires
  it."). A skill the AI found but never as a keyword gets the gentler line
  ("Your resume shows X but never uses the word. Add 'X' so ATS software can
  find it.").
* **Skills worth adding** (was "Skills gap"): the top five, said as
  "Asked for by 3 of your 7 jobs" instead of a percentage.

### Stale scores and the refresh button

Every score row now carries `scoring_version`. The constant lives in
`CompanyScoreService.SCORING_VERSION` (2 for this phase). A row scored by an
older version shows a grey "Calculated on 8 Dec 2026 with an older version."
in the detail panel and a quiet marker in the list.

**Refresh my scores** (`POST /api/seeker/company-scores/refresh`) recomputes
only the logged-in seeker's own applications, one at a time (no parallel AI
calls), through the existing hybrid `computeCompanyScore`. If the AI half fails
for one job, that job keeps its previous score and the sweep carries on; the
response reports `failed`. The page calls it once per application so the
progress line ("Refreshing 3 of 7…") is the truth rather than an estimate, then
reloads the list.

### Schema, additive only

`company_scores` gains `scoring_version`, `base_score`, `ai_skills_json`,
`legacy_recommendations_json` and `ai_note`. All five are nullable; existing
rows are untouched and simply count as an older version.
`migrations/phase2e-score-version.sql` covers MySQL installations that already
have the phase-2 columns.

### Why "two numbers on screen" can't disagree

The simulator computes its baseline and its projection in the **same request**,
from the same resume, and writes nothing. The "now" number next to "with X" is
therefore never a stale stored score.

### What it deliberately does not do

* No backfill: old rows keep the number they were given and are labelled stale.
* No new scoring path: refresh calls the same method a first-time application
  calls.
* No AI requirement: with AI disabled the page says only "AI check unavailable,
  score uses keywords only." and everything else works.
