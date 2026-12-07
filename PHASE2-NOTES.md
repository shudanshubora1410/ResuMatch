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
| `FLOOR` | `floor` | `SEMANTIC_FLOOR` | 0.70 |
| `CEIL` | `ceil` | `SEMANTIC_CEIL` | 0.86 |
| `SKILL_THRESHOLD` | `skillThreshold` | `SEMANTIC_SKILL_THRESHOLD` | 0.78 |
| `SKILL_MARGIN` | `skillMargin` | `SEMANTIC_SKILL_MARGIN` | 0.05 |
| query form | `skillQueryTemplate` | `SEMANTIC_SKILL_QUERY_TEMPLATE` | `{skill}` |
| `SEMANTIC_CREDIT` | `semanticCredit` | `SEMANTIC_CREDIT` | 0.60 |
| `DOC_WEIGHT` | `docWeight` | `SEMANTIC_DOC_WEIGHT` | 0.40 |
| `COVERAGE_WEIGHT` | `coverageWeight` | `SEMANTIC_COVERAGE_WEIGHT` | 0.60 |
| on/off | `enabled` | `SEMANTIC_ENABLED` | true |

**Status of these values: PROVISIONAL.** FLOOR/CEIL come from a few real
`gemini-embedding-001` observations (unrelated pair ≈ 0.71, strong Java pair ≈
0.835); SKILL_THRESHOLD/SKILL_MARGIN from unrelated skills scoring 0.69–0.74
against a Java resume. They are deliberately strict, not calibrated.
The code comments say so, and so does the README.

---

## 2a. Why the matcher changed after real-embedding testing

Three problems showed up the first time this ran against real Gemini
embeddings. They are recorded because each fix is deliberate and easy to undo by
accident.

**1. "Baking" was semantically supported by a Java resume.** With
`SKILL_THRESHOLD=0.65` a skill was rescued on best-chunk cosine alone, and
unrelated phrases scored 0.69–0.74. Fixed by (a) raising the threshold to 0.78
and (b) adding the **margin rule**: the best chunk must also beat the *mean*
chunk cosine by 0.05. A phrase that matches every chunk equally is describing
"resume-ness", not the skill. On a single-chunk resume the margin is always 0,
so the threshold is raised by 0.05 instead — see
`SemanticMatchService.Score#rescued`.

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
the rule score. FLOOR is now 0.70 and CEIL 0.86, so an unrelated pair lands near
10 and a strong pair near 90. `HybridScoreService` also emits a DEBUG line when
the hybrid beats the rule score by more than 15 points, which is the signature
of this failure.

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
| `pairs[]` | every seeker's latest resume × every OPEN job, capped at 60. `docSimilarityRaw` is the number FLOOR/CEIL must bracket; `skills[]` carries `exactMatched`, and `bestChunkCosine` / `meanChunkCosine` / `margin` / `bestChunkSnippet` per query form |
| `labelled[]` | 20 hand-written cases built from the demo resumes. 10 paraphrases the resume implies (`expected=true`, e.g. "relational database design" for MySQL schema work) and 10 unrelated (`expected=false`, e.g. Baking, Welding, Unity) |
| `summary[]` | per query form: the threshold `T` that best separates `true` from `false`, and how many of the 20 it gets right |

Reading it:

1. **FLOOR** ≈ the highest `docSimilarityRaw` among pairs that are obviously
   unrelated (different field), **CEIL** ≈ the lowest among obviously matching
   pairs. If the two overlap, the corpus is too small; add pairs rather than
   squeezing the window.
2. **SKILL_THRESHOLD** from `summary[]`: pick the form with the highest
   `accuracyAtBest`, then set the threshold at `bestThreshold`. Cross-check
   against `labelled[]` — every `expected=false` row should sit below it and
   every `expected=true` row above.
3. **SKILL_MARGIN**: look at `margin` for the `expected=true` rows. The margin
   must be smaller than the typical true-positive margin, or real paraphrases
   stop being rescued.
4. Re-run and confirm unrelated jobs land 10–30 and strong matches 80–95.

The endpoint reuses the embedding cache, so a second call is nearly free.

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
6. For `SEMANTIC_SKILL_THRESHOLD`: take 3 missing skills whose evidence genuinely
   *is* in the resume (paraphrased) and 3 whose evidence is not. The best-chunk
   cosine for the first group must clearly exceed the second. Set the threshold
   between the clusters. `SemanticResult.matches[].cosine` gives you the number.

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
| HTTP 429 / 5xx | one WARN `gemini: batch embed failed (status=429, model=...)`, rule fallback, no retry |
| Embedding timeout (15 s) | one WARN `HttpTimeoutException`, rule fallback. Chat keeps its own 60 s timeout, so a slow job-description generation is not affected |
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
* No retry loops anywhere in the embedding path.
