package com.traceguard.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** Runs the complete versioned schema history against an isolated native MySQL 8.4 container. */
@Testcontainers(disabledWithoutDocker = true)
class RecommendationMigrationMySqlTest {
    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"));

    @Test
    void allMigrationsIncludingRecommendationRecoveryApplyOnMySql84() {
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();

        try (var connection = MYSQL.createConnection(""); var statement = connection.createStatement()) {
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM flyway_schema_history WHERE version IN ('11','12') AND success=1")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_recommendation_runs' "
                    + "AND column_name='active_scan_id' AND extra LIKE '%STORED GENERATED%'")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_recommendation_runs' AND column_name='last_progress_at'")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.columns "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_recommendations' "
                    + "AND column_name IN ('likely_causes','recommended_actions','risks','verification_steps') AND data_type='json'")) {
                assertTrue(rows.next());
                assertEquals(4, rows.getInt(1));
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.statistics "
                    + "WHERE table_schema=DATABASE() AND table_name='ai_recommendation_runs' "
                    + "AND index_name='uq_ai_one_active_run_per_scan' AND non_unique=0")) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM information_schema.referential_constraints "
                    + "WHERE constraint_schema=DATABASE() AND table_name='ai_recommendations'")) {
                assertTrue(rows.next());
                assertEquals(2, rows.getInt(1));
            }
        } catch (Exception failure) {
            throw new AssertionError("MySQL 8.4 migration verification failed", failure);
        }
    }
}
