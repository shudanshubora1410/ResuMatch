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

`total_score` still holds the number everything sorts and filters on; it is now
the hybrid when semantic data exists and the rule score otherwise.

---

## 2. Where the numbers live

Single source of truth: `semantic/SemanticProperties.java`, bound to
`resumatch.semantic.*` and every field overridable by env var.

| Constant | Field | Env | Default |
|---|---|---|---|
| `W` | `hybridWeight` | `SEMANTIC_HYBRID_WEIGHT` | 0.30 |
| `FLOOR` | `floor` | `SEMANTIC_FLOOR` | 0.55 |
| `CEIL` | `ceil` | `SEMANTIC_CEIL` | 0.85 |
| `SKILL_THRESHOLD` | `skillThreshold` | `SEMANTIC_SKILL_THRESHOLD` | 0.65 |
| `SEMANTIC_CREDIT` | `semanticCredit` | `SEMANTIC_CREDIT` | 0.60 |
| `DOC_WEIGHT` | `docWeight` | `SEMANTIC_DOC_WEIGHT` | 0.40 |
| `COVERAGE_WEIGHT` | `coverageWeight` | `SEMANTIC_COVERAGE_WEIGHT` | 0.60 |
| on/off | `enabled` | `SEMANTIC_ENABLED` | true |

**Status of these values: UNCALIBRATED.** They are plausible starting points for
`gemini-embedding-001` + `SEMANTIC_SIMILARITY` (768 dims), not measurements.
The code comments say so, and so does the README.

---

## 3. Calibration procedure (needs a real `GEMINI_API_KEY`)

Nobody on this project has run this yet — that is why the defaults are flagged.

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
6. For `SEMANTIC_SKILL_THRESHOLD`: take 3 missing skills whose evidence genuinely
   *is* in the resume (paraphrased) and 3 whose evidence is not. The best-chunk
   cosine for the first group must clearly exceed the second. Set the threshold
   between the clusters. `SemanticResult.matches[].cosine` gives you the number.

Record the resulting table in this file when you do it.

### 3a. What a hash-based mock measures (not calibration)

To exercise every code path offline the repo-independent harness
`ai-mock/mock_phase2.py` (outside git) serves concept-grouped deterministic
vectors instead of real embeddings. Measured on the demo resumes:

| Case | Raw cosine | Note |
|---|---|---|
| Priya's resume vs "Kafka Streaming Lead" job text | 0.544 | matching-ish |
| `Container Orchestration` vs Priya's resume | 0.457 | evidence present ("Kubernetes") |
| `Event-Driven Architecture` vs Priya's resume | 0.306 | evidence present ("Kafka-based event pipelines") |
| `Rust` vs Priya's resume | −0.024 | genuinely absent |

With `SEMANTIC_FLOOR=0.45 / SEMANTIC_CEIL=0.75 / SEMANTIC_SKILL_THRESHOLD=0.30`
those inputs produce: rule 27.0 → semantic 42.9 → **final 31.8**
(0.7×27.0 + 0.3×42.9 = 31.8 ✓) with both skills rescued and snippets attached.
Those are *mock* numbers. They prove the plumbing and the arithmetic; they say
nothing about where real Gemini cosines sit. **Do not copy them into the
defaults.**

---

## 4. Failure behaviour (by design)

| Situation | Result |
|---|---|
| No key / `AI_EMBEDDING_PROVIDER=none` | `available=false`, all semantic fields `null`, `totalScore = ruleScore` |
| `SEMANTIC_ENABLED=false` | same, and **zero** provider calls attempted |
| HTTP 429 / 5xx | one WARN `gemini: batch embed failed (status=429, model=...)`, rule fallback, no retry |
| Request timeout (60 s) | one WARN `HttpTimeoutException`, rule fallback |
| Response with wrong vector count / empty list | treated as failure, rule fallback |

Verified in the acceptance run: 429 → application still saved with
`totalScore == ruleScore`; a deliberately slow mock (70 s) → request returns after
60 s with the rule score and HTTP 200.

---

## 5. Quota maths

One new application costs **one** `batchEmbedContents` call: chunks + job text +
skill names for skills that did not match exactly. Measured on the demo data:
`last_batch_size = 3` for a short resume, `5` for a longer one — one HTTP request
either way.

Re-scoring is free: every text is keyed by SHA-256 in `AiService`, so
* the what-if simulator reuses the cached resume chunks and job text — measured
  **0** embedding requests across repeated simulations (including hypothetically
  adding 3 skills);
* applying to the same job again, or viewing scores, never re-embeds.

Cache is in-memory and unbounded within a run; it dies with the process. That is
deliberate (resume text is not persisted at the provider, and vectors are not
stored in the DB).

---

## 6. Schema

* H2 (`ddl-auto=update`): columns appear automatically on boot, no manual step.
* MySQL (`ddl-auto=validate`): fresh databases get them from `schema-mysql.sql`;
  **existing** databases must run `migrations/phase2-company-scores.sql` first,
  otherwise Hibernate fails validation on startup.
* All three columns are nullable on purpose: rows written before Phase 2 keep
  `NULL` and their `total_score` was already the rule score, so old data stays
  honest. The migration file contains an optional commented-out backfill.

---

## 7. Deliberate non-goals

* `CompanyScoreService` logic untouched — its 4 tests pass unmodified.
* No vector storage, no pgvector, no approximate search: resumes are short and
  scoring happens once per application.
* Snippets are display-only. They are not fed to the rule engine, and they are
  trimmed to 140 chars so they cannot leak a whole paragraph into the UI.
* No retry loops anywhere in the embedding path.
