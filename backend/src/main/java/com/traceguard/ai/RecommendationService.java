package com.traceguard.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import com.traceguard.projects.ProjectService;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RecommendationService {
    private static final Logger log = LoggerFactory.getLogger(RecommendationService.class);
    private static final String PROMPT_VERSION = "1";
    private static final int HISTORY_LIMIT = 20;
    private static final int MAX_INPUT_TEXT = 256;
    private static final int MAX_CONTEXT_MAPPINGS = 16;
    private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
    private static final TypeReference<List<RecommendationAction>> ACTION_LIST = new TypeReference<>() {};

    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final RecommendationProvider provider;
    private final GeminiProperties properties;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final Semaphore generationSlots;
    private final Executor providerExecutor;
    private final RecommendationContentValidator validator = new RecommendationContentValidator();

    @Autowired
    public RecommendationService(JdbcTemplate jdbc, ProjectService projects, RecommendationProvider provider,
            GeminiProperties properties, ObjectMapper objectMapper, PlatformTransactionManager transactionManager,
            @Qualifier("geminiGenerationSlots") Semaphore generationSlots,
            @Qualifier("geminiProviderExecutor") Executor providerExecutor) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.provider = provider;
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.transactions = new TransactionTemplate(transactionManager);
        this.generationSlots = generationSlots;
        this.providerExecutor = providerExecutor;
    }

    public RecommendationService(JdbcTemplate jdbc, ProjectService projects, RecommendationProvider provider,
            GeminiProperties properties, ObjectMapper objectMapper, PlatformTransactionManager transactionManager) {
        this(jdbc, projects, provider, properties, objectMapper, transactionManager,
                new Semaphore(properties.getMaxConcurrentGenerations(), true), Runnable::run);
    }

    public ScanRecommendationsResponse get(long scanId, String username, Long requestedRunId) {
        projects.authorizedScanDetail(scanId, username);
        recoverStaleRuns(scanId);
        List<Map<String, Object>> runs = requestedRunId == null
                ? jdbc.queryForList("SELECT run_id,scan_id,status,model_name,started_at,completed_at,total_findings,completed_findings,failure_code "
                        + "FROM ai_recommendation_runs WHERE scan_id=? ORDER BY run_id DESC LIMIT ?", scanId, HISTORY_LIMIT)
                : jdbc.queryForList("SELECT run_id,scan_id,status,model_name,started_at,completed_at,total_findings,completed_findings,failure_code "
                        + "FROM ai_recommendation_runs WHERE scan_id=? AND run_id=?", scanId, requestedRunId);
        if (requestedRunId != null && runs.isEmpty()) throw notFound();
        if (runs.isEmpty()) return new ScanRecommendationsResponse(scanId, "NOT_GENERATED", null, List.of());

        List<RecommendationRunSummary> history = new ArrayList<>();
        for (Map<String, Object> run : runs) history.add(runSummary(run));
        Map<String, Object> latest = runs.get(0);
        RecommendationRunResponse details = runDetails(latest);
        return new ScanRecommendationsResponse(scanId, details.status(), details, List.copyOf(history));
    }

    public RecommendationRunResponse generate(long scanId, String username, GenerateRecommendationsRequest request) {
        Map<String, Object> scan = projects.authorizedScanDetail(scanId, username);
        if (!"COMPLETED".equalsIgnoreCase(String.valueOf(scan.get("status")))) {
            throw new RecommendationException(HttpStatus.CONFLICT, "scan_not_complete",
                    "Recommendations can be generated only for a completed scan");
        }

        recoverStaleRuns(scanId);
        List<StoredFinding> stored = loadFindings(scanId);
        if (stored.size() > properties.getMaxFindingsPerScan()) {
            throw new RecommendationException(HttpStatus.PAYLOAD_TOO_LARGE, "too_many_findings",
                    "This scan has more findings than the recommendation limit");
        }
        Long activeRun = activeRunId(scanId);
        if (activeRun != null) throw new RecommendationException(HttpStatus.CONFLICT,
                "generation_in_progress", "Recommendation generation is already in progress", activeRun, "IN_PROGRESS");

        boolean regenerate = request != null && request.shouldRegenerate();
        Map<String, Object> latest = latestRun(scanId);
        if (!regenerate && latest != null) return runDetails(latest);

        if (stored.isEmpty()) {
            long userId = jdbc.queryForObject("SELECT user_id FROM users WHERE username=? AND enabled=1", Long.class, username);
            long runId = createRun(scanId, userId, 0);
            finishRun(runId, "NO_FINDINGS", 0, null);
            return runDetails(runRow(runId));
        }

        if (!generationSlots.tryAcquire()) {
            throw new RecommendationException(HttpStatus.TOO_MANY_REQUESTS, "generation_capacity_reached",
                    "Recommendation service is at capacity; retry later");
        }
        try {
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(properties.getOverallDeadlineMillis());
            long userId = jdbc.queryForObject("SELECT user_id FROM users WHERE username=? AND enabled=1", Long.class, username);
            long runId = createRun(scanId, userId, stored.size());
            List<NormalizedFinding> normalized = stored.stream().map(StoredFinding::normalized).toList();
            int completed = 0;
            for (int start = 0; start < stored.size(); start += properties.getBatchSize()) {
                if (remainingNanos(deadlineNanos) <= 0) return failRun(runId, completed, stored.size(), "DEADLINE_EXCEEDED");
                int end = Math.min(start + properties.getBatchSize(), stored.size());
                List<RecommendationContent> content;
                try {
                    touchRun(runId);
                    List<RecommendationContent> generated = generateBatchWithinDeadline(normalized.subList(start, end), deadlineNanos);
                    if (remainingNanos(deadlineNanos) <= 0) return failRun(runId, completed, stored.size(), "DEADLINE_EXCEEDED");
                    content = validator.validate(generated, end - start);
                } catch (GeminiProviderException providerFailure) {
                    return failRun(runId, completed, stored.size(), providerFailure.code());
                } catch (RuntimeException validationOrProviderFailure) {
                    return failRun(runId, completed, stored.size(), "GENERATION_FAILED");
                }

                try {
                    persistBatch(runId, scanId, stored.subList(start, end), content, Instant.now());
                    completed += end - start;
                } catch (RuntimeException persistenceFailure) {
                    log.warn("Recommendation persistence failed (runId={}, completedFindings={})", runId, completed);
                    return failRun(runId, completed, stored.size(), "PERSISTENCE_FAILED");
                }
            }
            if (remainingNanos(deadlineNanos) <= 0) return failRun(runId, completed, stored.size(), "DEADLINE_EXCEEDED");
            finishRun(runId, "COMPLETED", completed, null);
            return runDetails(runRow(runId));
        } finally {
            generationSlots.release();
        }
    }

    private List<RecommendationContent> generateBatchWithinDeadline(List<NormalizedFinding> findings, long deadlineNanos) {
        long remaining = remainingNanos(deadlineNanos);
        if (remaining <= 0) throw new GeminiProviderException("DEADLINE_EXCEEDED");
        FutureTask<List<RecommendationContent>> task = new FutureTask<>(() -> provider.generate(findings));
        try {
            providerExecutor.execute(task);
        } catch (RejectedExecutionException fullExecutor) {
            throw new GeminiProviderException("GENERATION_CAPACITY_REACHED", fullExecutor);
        }
        try {
            return task.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException deadline) {
            task.cancel(true);
            throw new GeminiProviderException("DEADLINE_EXCEEDED", deadline);
        } catch (InterruptedException interrupted) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new GeminiProviderException("GENERATION_INTERRUPTED", interrupted);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new GeminiProviderException("PROVIDER_UNAVAILABLE", cause);
        }
    }

    private static long remainingNanos(long deadlineNanos) { return deadlineNanos - System.nanoTime(); }

    private int recoverStaleRuns(long scanId) {
        Timestamp cutoff = Timestamp.from(Instant.now().minusMillis(properties.getMaxActiveRunAgeMillis()));
        return jdbc.update("UPDATE ai_recommendation_runs SET status=CASE WHEN completed_findings>0 THEN 'PARTIAL' ELSE 'FAILED' END,"
                        + "failure_code='STALE_RUN_RECOVERED',completed_at=CURRENT_TIMESTAMP,last_progress_at=CURRENT_TIMESTAMP "
                        + "WHERE scan_id=? AND status='IN_PROGRESS' AND last_progress_at<?",
                scanId, cutoff);
    }

    private void touchRun(long runId) {
        int updated = jdbc.update("UPDATE ai_recommendation_runs SET last_progress_at=CURRENT_TIMESTAMP "
                        + "WHERE run_id=? AND status='IN_PROGRESS'", runId);
        if (updated != 1) throw new RecommendationException(HttpStatus.CONFLICT, "generation_state_changed",
                "Recommendation generation is no longer active", runId, "FAILED");
    }

    private List<StoredFinding> loadFindings(long scanId) {
        return jdbc.query("SELECT i.issue_id,i.scan_id,it.code AS issue_type,i.severity,i.table_name,i.column_name,"
                + "i.related_table,i.related_column,i.affected_rows,i.total_rows,c.detector_type,c.rule_id,c.context_json "
                + "FROM issues i JOIN issue_types it ON it.issue_type_id=i.issue_type_id "
                + "LEFT JOIN issue_detection_context c ON c.issue_id=i.issue_id WHERE i.scan_id=? ORDER BY i.issue_id",
                (rs, rowNum) -> new StoredFinding(rs.getLong("issue_id"), rs.getLong("scan_id"),
                        rs.getString("issue_type"), rs.getString("severity"), rs.getString("table_name"),
                        rs.getString("column_name"), rs.getString("related_table"), rs.getString("related_column"),
                        rs.getLong("affected_rows"), rs.getLong("total_rows"), rs.getString("detector_type"),
                        rs.getString("rule_id"), rs.getString("context_json")), scanId);
    }

    private long createRun(long scanId, long userId, int totalFindings) {
        try {
            KeyHolder keys = new GeneratedKeyHolder();
            jdbc.update(connection -> {
                var statement = connection.prepareStatement("INSERT INTO ai_recommendation_runs(scan_id,created_by,status,model_name,prompt_version,total_findings) "
                        + "VALUES(?,?,'IN_PROGRESS',?,?,?)", java.sql.Statement.RETURN_GENERATED_KEYS);
                statement.setLong(1, scanId);
                statement.setLong(2, userId);
                statement.setString(3, properties.getModel());
                statement.setString(4, PROMPT_VERSION);
                statement.setInt(5, totalFindings);
                return statement;
            }, keys);
            Map<String, Object> generated = keys.getKeys();
            Number key = generated == null ? null : generated.entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase("RUN_ID"))
                    .map(Map.Entry::getValue).filter(Number.class::isInstance).map(Number.class::cast)
                    .findFirst().orElse(null);
            if (key == null && generated != null && generated.size() == 1) {
                Object value = generated.values().iterator().next();
                if (value instanceof Number number) key = number;
            }
            if (key == null) throw new IllegalStateException("Generation identifier unavailable");
            return key.longValue();
        } catch (DuplicateKeyException concurrentGeneration) {
            Long active = activeRunId(scanId);
            throw new RecommendationException(HttpStatus.CONFLICT, "generation_in_progress",
                    "Recommendation generation is already in progress", active, "IN_PROGRESS");
        }
    }

    private void persistBatch(long runId, long scanId, List<StoredFinding> findings,
            List<RecommendationContent> content, Instant generatedAt) {
        transactions.executeWithoutResult(status -> {
            for (int i = 0; i < findings.size(); i++) {
                StoredFinding finding = findings.get(i);
                RecommendationContent recommendation = content.get(i);
                jdbc.update("INSERT INTO ai_recommendations(run_id,scan_id,issue_id,recommended_priority,explanation,"
                                + "likely_causes,business_impact,recommended_actions,risks,verification_steps,confidence,generated_at) "
                                + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                        runId, scanId, finding.issueId(), recommendation.recommendedPriority(), recommendation.explanation(),
                        json(recommendation.likelyCauses()), recommendation.businessImpact(), json(recommendation.recommendedActions()),
                        json(recommendation.risks()), json(recommendation.verificationSteps()), recommendation.confidence(),
                        Timestamp.from(generatedAt));
            }
            jdbc.update("UPDATE ai_recommendation_runs SET completed_findings=?,last_progress_at=CURRENT_TIMESTAMP WHERE run_id=? AND status='IN_PROGRESS'",
                    Math.toIntExact(jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendations WHERE run_id=?", Integer.class, runId)), runId);
        });
    }

    private RecommendationRunResponse failRun(long runId, int completed, int total, String code) {
        String status = completed > 0 ? "PARTIAL" : "FAILED";
        finishRun(runId, status, completed, code);
        if (completed > 0) return runDetails(runRow(runId));
        if ("DEADLINE_EXCEEDED".equals(code)) {
            throw new RecommendationException(HttpStatus.GATEWAY_TIMEOUT, "generation_deadline_exceeded",
                    "Recommendation generation exceeded its time limit; no recommendations were produced", runId, status);
        }
        if ("GENERATION_CAPACITY_REACHED".equals(code)) {
            throw new RecommendationException(HttpStatus.SERVICE_UNAVAILABLE, "generation_capacity_reached",
                    "Recommendation service is at capacity; no recommendations were produced", runId, status);
        }
        throw new RecommendationException(HttpStatus.BAD_GATEWAY, "recommendation_generation_failed",
                "Recommendation generation failed; no recommendations were produced", runId, status);
    }

    private void finishRun(long runId, String status, int completed, String code) {
        jdbc.update("UPDATE ai_recommendation_runs SET status=?,completed_findings=?,failure_code=?,completed_at=CURRENT_TIMESTAMP,last_progress_at=CURRENT_TIMESTAMP "
                        + "WHERE run_id=? AND status='IN_PROGRESS'", status, completed, code, runId);
    }

    private Long activeRunId(long scanId) {
        List<Long> ids = jdbc.query("SELECT run_id FROM ai_recommendation_runs WHERE active_scan_id=?",
                (rs, rowNum) -> rs.getLong(1), scanId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private Map<String, Object> latestRun(long scanId) {
        List<Map<String, Object>> runs = jdbc.queryForList("SELECT run_id,scan_id,status,model_name,started_at,completed_at,total_findings,completed_findings,failure_code "
                + "FROM ai_recommendation_runs WHERE scan_id=? ORDER BY run_id DESC LIMIT 1", scanId);
        return runs.isEmpty() ? null : runs.get(0);
    }

    private Map<String, Object> runRow(long runId) {
        return jdbc.queryForMap("SELECT run_id,scan_id,status,model_name,started_at,completed_at,total_findings,completed_findings,failure_code "
                + "FROM ai_recommendation_runs WHERE run_id=?", runId);
    }

    private RecommendationRunResponse runDetails(Map<String, Object> run) {
        long runId = number(run.get("run_id"));
        long scanId = number(run.get("scan_id"));
        List<RecommendationItem> items = jdbc.query("SELECT r.issue_id,i.scan_id,it.code AS issue_type,i.severity,r.recommended_priority,"
                + "r.explanation,r.likely_causes,r.business_impact,r.recommended_actions,r.risks,r.verification_steps,"
                + "r.confidence,r.generated_at FROM ai_recommendations r JOIN issues i ON i.issue_id=r.issue_id "
                + "JOIN issue_types it ON it.issue_type_id=i.issue_type_id WHERE r.run_id=? AND r.scan_id=? ORDER BY r.issue_id",
                (rs, rowNum) -> new RecommendationItem(rs.getLong("issue_id"), rs.getLong("scan_id"),
                        rs.getString("issue_type"), rs.getString("severity"),
                        RecommendationPriority.valueOf(rs.getString("recommended_priority")), rs.getString("explanation"),
                        readJson(rs.getString("likely_causes"), STRING_LIST), rs.getString("business_impact"),
                        readJson(rs.getString("recommended_actions"), ACTION_LIST), readJson(rs.getString("risks"), STRING_LIST),
                        readJson(rs.getString("verification_steps"), STRING_LIST), rs.getBigDecimal("confidence"),
                        instant(rs.getObject("generated_at")), String.valueOf(run.get("model_name"))), runId, scanId);
        return new RecommendationRunResponse(runId, scanId, String.valueOf(run.get("status")),
                String.valueOf(run.get("model_name")), instant(run.get("started_at")), instant(run.get("completed_at")),
                (int) number(run.get("total_findings")), (int) number(run.get("completed_findings")),
                (String) run.get("failure_code"), List.copyOf(items));
    }

    private RecommendationRunSummary runSummary(Map<String, Object> run) {
        return new RecommendationRunSummary(number(run.get("run_id")), String.valueOf(run.get("status")),
                String.valueOf(run.get("model_name")), instant(run.get("started_at")), instant(run.get("completed_at")),
                (int) number(run.get("total_findings")), (int) number(run.get("completed_findings")),
                (String) run.get("failure_code"));
    }

    private String json(Object value) {
        try { return objectMapper.writeValueAsString(value); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Could not serialize recommendation content"); }
    }

    private <T> T readJson(Object value, TypeReference<T> type) {
        try {
            if (value instanceof byte[] bytes) return objectMapper.readValue(bytes, type);
            if (value instanceof String text) return objectMapper.readValue(text, type);
            if (value instanceof Map<?, ?> || value instanceof List<?>) return objectMapper.convertValue(value, type);
            return objectMapper.readValue(String.valueOf(value), type);
        } catch (IOException | IllegalArgumentException failure) {
            String typeName = value == null ? "null" : value.getClass().getName();
            throw new IllegalStateException("Stored recommendation JSON is invalid (column type " + typeName + ")");
        }
    }

    private static Instant instant(Object value) {
        if (value == null) return null;
        if (value instanceof Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof java.util.Date date) return date.toInstant();
        if (value instanceof Instant instant) return instant;
        return Timestamp.valueOf(String.valueOf(value)).toInstant();
    }

    private static long number(Object value) { return ((Number) Objects.requireNonNull(value)).longValue(); }
    private static RecommendationException notFound() { return new RecommendationException(HttpStatus.NOT_FOUND, "recommendations_not_found", "Recommendation run was not found"); }

    private record StoredFinding(long issueId, long scanId, String issueType, String severity, String tableName,
            String columnName, String relatedTable, String relatedColumn, long affectedRows, long totalRows,
            String detectorType, String ruleId, String contextJson) {
        NormalizedFinding normalized() {
            String safeIssueType = bounded(issueType, 40);
            String safeDetector = detectorType == null ? detectorFallback(safeIssueType) : bounded(detectorType, 60);
            String description = descriptionFor(safeIssueType, safeDetector);
            Map<String, Object> context = safeContext(contextJson);
            List<String> keys = safeIssueType.equals("DUPLICATE_EXACT") && columnName != null
                    ? java.util.Arrays.stream(columnName.split(",")).map(value -> bounded(value, MAX_INPUT_TEXT)).toList()
                    : List.of();
            return new NormalizedFinding(safeIssueType, safeDetector, description, bounded(severity, 16),
                    bounded(tableName, MAX_INPUT_TEXT), optional(columnName), optional(relatedTable), optional(relatedColumn),
                    affectedRows, totalRows, context, keys);
        }

        private static Map<String, Object> safeContext(String json) {
            if (json == null || json.isBlank()) return Map.of();
            try {
                Map<String, Object> source = new ObjectMapper().readValue(json,
                        new TypeReference<LinkedHashMap<String, Object>>() {});
                Map<String, Object> result = new LinkedHashMap<>();
                Object parent = source.get("parentDatabase");
                if (parent instanceof String text) result.put("parentDatabase", bounded(text, MAX_INPUT_TEXT));
                Object name = source.get("relationshipName");
                if (name instanceof String text && !text.isBlank()) result.put("relationshipName", bounded(text, MAX_INPUT_TEXT));
                Object rawMappings = source.get("columnMappings");
                if (rawMappings instanceof List<?> mappings && mappings.size() <= MAX_CONTEXT_MAPPINGS) {
                    List<Map<String, Object>> safeMappings = new ArrayList<>();
                    for (Object raw : mappings) {
                        if (!(raw instanceof Map<?, ?> mapping)) continue;
                        Object ordinal = mapping.get("ordinalPosition");
                        Object child = mapping.get("columnName");
                        Object parentColumn = mapping.get("referencedColumn");
                        if (ordinal instanceof Number number && child instanceof String childName
                                && parentColumn instanceof String parentName) {
                            safeMappings.add(Map.of("ordinalPosition", number.intValue(),
                                    "columnName", bounded(childName, MAX_INPUT_TEXT),
                                    "referencedColumn", bounded(parentName, MAX_INPUT_TEXT)));
                        }
                    }
                    if (!safeMappings.isEmpty()) result.put("columnMappings", List.copyOf(safeMappings));
                }
                return Map.copyOf(result);
            } catch (Exception ignored) {
                return Map.of();
            }
        }

        private static String detectorFallback(String issueType) {
            return switch (issueType) {
                case "NULL_VALUE" -> "required-columns";
                case "DUPLICATE_EXACT" -> "natural-key-duplicates";
                case "MISSING_FK", "BROKEN_TRACE_CHAIN" -> "configured-relationships";
                case "ORPHAN_RECORD" -> "relationship-integrity";
                default -> "unknown-detector";
            };
        }

        private static String descriptionFor(String issueType, String detector) {
            if (issueType.equals("ORPHAN_RECORD") && detector.equals("orphan-foreign-key")) {
                return "A child foreign-key value does not match a row in its referenced parent table.";
            }
            return switch (issueType) {
                case "NULL_VALUE" -> "A detector-required column contains null values.";
                case "DUPLICATE_EXACT" -> "Multiple rows share values for the configured natural key.";
                case "MISSING_FK" -> "A configured relationship is present but no corresponding foreign-key constraint is declared.";
                case "BROKEN_TRACE_CHAIN" -> "A configured parent-to-child traceability relationship has unmatched rows.";
                case "ORPHAN_RECORD" -> "A detected relationship contains references without a matching row on the other side.";
                default -> "A deterministic integrity detector reported this finding.";
            };
        }

        private static String optional(String value) { return value == null ? null : bounded(value, MAX_INPUT_TEXT); }
        private static String bounded(String value, int limit) {
            if (value == null) return "unknown";
            String clean = value.replaceAll("[\\p{Cntrl}]", "").strip();
            if (clean.length() > limit) clean = clean.substring(0, limit);
            return clean.isBlank() ? "unknown" : clean;
        }
    }
}
