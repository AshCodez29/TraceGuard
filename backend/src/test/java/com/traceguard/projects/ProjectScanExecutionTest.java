package com.traceguard.projects;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceguard.datasource.OrphanDetectionResponse;
import com.traceguard.datasource.OrphanDetectionService;
import com.traceguard.datasource.SchemaDiscoveryRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

class ProjectScanExecutionTest {
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final String ENCRYPTION_KEY = "test-scan-encryption-key";
    private final OrphanDetectionService detection = mock(OrphanDetectionService.class);
    private JdbcTemplate jdbc;
    private ProjectService service;

    @BeforeEach
    void setUp() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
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
            sql.execute("CREATE TABLE data_sources(source_id BIGINT PRIMARY KEY, name VARCHAR(80), jdbc_url VARCHAR(255), "
                    + "db_username VARCHAR(80), password_encrypted VARCHAR(255), schema_name VARCHAR(80), "
                    + "created_by BIGINT, project_id BIGINT, UNIQUE(source_id,project_id))");
            sql.execute("CREATE TABLE scans(scan_id BIGINT AUTO_INCREMENT PRIMARY KEY, source_id BIGINT NOT NULL, "
                    + "rule_pack_id BIGINT NOT NULL, started_by BIGINT NOT NULL, status VARCHAR(16) NOT NULL, "
                    + "created_at TIMESTAMP NULL, started_at TIMESTAMP NULL, "
                    + "finished_at TIMESTAMP NULL, issues_found INT NOT NULL DEFAULT 0, error_message VARCHAR(500), "
                    + "project_id BIGINT NOT NULL, FOREIGN KEY(source_id,project_id) REFERENCES data_sources(source_id,project_id))");
            sql.execute("INSERT INTO roles VALUES(1,'DEVELOPER')");
            sql.execute("INSERT INTO users VALUES(10,'owner','owner@example.test','unused',1,1),(11,'outsider','out@example.test','unused',1,1)");
            sql.execute("INSERT INTO projects VALUES(20,10),(21,10)");
            sql.execute("INSERT INTO rule_packs VALUES(30,'northwind-ecommerce',1)");
            sql.execute("INSERT INTO data_sources VALUES(40,'source','jdbc:mysql://db.test:3307/sales?useSSL=false',"
                    + "'reader','" + encrypt("secret-target-password") + "','sales',10,20)");
        }
        service = new ProjectService(jdbc, new ObjectMapper(), detection, ENCRYPTION_KEY, "db.test");
    }

    @Test
    void executesC2ThroughQueuedRunningAndCompletedAndReturnsDetectionResult() throws Exception {
        OrphanDetectionResponse detectionResult = result();
        when(detection.detect(any(SchemaDiscoveryRequest.class))).thenAnswer(invocation -> {
            var running = jdbc.queryForMap("SELECT status,started_at,finished_at FROM scans");
            assertEquals("RUNNING", running.get("status"));
            assertNotNull(running.get("started_at"));
            assertNull(running.get("finished_at"));
            return detectionResult;
        });

        Map<String, Object> response = service.scan(20, "owner");

        assertEquals("COMPLETED", response.get("status"));
        assertEquals(40L, ((Number) response.get("source_id")).longValue());
        assertEquals(detectionResult, response.get("orphanDetection"));
        assertNotNull(response.get("started_at"));
        assertNotNull(response.get("finished_at"));
        assertEquals(1, ((Number) response.get("issues_found")).intValue());
        var request = org.mockito.ArgumentCaptor.forClass(SchemaDiscoveryRequest.class);
        verify(detection).detect(request.capture());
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
    }

    @Test
    void detectorFailureMarksScanFailedWithSanitizedReason() {
        when(detection.detect(any(SchemaDiscoveryRequest.class)))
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
        when(detection.detect(any(SchemaDiscoveryRequest.class))).thenAnswer(invocation -> {
            bothExecuting.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return result();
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
            verify(detection, times(2)).detect(any(SchemaDiscoveryRequest.class));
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
