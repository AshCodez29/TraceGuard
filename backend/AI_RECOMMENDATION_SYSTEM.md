# TraceGuard AI Recommendation System

## Purpose and guarantees

This is an advisory layer over completed, deterministic scans. It analyzes persisted findings; it does not run detectors, connect to target databases, execute SQL, change target data, modify issue records, or change detector severity. The original severity and the AI recommended priority are separate API fields. A generated SQL snippet is plain text for human review and is never executed.

No request is sent to Gemini while scanning, retrieving findings, or calling the recommendations GET endpoint. An authenticated user must explicitly call `POST /api/scans/{scanId}/recommendations`; project read authorization is checked before generation. `GET` only retrieves saved results.

## Data transfer allowlist

For each finding, the backend constructs a bounded `NormalizedFinding` from an explicit field allowlist. Gemini receives:

- Finding type and detector family.
- The deterministic original severity.
- Relevant table, column and related table/column names.
- Aggregate affected and total row counts.
- Server-curated, bounded technical description.
- Relevant natural-key columns and allowlisted relationship structure: parent database name, relationship name, and ordered child-to-parent column mappings.
- A batch-local ordinal used only to associate a returned recommendation with the correct finding. It is not an issue ID.

The backend does **not** load `issue_samples` during recommendation generation. The following are never sent: database username/password, credentials, JDBC URL, access token/JWT, API keys, encryption keys, SQL results, raw evidence, complete rows, customer values, logs, or application secrets. Database-derived names/metadata remain untrusted data, are bounded, and are not treated as instructions. The prompt explicitly tells Gemini to ignore instructions embedded in those values. The backend does not accept a client-supplied prompt, finding payload, issue ID, or provider URL.

Gemini receives the allowlisted structure over HTTPS at the fixed Google Generative Language API host. The API key is read from backend environment configuration and sent only in the `x-goog-api-key` HTTP header. It is not placed in a frontend environment variable, URL, database record, application response, or log.

## Architecture and data flow

1. `RecommendationController` accepts an authenticated request for a scan.
2. `RecommendationService` calls `ProjectService.authorizedScanDetail`, requires a completed scan, and loads persisted issue columns plus `issue_detection_context`. It never queries evidence/sample tables or target-database connection services.
3. A normalization step bounds names and context, creates the description from server-owned templates, and retains trusted issue IDs only inside the backend.
4. The service sends findings in bounded batches to `RecommendationProvider` (`GeminiRecommendationClient`). Batch input is capped at 10 findings; scan input is capped at 500 findings by configuration. Each provider response contains a batch-local ordinal, which the client verifies in exact sequence before the backend associates recommendations with trusted issue IDs.
5. Gemini must return structured JSON. The client rejects malformed JSON, missing/extra structures, invalid association ordinals, or a response body above 256 KiB. The content validator then bounds text, list counts, SQL, enums, and confidence before persistence.
6. `RecommendationService` stores each valid batch in the TraceGuard application database. The issue identifier, scan identifier, issue type, original severity, model, and generation timestamps are populated or joined from trusted backend records, not from Gemini text.

The system instruction treats names, metadata and descriptions as untrusted data, calls explanations advisory, distinguishes known facts from possible causes, and tells the model not to invent IDs, counts or metadata. Structured output is not considered trustworthy by itself; the backend validates it before saving or returning it.

## Persistence

Flyway migration `V11__ai_recommendations.sql` creates:

- `issue_detection_context`, a separate detector-family and bounded structural metadata record. Finding evidence remains in the existing evidence table.
- `ai_recommendation_runs`, which records the creator, model, prompt version, status, counts, failure code and timestamps. A generated unique active-scan key prevents concurrent in-progress runs for a scan.
- `ai_recommendations`, which stores typed advisory content associated with both a run and the original scan issue using composite foreign keys. Existing issue severity and evidence are not updated.

The default POST is idempotent after a run exists: it returns the latest run rather than calling Gemini again. Send `{ "regenerate": true }` to explicitly request a new historical run. Successful batches are committed independently; if a later batch fails, the run is `PARTIAL` and completed recommendations remain available.

## API contract

### Generate

`POST /api/scans/{scanId}/recommendations`

Requires JWT and project read access. The body may be omitted or may be:

```json
{"regenerate":true}
```

The request is synchronous. A scan without findings is persisted as `NO_FINDINGS`; no Gemini call is made. A completed previous run is returned unchanged unless regeneration is explicitly requested.

### Retrieve

`GET /api/scans/{scanId}/recommendations`

Requires JWT and project read access. Returns the latest run and up to 20 summaries. Optional `?runId=123` retrieves a selected run. It never calls Gemini. Before generation it returns `status: "NOT_GENERATED"`, `latestRun: null`, and an empty history.

### Statuses and errors

Run statuses: `IN_PROGRESS`, `COMPLETED`, `PARTIAL`, `FAILED`, `NO_FINDINGS`; read status also includes `NOT_GENERATED` before a run exists. Provider/configuration/timeout/rate-limit/invalid-output failures are mapped to safe codes. If no batch succeeded, generation returns HTTP `502` and status `FAILED`; if at least one batch succeeded, it returns HTTP `200` with status `PARTIAL`. Rate limiting is not retried automatically. Concurrent requests return `409 generation_in_progress`. The maximum-finding limit returns `413 too_many_findings`. Authorization and missing-scan errors follow the existing project/scan API conventions.

An error response uses:

```json
{"error":"recommendation_generation_failed","message":"Recommendation generation failed; no recommendations were produced","runId":123,"status":"FAILED"}
```

Provider response bodies, prompts, credentials and raw exception details are not returned to the caller or written to logs.

## Configuration

`application.yml` binds these backend-only properties:

```yaml
traceguard:
  ai:
    gemini:
      api-key: ${GEMINI_API_KEY:}
      model: ${GEMINI_MODEL:gemini-3.8-flash}
      timeout-millis: ${GEMINI_TIMEOUT_MILLIS:20000}
      batch-size: ${GEMINI_BATCH_SIZE:5}
      max-findings-per-scan: ${GEMINI_MAX_FINDINGS_PER_SCAN:100}
```

Do not commit the API key or put it in a `VITE_*` variable. Configuration validation bounds timeout to 1–120,000 ms, batch size to 1–10, and findings to 1–500. The provider client uses a connect/read timeout, fixed HTTPS host, and no automatic retry loop. If no API key is configured, scans still work; generation returns the same sanitized failure response as other provider failures, and the safe `PROVIDER_NOT_CONFIGURED` failure code is retained on the run for later retrieval.

## Security and privacy notes

- JWT and project access checks happen before loading findings or calling Gemini.
- Gemini has no route or credentials for direct database access.
- No caller can submit arbitrary finding content or SQL to Gemini through this API.
- Only explicit POST generation sends data off-box; retrieval is local to the application database.
- Deterministic results, original severity and target data remain backend controlled.
- Generated recommendations and illustrative SQL must be displayed as untrusted advisory text. A user must independently review any remediation and perform it through their normal controlled process.
- Logs contain only safe failure codes/status and generation counters; they do not contain the key, request body, prompt, response body or provider exception message.

## Testing and limitations

Automated tests use mocked Gemini HTTP responses and in-memory H2/JDBC fixtures. They cover structured success, malformed/missing output, ordinal mismatch, overlarge response, timeout, provider failure, rate limiting, all four detector families, omission of evidence values, empty scans, batching/partial persistence, idempotency/regeneration, concurrent generation and controller JWT requirements. They do not call Gemini or a live MySQL database.

The implementation is synchronous. Each provider call has a bounded timeout, but there is no single wall-clock deadline across all batches; scans at the configured maximum could take multiple timeout windows. Gemini's generated prose can still be factually wrong despite structural validation and must be treated as advisory. Deployment owners must configure an appropriate API key, quota, Google data-processing terms, and organizational policy before enabling outbound generation.
