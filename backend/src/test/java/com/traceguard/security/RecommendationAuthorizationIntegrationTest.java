package com.traceguard.security;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceguard.ai.GeminiProperties;
import com.traceguard.ai.RecommendationProvider;
import com.traceguard.ai.RecommendationService;
import com.traceguard.datasource.DataSourceConnectionService;
import com.traceguard.datasource.ScanDetectionService;
import com.traceguard.datasource.SchemaDiscoveryService;
import com.traceguard.projects.ProjectService;
import com.traceguard.projects.ScanFindingPersistenceService;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(controllers = com.traceguard.ai.RecommendationController.class)
@Import({SecurityConfiguration.class, SecurityTestBeans.class, RecommendationAuthorizationIntegrationTest.TestConfigurationBeans.class})
class RecommendationAuthorizationIntegrationTest {
    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void seedApplicationDatabase() throws Exception {
        try (Connection connection = jdbc.getDataSource().getConnection(); Statement sql = connection.createStatement()) {
            for (String table : List.of("ai_recommendations", "ai_recommendation_runs", "issue_detection_context",
                    "issues", "issue_types", "scans", "project_assignments", "projects", "users", "roles")) {
                sql.execute("DROP TABLE IF EXISTS " + table);
            }
            sql.execute("CREATE TABLE roles(role_id BIGINT PRIMARY KEY,name VARCHAR(30))");
            sql.execute("CREATE TABLE users(user_id BIGINT PRIMARY KEY,username VARCHAR(50),enabled BOOLEAN,role_id BIGINT)");
            sql.execute("CREATE TABLE projects(project_id BIGINT PRIMARY KEY,owner_id BIGINT)");
            sql.execute("CREATE TABLE project_assignments(project_id BIGINT,user_id BIGINT,access_level VARCHAR(30))");
            sql.execute("CREATE TABLE scans(scan_id BIGINT PRIMARY KEY,project_id BIGINT,source_id BIGINT,rule_pack_id BIGINT,started_by BIGINT,"
                    + "status VARCHAR(20),started_at TIMESTAMP,finished_at TIMESTAMP,issues_found INT,error_message VARCHAR(500))");
            sql.execute("CREATE TABLE issue_types(issue_type_id INT PRIMARY KEY,code VARCHAR(40))");
            sql.execute("CREATE TABLE issues(issue_id BIGINT PRIMARY KEY,scan_id BIGINT,issue_type_id INT,severity VARCHAR(20),"
                    + "table_name VARCHAR(64),column_name VARCHAR(64),related_table VARCHAR(64),related_column VARCHAR(64),"
                    + "affected_rows BIGINT,total_rows BIGINT)");
            sql.execute("CREATE TABLE issue_detection_context(issue_id BIGINT PRIMARY KEY,detector_type VARCHAR(60),rule_id VARCHAR(255),context_json VARCHAR(4000))");
            sql.execute("CREATE TABLE ai_recommendation_runs(run_id BIGINT AUTO_INCREMENT PRIMARY KEY,scan_id BIGINT,created_by BIGINT,status VARCHAR(20),"
                    + "model_name VARCHAR(80),prompt_version VARCHAR(20),total_findings INT,completed_findings INT DEFAULT 0,failure_code VARCHAR(40),"
                    + "started_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,completed_at TIMESTAMP,last_progress_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,"
                    + "active_scan_id BIGINT GENERATED ALWAYS AS (CASE WHEN status='IN_PROGRESS' THEN scan_id ELSE NULL END),UNIQUE(active_scan_id))");
            sql.execute("CREATE TABLE ai_recommendations(recommendation_id BIGINT AUTO_INCREMENT PRIMARY KEY,run_id BIGINT,scan_id BIGINT,issue_id BIGINT,"
                    + "recommended_priority VARCHAR(20),explanation TEXT,likely_causes VARCHAR(4000),business_impact TEXT,recommended_actions VARCHAR(4000),"
                    + "risks VARCHAR(4000),verification_steps VARCHAR(4000),confidence DECIMAL(4,3),generated_at TIMESTAMP)");
            sql.execute("INSERT INTO roles VALUES(1,'DEVELOPER'),(2,'ADMIN'),(3,'AUDITOR')");
            sql.execute("INSERT INTO users VALUES(1,'priya',TRUE,1),(2,'admin',TRUE,2),(3,'auditor',TRUE,3),(4,'outsider',TRUE,1)");
            sql.execute("INSERT INTO projects VALUES(10,1),(20,4)");
            sql.execute("INSERT INTO project_assignments VALUES(10,3,'READER')");
            sql.execute("INSERT INTO scans VALUES(100,10,1,1,1,'COMPLETED',CURRENT_TIMESTAMP,NULL,0,NULL),"
                    + "(101,20,1,1,4,'COMPLETED',CURRENT_TIMESTAMP,NULL,0,NULL)");
        }
    }

    @Test
    void bothEndpointsRequireAuthentication() throws Exception {
        mockMvc.perform(get("/api/scans/100/recommendations")).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/scans/100/recommendations")).andExpect(status().isUnauthorized());
    }

    @Test
    void ownerAdminAndAssignedReaderCanReadAndGenerate() throws Exception {
        postAs("priya", "DEVELOPER", 100).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("NO_FINDINGS"));
        getAs("admin", "ADMIN", 100).andExpect(status().isOk());
        getAs("auditor", "AUDITOR", 100).andExpect(status().isOk());
        postAs("auditor", "AUDITOR", 100).andExpect(status().isOk());
    }

    @Test
    void otherProjectUserCannotReadOrRegenerate() throws Exception {
        postAs("priya", "DEVELOPER", 100).andExpect(status().isOk());
        getAs("outsider", "DEVELOPER", 100).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/scans/100/recommendations")
                        .header("Authorization", bearer("outsider", "DEVELOPER"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"regenerate\":true}"))
                .andExpect(status().isForbidden());
        org.junit.jupiter.api.Assertions.assertEquals(1,
                jdbc.queryForObject("SELECT COUNT(*) FROM ai_recommendation_runs WHERE scan_id=100", Integer.class));
    }

    @Test
    void missingScanReturnsNotFoundAndOtherProjectRunIsNotExposed() throws Exception {
        getAs("priya", "DEVELOPER", 999).andExpect(status().isNotFound());
        postAs("outsider", "DEVELOPER", 101).andExpect(status().isOk())
                .andExpect(jsonPath("$.runId").exists());
        long foreignRunId = jdbc.queryForObject("SELECT run_id FROM ai_recommendation_runs WHERE scan_id=101", Long.class);
        mockMvc.perform(get("/api/scans/100/recommendations").param("runId", Long.toString(foreignRunId))
                        .header("Authorization", bearer("priya", "DEVELOPER")))
                .andExpect(status().isNotFound());
    }

    private org.springframework.test.web.servlet.ResultActions getAs(String user, String role, long scanId) throws Exception {
        return mockMvc.perform(get("/api/scans/{scanId}/recommendations", scanId).header("Authorization", bearer(user, role)));
    }

    private org.springframework.test.web.servlet.ResultActions postAs(String user, String role, long scanId) throws Exception {
        return mockMvc.perform(post("/api/scans/{scanId}/recommendations", scanId).header("Authorization", bearer(user, role)));
    }

    private static String bearer(String user, String role) { return "Bearer " + SecurityTestBeans.token(user, role); }

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class TestConfigurationBeans {
        @Bean JdbcDataSource recommendationAuthDataSource() {
            JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:recommendation_auth;MODE=MySQL;DB_CLOSE_DELAY=-1");
            return source;
        }

        @Bean JdbcTemplate recommendationAuthJdbcTemplate(JdbcDataSource source) { return new JdbcTemplate(source); }
        @Bean DataSourceTransactionManager recommendationAuthTransactionManager(JdbcDataSource source) { return new DataSourceTransactionManager(source); }
        @Bean ProjectService actualRecommendationProjectService(JdbcTemplate jdbc) {
            return new ProjectService(jdbc, org.mockito.Mockito.mock(ScanDetectionService.class),
                    org.mockito.Mockito.mock(ScanFindingPersistenceService.class),
                    org.mockito.Mockito.mock(DataSourceConnectionService.class),
                    org.mockito.Mockito.mock(SchemaDiscoveryService.class), "integration-test-encryption-key");
        }
        @Bean RecommendationProvider unusedProvider() {
            return findings -> { throw new AssertionError("No-finding authorization fixture must not call Gemini"); };
        }
        @Bean GeminiProperties recommendationProperties() { return new GeminiProperties(); }
        @Bean Semaphore geminiGenerationSlots(GeminiProperties properties) { return new Semaphore(properties.getMaxConcurrentGenerations()); }
        @Bean Executor geminiProviderExecutor() { return Runnable::run; }
        @Bean RecommendationService actualRecommendationService(JdbcTemplate jdbc, ProjectService projects,
                RecommendationProvider provider, GeminiProperties properties, ObjectMapper mapper,
                DataSourceTransactionManager transactionManager, Semaphore geminiGenerationSlots, Executor geminiProviderExecutor) {
            return new RecommendationService(jdbc, projects, provider, properties, mapper, transactionManager,
                    geminiGenerationSlots, geminiProviderExecutor);
        }
    }
}
