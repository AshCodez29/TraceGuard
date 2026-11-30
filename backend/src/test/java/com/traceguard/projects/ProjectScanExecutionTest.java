package com.traceguard.projects;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceguard.datasource.DataSourceConnectionService;
import com.traceguard.datasource.DetectedRelationship;
import com.traceguard.datasource.DetectionFinding;
import com.traceguard.datasource.DetectionRunResult;
import com.traceguard.datasource.OrphanDetectionResponse;
import com.traceguard.datasource.ScanDetectionService;
import com.traceguard.datasource.ScanRuleConfiguration;
import com.traceguard.datasource.SchemaDiscoveryService;
import com.traceguard.datasource.SchemaDiscoveryRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.web.server.ResponseStatusException;

class ProjectScanExecutionTest {
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final String ENCRYPTION_KEY = "test-scan-encryption-key";
    private final ScanDetectionService detection = mock(ScanDetectionService.class);
    private JdbcDataSource dataSource;
    private ObjectMapper objectMapper;
    private ScanFindingPersistenceService persistence;
    private JdbcTemplate jdbc;
    private ProjectService service;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:scan_execution_" + IDS.incrementAndGet() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
        try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE roles(role_id TINYINT PRIMARY KEY, name VARCHAR(20) NOT NULL)");
            sql.execute("CREATE TABLE users(user_id BIGINT PRIMARY KEY, username VARCHAR(50), email VARCHAR(120), "
                    + "password_hash VARCHAR(100), role_id TINYINT, enabled TINYINT)");
            sql.execute("CREATE TABLE projects(project_id BIGINT PRIMARY KEY, owner_id BIGINT NOT NULL)");
            sql.execute("CREATE TABLE project_assignments(project_id BIGINT, user_id BIGINT, access_level VARCHAR(20), "
                    + "PRIMARY KEY(project_id,user_id))");
            sql.execute("CREATE TABLE rule_packs(rule_pack_id BIGINT PRIMARY KEY, name VARCHAR(80), active TINYINT)");
            sql.execute("CREATE TABLE pack_column_rules(rule_id BIGINT AUTO_INCREMENT PRIMARY KEY, rule_pack_id BIGINT, "
                    + "table_name VARCHAR(64), column_name VARCHAR(64), rule_type VARCHAR(30))");
            sql.execute("CREATE TABLE traceability_chains(chain_id BIGINT AUTO_INCREMENT PRIMARY KEY, rule_pack_id BIGINT)");
            sql.execute("CREATE TABLE chain_steps(step_id BIGINT AUTO_INCREMENT PRIMARY KEY, chain_id BIGINT, kind VARCHAR(20), "
                    + "from_table VARCHAR(64), from_column VARCHAR(64), to_table VARCHAR(64), to_column VARCHAR(64), step_order INT)");
            sql.execute("CREATE TABLE data_sources(source_id BIGINT PRIMARY KEY, name VARCHAR(80), jdbc_url VARCHAR(255), "
                    + "db_username VARCHAR(80), password_encrypted VARCHAR(255), schema_name VARCHAR(80), "
                    + "created_by BIGINT, project_id BIGINT, UNIQUE(source_id,project_id))");
            sql.execute("CREATE TABLE scans(scan_id BIGINT AUTO_INCREMENT PRIMARY KEY, source_id BIGINT NOT NULL, "
                    + "rule_pack_id BIGINT NOT NULL, started_by BIGINT NOT NULL, status VARCHAR(16) NOT NULL, "
                    + "created_at TIMESTAMP NULL, started_at TIMESTAMP NULL, "
                    + "finished_at TIMESTAMP NULL, issues_found INT NOT NULL DEFAULT 0, error_message VARCHAR(500), "
                    + "project_id BIGINT NOT NULL, FOREIGN KEY(source_id,project_id) REFERENCES data_sources(source_id,project_id))");
            sql.execute("CREATE TABLE issue_types(issue_type_id INT PRIMARY KEY, code VARCHAR(30) UNIQUE, description VARCHAR(200))");
            sql.execute("CREATE TABLE issues(issue_id BIGINT AUTO_INCREMENT PRIMARY KEY, scan_id BIGINT NOT NULL, "
                    + "issue_type_id INT NOT NULL, severity VARCHAR(16), table_name VARCHAR(64) NOT NULL, column_name VARCHAR(64), "
                    + "related_table VARCHAR(64), related_column VARCHAR(64), affected_rows BIGINT NOT NULL, total_rows BIGINT NOT NULL, "
                    + "status VARCHAR(16) DEFAULT 'OPEN', created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, "
                    + "FOREIGN KEY(scan_id) REFERENCES scans(scan_id))");
            sql.execute("CREATE TABLE issue_detection_context(issue_id BIGINT PRIMARY KEY, detector_type VARCHAR(60) NOT NULL, "
                    + "rule_id VARCHAR(255), context_json JSON NOT NULL)");
            sql.execute("CREATE TABLE issue_samples(sample_id BIGINT AUTO_INCREMENT PRIMARY KEY, issue_id BIGINT NOT NULL, "
                    + "sample_order INT NOT NULL, sample_json JSON NOT NULL, FOREIGN KEY(issue_id) REFERENCES issues(issue_id))");
            sql.execute("CREATE TABLE scan_relationships(rel_id BIGINT AUTO_INCREMENT PRIMARY KEY, scan_id BIGINT NOT NULL, "
                    + "from_table VARCHAR(64) NOT NULL, from_column VARCHAR(64) NOT NULL, to_table VARCHAR(64) NOT NULL, "
                    + "to_column VARCHAR(64) NOT NULL, origin VARCHAR(16) NOT NULL, status VARCHAR(16) NOT NULL, "
                    + "confidence DECIMAL(4,3), method VARCHAR(30), reasoning VARCHAR(500), "
                    + "UNIQUE(scan_id,from_table,from_column,to_table,to_column), FOREIGN KEY(scan_id) REFERENCES scans(scan_id))");
            sql.execute("INSERT INTO issue_types VALUES(1,'ORPHAN_RECORD','Orphan record')");
            sql.execute("INSERT INTO roles VALUES(1,'DEVELOPER')");
            sql.execute("INSERT INTO users VALUES(10,'owner','owner@example.test','unused',1,1),(11,'outsider','out@example.test','unused',1,1)");
            sql.execute("INSERT INTO projects VALUES(20,10),(21,10)");
            sql.execute("INSERT INTO rule_packs VALUES(30,'northwind-ecommerce',1)");
            sql.execute("INSERT INTO data_sources VALUES(40,'source','jdbc:mysql://db.test:3307/sales?useSSL=false',"
                    + "'reader','" + encrypt("secret-target-password") + "','sales',10,20)");
        }
        objectMapper = new ObjectMapper();
        persistence = new ScanFindingPersistenceService(jdbc, objectMapper, new DataSourceTransactionManager(dataSource));
        service = new ProjectService(jdbc, detection,
                persistence,
                mock(DataSourceConnectionService.class), mock(SchemaDiscoveryService.class), ENCRYPTION_KEY);
    }

    @Test
    void executesC2ThroughQueuedRunningAndCompletedAndReturnsDetectionResult() throws Exception {
        OrphanDetectionResponse detectionResult = result();
        DetectionRunResult runResult = runResult(detectionResult);
        when(detection.detect(any(SchemaDiscoveryRequest.class), any(ScanRuleConfiguration.class))).thenAnswer(invocation -> {
            var running = jdbc.queryForMap("SELECT status,started_at,finished_at FROM scans");
            assertEquals("RUNNING", running.get("status"));
            assertNotNull(running.get("started_at"));
            assertNull(running.get("finished_at"));
            return runResult;
        });

        Map<String, Object> response = service.scan(20, "owner");

        assertEquals("COMPLETED", response.get("status"));
        assertEquals(40L, ((Number) response.get("source_id")).longValue());
        assertEquals(detectionResult, response.get("orphanDetection"));
        assertEquals(1, ((Number) ((Map<?, ?>) response.get("detectionSummary")).get("issuesFound")).intValue());
        assertNotNull(response.get("started_at"));
        assertNotNull(response.get("finished_at"));
        assertEquals(1, ((Number) response.get("issues_found")).intValue());
        var request = org.mockito.ArgumentCaptor.forClass(SchemaDiscoveryRequest.class);
        verify(detection).detect(request.capture(), any(ScanRuleConfiguration.class));
        assertEquals("db.test", request.getValue().host());
        assertEquals(3307, request.getValue().port());
        assertEquals("sales", request.getValue().database());
        assertEquals("reader", request.getValue().username());
        assertEquals("secret-target-password", request.getValue().password());
        assertFalse(response.toString().contains("secret-target-password"));

        var persisted = jdbc.queryForMap("SELECT status,created_at,started_at,finished_at,issues_found,error_message "
                + "FROM scans WHERE scan_id=?", response.get("scan_id"));
        assertEquals("COMPLETED", persisted.get("status"));
        assertNotNull(persisted.get("started_at"));
        assertNotNull(persisted.get("finished_at"));
        assertEquals(1, ((Number) persisted.get("issues_found")).intValue());
        assertNull(persisted.get("error_message"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM issues", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM scan_relationships", Integer.class));
        var sample = jdbc.queryForObject("SELECT CAST(sample_json AS VARCHAR) FROM issue_samples", String.class);
        assertTrue(sample.contains("orphan-foreign-key"));
        assertTrue(sample.contains("scanId"));
        assertFalse(sample.contains("secret-target-password"));
        List<Map<String,Object>> retrieved = service.scanIssues(((Number) response.get("scan_id")).longValue());
        assertEquals(1, retrieved.size());
        assertEquals("ORPHAN_RECORD", retrieved.get(0).get("issue_type"));
        assertEquals(1, ((List<?>) retrieved.get(0).get("evidence")).size());
    }

    @Test
    void detectorFailureMarksScanFailedWithSanitizedReason() {
        when(detection.detect(any(SchemaDiscoveryRequest.class), any(ScanRuleConfiguration.class)))
                .thenThrow(new IllegalStateException("password=secret jdbc:mysql://internal/db"));

        ResponseStatusException failure = assertThrows(ResponseStatusException.class, () -> service.scan(20, "owner"));

        assertEquals(HttpStatus.BAD_GATEWAY, failure.getStatusCode());
        assertTrue(failure.getReason().contains("failure status was recorded"));
        assertFalse(failure.getReason().contains("secret"));
        var persisted = jdbc.queryForMap("SELECT status,started_at,finished_at,error_message FROM scans");
        assertEquals("FAILED", persisted.get("status"));
        assertNotNull(persisted.get("started_at"));
        assertNotNull(persisted.get("finished_at"));
        assertEquals("Scan failed while analyzing the target datasource", persisted.get("error_message"));
        assertFalse(persisted.get("error_message").toString().contains("secret"));
    }

    @Test
    void persistenceFailureRollsBackIssuesAndMarksScanFailed() {
        when(detection.detect(any(SchemaDiscoveryRequest.class), any(ScanRuleConfiguration.class)))
                .thenReturn(new DetectionRunResult(Map.of(), List.of(
                        new DetectionFinding("test", "ORPHAN_RECORD", "HIGH", "orders", "customer_id",
                                "customers", "id", 1, 2, null, List.of(Map.of("id", "1"))),
                        new DetectionFinding("test", "UNKNOWN_TYPE", "LOW", "orders", "id", null, null,
                                1, 1, null, List.of(Map.of("id", "1"))))));

        ResponseStatusException failure = assertThrows(ResponseStatusException.class, () -> service.scan(20, "owner"));

        assertEquals(HttpStatus.BAD_GATEWAY, failure.getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM issues", Integer.class));
        assertEquals("FAILED", jdbc.queryForObject("SELECT status FROM scans", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT issues_found FROM scans", Integer.class));
    }

    @Test
    void recoversTheScanIdentifierOnTheInsertConnectionWhenGeneratedKeysAreUnavailable() {
        JdbcTemplate withoutGeneratedKeys = new JdbcTemplate(withoutScanGeneratedKeys(dataSource));
        service = new ProjectService(withoutGeneratedKeys, detection, persistence,
                mock(DataSourceConnectionService.class), mock(SchemaDiscoveryService.class), ENCRYPTION_KEY);
        when(detection.detect(any(SchemaDiscoveryRequest.class), any(ScanRuleConfiguration.class)))
                .thenReturn(runResult(result()));

        Map<String, Object> response = service.scan(20, "owner");

        assertEquals("COMPLETED", response.get("status"));
        assertEquals(1L, ((Number) response.get("scan_id")).longValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM scans WHERE status='COMPLETED'", Integer.class));
    }

    @Test
    void rejectsUnauthorizedProjectAndDoesNotCreateAScan() {
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> service.scan(20, "outsider"));

        assertEquals(HttpStatus.FORBIDDEN, failure.getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM scans", Integer.class));
        verifyNoInteractions(detection);
    }

    @Test
    void cannotUseDatasourceAttachedToAnotherProject() {
        ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                () -> service.scan(21, "owner"));

        assertEquals(HttpStatus.NOT_FOUND, failure.getStatusCode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM scans", Integer.class));
        verifyNoInteractions(detection);
    }

    @Test
    void simultaneousRequestsCreateDistinctScansAndNeverClaimOneScanTwice() throws Exception {
        CountDownLatch bothExecuting = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        when(detection.detect(any(SchemaDiscoveryRequest.class), any(ScanRuleConfiguration.class))).thenAnswer(invocation -> {
            bothExecuting.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return runResult(result());
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> first = executor.submit(() -> service.scan(20, "owner"));
            Future<Map<String, Object>> second = executor.submit(() -> service.scan(20, "owner"));
            assertTrue(bothExecuting.await(5, TimeUnit.SECONDS));
            release.countDown();
            Map<String, Object> firstResult = first.get(5, TimeUnit.SECONDS);
            Map<String, Object> secondResult = second.get(5, TimeUnit.SECONDS);

            assertNotEquals(firstResult.get("scan_id"), secondResult.get("scan_id"));
            assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM scans WHERE status='COMPLETED'", Integer.class));
            verify(detection, times(2)).detect(any(SchemaDiscoveryRequest.class), any(ScanRuleConfiguration.class));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private static OrphanDetectionResponse result() {
        return new OrphanDetectionResponse("mysql", "sales", 1, 0,
                List.of(new OrphanDetectionResponse.Finding("fk_order_customer", "orders", "customer_id",
                        "sales", "customers", "id", 3, List.of("999"))), List.of());
    }

    private static DetectionRunResult runResult(OrphanDetectionResponse orphan) {
        return new DetectionRunResult(Map.of("required-columns", new com.traceguard.datasource.DetectorSummary(
                "required-columns", 0, 0, 0, List.of()), "orphan-detection", orphan),
                List.of(new DetectionFinding("orphan-foreign-key", "ORPHAN_RECORD", "HIGH", "orders",
                        "customer_id", "customers", "id", 1, 10, "fk_order_customer",
                        List.of(Map.of("customer_id", "999")))),
                List.of(new DetectedRelationship("orders", "parent_id", "parents", "id")));
    }

    private static DataSource withoutScanGeneratedKeys(DataSource delegate) {
        return new DelegatingDataSource(delegate) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection connection = super.getConnection();
                return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                        new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                            if (method.getName().equals("prepareStatement") && args != null && args.length >= 2
                                    && args[0] instanceof String sql && sql.startsWith("INSERT INTO scans(")) {
                                PreparedStatement statement = (PreparedStatement) invoke(connection, method, args);
                                return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
                                        new Class<?>[]{PreparedStatement.class}, (statementProxy, statementMethod, statementArgs) -> {
                                            if (statementMethod.getName().equals("getGeneratedKeys")) {
                                                throw new SQLException("Generated keys unavailable");
                                            }
                                            return invoke(statement, statementMethod, statementArgs);
                                        });
                            }
                            return invoke(connection, method, args);
                        });
            }
        };
    }

    private static Object invoke(Object receiver, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(receiver, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static String encrypt(String plainText) throws Exception {
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        byte[] key = MessageDigest.getInstance("SHA-256").digest(ENCRYPTION_KEY.getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] encrypted = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
        ByteBuffer combined = ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted);
        return Base64.getEncoder().encodeToString(combined.array());
    }
}
