package com.traceguard.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceguard.projects.ProjectService;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.web.server.ResponseStatusException;

class RecommendationServiceTest {
    private JdbcDataSource dataSource;
    private JdbcTemplate jdbc;
    private ProjectService projects;
    private RecommendationProvider provider;
    private RecommendationService service;
    private GeminiProperties properties;
    private ExecutorService providerExecutor;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:recommendations_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
        try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE scans(scan_id BIGINT PRIMARY KEY,status VARCHAR(20))");
            sql.execute("CREATE TABLE users(user_id BIGINT PRIMARY KEY,username VARCHAR(50),enabled BOOLEAN)");
            sql.execute("CREATE TABLE issue_types(issue_type_id INT PRIMARY KEY,code VARCHAR(40))");
            sql.execute("CREATE TABLE issues(issue_id BIGINT PRIMARY KEY,scan_id BIGINT,issue_type_id INT,severity VARCHAR(20),"
                    + "table_name VARCHAR(64),column_name VARCHAR(255),related_table VARCHAR(64),related_column VARCHAR(255),"
                    + "affected_rows BIGINT,total_rows BIGINT)");
            sql.execute("CREATE TABLE issue_detection_context(issue_id BIGINT PRIMARY KEY,detector_type VARCHAR(60),"
                    + "rule_id VARCHAR(255),context_json VARCHAR(4000))");
            sql.execute("CREATE TABLE issue_samples(sample_id BIGINT PRIMARY KEY,issue_id BIGINT,sample_order INT,sample_json VARCHAR(4000))");
            sql.execute("CREATE TABLE ai_recommendation_runs(run_id BIGINT AUTO_INCREMENT PRIMARY KEY,scan_id BIGINT,created_by BIGINT,"
                    + "status VARCHAR(20),model_name VARCHAR(80),prompt_version VARCHAR(20),total_findings INT,completed_findings INT DEFAULT 0,"
                    + "failure_code VARCHAR(40),started_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,completed_at TIMESTAMP,"
                    + "last_progress_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                    + "active_scan_id BIGINT GENERATED ALWAYS AS (CASE WHEN status='IN_PROGRESS' THEN scan_id ELSE NULL END),"
                    + "UNIQUE(active_scan_id))");
            sql.execute("CREATE TABLE ai_recommendations(recommendation_id BIGINT AUTO_INCREMENT PRIMARY KEY,run_id BIGINT,scan_id BIGINT,"
                    + "issue_id BIGINT,recommended_priority VARCHAR(20),explanation TEXT,likely_causes VARCHAR(4000),business_impact TEXT,"
                    + "recommended_actions VARCHAR(4000),risks VARCHAR(4000),verification_steps VARCHAR(4000),confidence DECIMAL(4,3),generated_at TIMESTAMP,"
                    + "UNIQUE(run_id,issue_id))");
            sql.execute("INSERT INTO scans VALUES(70,'COMPLETED')");
            sql.execute("INSERT INTO users VALUES(5,'owner',TRUE)");
            sql.execute("INSERT INTO issue_types VALUES(1,'NULL_VALUE'),(2,'DUPLICATE_EXACT'),(3,'MISSING_FK'),(4,'ORPHAN_RECORD')");
        }
        projects = mock(ProjectService.class);
        when(projects.authorizedScanDetail(anyLong(), anyString())).thenReturn(Map.of("scan_id", 70L, "project_id", 9L, "status", "COMPLETED"));
        provider = mock(RecommendationProvider.class);
        properties = new GeminiProperties();
        properties.setApiKey("test-key");
        properties.setModel("gemini-test");
        properties.setBatchSize(5);
        properties.setMaxFindingsPerScan(100);
        providerExecutor = Executors.newFixedThreadPool(2);
        service = new RecommendationService(jdbc, projects, provider, properties, new ObjectMapper(),
                new DataSourceTransactionManager(dataSource), new Semaphore(2), providerExecutor);
    }

    @AfterEach
    void shutDownProviderExecutor() {
        providerExecutor.shutdownNow();
    }

    @Test
    void mapsAllDetectorFamiliesAndCompositeRelationshipWithoutSendingEvidenceValues() throws Exception {
        addFinding(101, "NULL_VALUE", "required-columns", "HIGH", "orders", "customer_id", null, null, "{}", "11");
        addFinding(102, "DUPLICATE_EXACT", "natural-key-duplicates", "MEDIUM", "orders", "order_no,tenant_id", null, null, "{}", "12");
        addFinding(103, "MISSING_FK", "configured-relationships", "MEDIUM", "orders", "customer_id", "customers", "id", "{}", "13");
        addFinding(104, "ORPHAN_RECORD", "orphan-foreign-key", "HIGH", "line_items", null, "orders", null,
                "{\"parentDatabase\":\"northwind\",\"relationshipName\":\"fk_lines_orders\",\"columnMappings\":["
                        + "{\"ordinalPosition\":1,\"columnName\":\"order_id\",\"referencedColumn\":\"order_id\"},"
                        + "{\"ordinalPosition\":2,\"columnName\":\"tenant_id\",\"referencedColumn\":\"tenant_id\"}]}", "14");
        jdbc.update("INSERT INTO issue_samples VALUES(1,104,1,?)", "{\"tenant_id\":\"raw-customer-value\"}");
        when(provider.generate(anyList())).thenAnswer(invocation -> content(invocation.<List<NormalizedFinding>>getArgument(0).size()));

        RecommendationRunResponse response = service.generate(70, "owner", null);

        assertEquals("COMPLETED", response.status());
        assertEquals(4, response.recommendations().size());
        var captured = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(provider).generate(captured.capture());
        List<NormalizedFinding> sent = captured.getValue();
        assertEquals(List.of("required-columns", "natural-key-duplicates", "configured-relationships", "orphan-foreign-key"),
                sent.stream().map(NormalizedFinding::detectorType).toList());
        assertEquals(List.of("order_id", "tenant_id"),
                ((List<Map<String, Object>>) sent.get(3).relationshipMetadata().get("columnMappings")).stream()
                        .map(mapping -> (String) mapping.get("columnName")).toList());
        assertFalse(sent.toString().contains("raw-customer-value"));
        assertFalse(sent.toString().contains("ruleId"));
        assertEquals("HIGH", jdbc.queryForObject("SELECT severity FROM issues WHERE issue_id=104", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM issue_samples WHERE sample_json LIKE '%raw-customer-value%'", Integer.class));
    }

    @Test
    void emptyScanIsPersistedWithoutCallingGemini() throws Exception {
        RecommendationRunResponse response = service.generate(70, "owner", null);
        assertEquals("NO_FINDINGS", response.status());
        assertTrue(response.recommendations().isEmpty());
        verifyNoInteractions(provider);
    }

    @Test
    void preservesSuccessfulBatchesWhenLaterBatchFails() throws Exception {
        addFinding(201, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "1");
        addFinding(202, "NULL_VALUE", "required-columns", "HIGH", "orders", "b", null, null, "{}", "1");
        addFinding(203, "NULL_VALUE", "required-columns", "HIGH", "orders", "c", null, null, "{}", "1");
        properties.setBatchSize(2);
        AtomicInteger calls = new AtomicInteger();
        when(provider.generate(anyList())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) throw new GeminiProviderException("RATE_LIMITED");
            return content(invocation.<List<NormalizedFinding>>getArgument(0).size());
        });

        RecommendationRunResponse response = service.generate(70, "owner", null);

        assertEquals("PARTIAL", response.status());
        assertEquals("RATE_LIMITED", response.errorCode());
        assertEquals(2, response.completedFindings());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendations", Integer.class));
    }

    @Test
    void rejectsInvalidProviderContentWithoutChangingDeterministicFinding() throws Exception {
        addFinding(250, "NULL_VALUE", "required-columns", "HIGH", "orders", "customer_id", null, null, "{}", "2");
        when(provider.generate(anyList())).thenReturn(List.of(new RecommendationContent("URGENT", "Explanation",
                List.of("Cause"), "Impact", List.of(new RecommendationAction("Review", "Description", "Approach", "", "LOW")),
                List.of("Risk"), List.of("Verify"), new java.math.BigDecimal("0.7"))));

        RecommendationException error = assertThrows(RecommendationException.class,
                () -> service.generate(70, "owner", null));

        assertEquals(HttpStatus.BAD_GATEWAY, error.status());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendations", Integer.class));
        assertEquals("HIGH", jdbc.queryForObject("SELECT severity FROM issues WHERE issue_id=250", String.class));
        assertEquals("FAILED", jdbc.queryForObject("SELECT status FROM ai_recommendation_runs", String.class));
    }

    @Test
    void overallDeadlineStopsLaterBatchAndPreservesEarlierBatch() throws Exception {
        addFinding(251, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "2");
        addFinding(252, "NULL_VALUE", "required-columns", "HIGH", "orders", "b", null, null, "{}", "2");
        properties.setBatchSize(1);
        properties.setOverallDeadlineMillis(150);
        AtomicInteger calls = new AtomicInteger();
        when(provider.generate(anyList())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 2) Thread.sleep(2_000);
            return content(1);
        });

        RecommendationRunResponse response = service.generate(70, "owner", null);

        assertEquals("PARTIAL", response.status());
        assertEquals("DEADLINE_EXCEEDED", response.errorCode());
        assertEquals(1, response.completedFindings());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendations", Integer.class));
        assertEquals(2, calls.get());
    }

    @Test
    void overallDeadlineWithNoSuccessfulBatchReturnsGatewayTimeout() throws Exception {
        addFinding(253, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "2");
        properties.setOverallDeadlineMillis(100);
        when(provider.generate(anyList())).thenAnswer(invocation -> {
            Thread.sleep(2_000);
            return content(1);
        });

        RecommendationException error = assertThrows(RecommendationException.class,
                () -> service.generate(70, "owner", null));

        assertEquals(HttpStatus.GATEWAY_TIMEOUT, error.status());
        assertEquals("FAILED", jdbc.queryForObject("SELECT status FROM ai_recommendation_runs", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendations", Integer.class));
    }

    @Test
    void globalGenerationSlotsRejectDifferentScansWithoutCreatingRun() throws Exception {
        addFinding(254, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "2");
        addFindingForScan(71, 255, "NULL_VALUE", "required-columns", "HIGH", "orders", "b", "{}", "2");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(provider.generate(anyList())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return content(invocation.<List<NormalizedFinding>>getArgument(0).size());
        });
        service = new RecommendationService(jdbc, projects, provider, properties, new ObjectMapper(),
                new DataSourceTransactionManager(dataSource), new Semaphore(1), providerExecutor);

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<RecommendationRunResponse> first = caller.submit(() -> service.generate(70, "owner", null));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            RecommendationException capacity = assertThrows(RecommendationException.class,
                    () -> service.generate(71, "owner", null));
            assertEquals(HttpStatus.TOO_MANY_REQUESTS, capacity.status());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendation_runs WHERE scan_id=71", Integer.class));
            release.countDown();
            assertEquals("COMPLETED", first.get(5, TimeUnit.SECONDS).status());
        } finally {
            release.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void staleRunRecoveryPreservesPartialRecommendationsAndMarksTerminalStatus() throws Exception {
        addFinding(256, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "2");
        long old = System.currentTimeMillis() - properties.getMaxActiveRunAgeMillis() - 10_000;
        jdbc.update("INSERT INTO ai_recommendation_runs(run_id,scan_id,created_by,status,model_name,prompt_version,total_findings,completed_findings,started_at,last_progress_at) "
                        + "VALUES(800,70,5,'IN_PROGRESS','gemini-test','1',1,1,?,?)", new java.sql.Timestamp(old), new java.sql.Timestamp(old));
        jdbc.update("INSERT INTO ai_recommendations(run_id,scan_id,issue_id,recommended_priority,explanation,likely_causes,business_impact,"
                        + "recommended_actions,risks,verification_steps,confidence,generated_at) VALUES(800,70,256,'HIGH','safe', '[\"cause\"]',"
                        + "'impact','[]','[\"risk\"]','[\"verify\"]',0.7,CURRENT_TIMESTAMP)");

        ScanRecommendationsResponse response = service.get(70, "owner", null);

        assertEquals("PARTIAL", response.status());
        assertEquals(1, response.latestRun().recommendations().size());
        assertEquals("STALE_RUN_RECOVERED", jdbc.queryForObject("SELECT failure_code FROM ai_recommendation_runs WHERE run_id=800", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendations WHERE run_id=800", Integer.class));
        verifyNoInteractions(provider);
    }

    @Test
    void recentInProgressRunIsNotRecoveredAsStale() throws Exception {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO ai_recommendation_runs(run_id,scan_id,created_by,status,model_name,prompt_version,total_findings,started_at,last_progress_at) "
                        + "VALUES(801,70,5,'IN_PROGRESS','gemini-test','1',0,?,?)", new java.sql.Timestamp(now), new java.sql.Timestamp(now));

        ScanRecommendationsResponse response = service.get(70, "owner", null);

        assertEquals("IN_PROGRESS", response.status());
        assertNull(jdbc.queryForObject("SELECT failure_code FROM ai_recommendation_runs WHERE run_id=801", String.class));
    }

    @Test
    void defaultPostIsIdempotentAndExplicitRegenerationPreservesHistory() throws Exception {
        addFinding(301, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "1");
        when(provider.generate(anyList())).thenAnswer(invocation -> content(invocation.<List<NormalizedFinding>>getArgument(0).size()));
        RecommendationRunResponse first = service.generate(70, "owner", null);
        RecommendationRunResponse repeated = service.generate(70, "owner", null);
        RecommendationRunResponse regenerated = service.generate(70, "owner", new GenerateRecommendationsRequest(true));

        assertEquals(first.runId(), repeated.runId());
        assertNotEquals(first.runId(), regenerated.runId());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendation_runs", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendations", Integer.class));
        assertEquals(2, service.get(70, "owner", null).history().size());
        verify(provider, times(2)).generate(anyList());
    }

    @Test
    void concurrentGenerationForSameScanIsRejected() throws Exception {
        addFinding(401, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "1");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(provider.generate(anyList())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return content(invocation.<List<NormalizedFinding>>getArgument(0).size());
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<RecommendationRunResponse> first = executor.submit(() -> service.generate(70, "owner", null));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            RecommendationException conflict = assertThrows(RecommendationException.class,
                    () -> service.generate(70, "owner", new GenerateRecommendationsRequest(true)));
            assertEquals(HttpStatus.CONFLICT, conflict.status());
            release.countDown();
            assertEquals("COMPLETED", first.get(5, TimeUnit.SECONDS).status());
            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendation_runs", Integer.class));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void authorizationFailurePreventsProviderCallAndPersistence() throws Exception {
        when(projects.authorizedScanDetail(70L, "outsider"))
                .thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "forbidden"));
        addFinding(501, "NULL_VALUE", "required-columns", "HIGH", "orders", "a", null, null, "{}", "1");
        assertThrows(ResponseStatusException.class, () -> service.generate(70, "outsider", null));
        verifyNoInteractions(provider);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendation_runs", Integer.class));
    }

    private void addFinding(long issueId, String type, String detector, String severity, String table,
            String column, String relatedTable, String relatedColumn, String context, String rows) throws Exception {
        addFindingForScan(70, issueId, type, detector, severity, table, column, context, rows, relatedTable, relatedColumn);
    }

    private void addFindingForScan(long scanId, long issueId, String type, String detector, String severity, String table,
            String column, String context, String rows) throws Exception {
        addFindingForScan(scanId, issueId, type, detector, severity, table, column, context, rows, null, null);
    }

    private void addFindingForScan(long scanId, long issueId, String type, String detector, String severity, String table,
            String column, String context, String rows, String relatedTable, String relatedColumn) throws Exception {
        int typeId = jdbc.queryForObject("SELECT issue_type_id FROM issue_types WHERE code=?", Integer.class, type);
        jdbc.update("INSERT INTO issues(issue_id,scan_id,issue_type_id,severity,table_name,column_name,related_table,related_column,affected_rows,total_rows) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,100)", issueId, scanId, typeId, severity, table, column, relatedTable, relatedColumn, Long.valueOf(rows));
        jdbc.update("INSERT INTO issue_detection_context(issue_id,detector_type,rule_id,context_json) VALUES(?,?,?,?)",
                issueId, detector, "777", context);
    }

    private static List<RecommendationContent> content(int count) {
        List<RecommendationContent> result = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            result.add(new RecommendationContent("HIGH", "Explanation grounded in detector facts.", List.of("Possible upstream omission."),
                    "Dependent processing may encounter incomplete data.", List.of(new RecommendationAction("Inspect source", "Review input mapping.",
                            "Compare source and target values using an authorized analyst.", "", "LOW")),
                    List.of("A data change may affect consumers."), List.of("Run the integrity scan again."), new java.math.BigDecimal("0.700")));
        }
        return result;
    }
}
