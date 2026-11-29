package com.traceguard.projects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ScanLifecycleMigrationTest {
    @Test
    void migrationPreservesHistoricalTimesAndAllowsQueuedScansWithoutStartTime() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:scan_lifecycle;MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
            sql.execute("CREATE TABLE projects(project_id BIGINT PRIMARY KEY)");
            sql.execute("CREATE TABLE data_sources(source_id BIGINT PRIMARY KEY, project_id BIGINT NOT NULL, "
                    + "CONSTRAINT uq_ds_source_project UNIQUE(source_id, project_id), "
                    + "CONSTRAINT fk_ds_project FOREIGN KEY(project_id) REFERENCES projects(project_id))");
            sql.execute("CREATE TABLE scans(scan_id BIGINT AUTO_INCREMENT PRIMARY KEY, source_id BIGINT NOT NULL, "
                    + "project_id BIGINT NOT NULL, status VARCHAR(20) NOT NULL, "
                    + "started_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, finished_at TIMESTAMP NULL, "
                    + "CONSTRAINT fk_scan_source FOREIGN KEY(source_id) REFERENCES data_sources(source_id), "
                    + "CONSTRAINT fk_scan_source_project FOREIGN KEY(source_id, project_id) "
                    + "REFERENCES data_sources(source_id, project_id))");
            sql.execute("INSERT INTO projects VALUES(1), (2)");
            sql.execute("INSERT INTO data_sources VALUES(10, 1)");
            sql.execute("INSERT INTO scans(source_id, project_id, status, started_at) "
                    + "VALUES(10, 1, 'COMPLETED', TIMESTAMP '2026-01-02 03:04:05')");
        }

        String migration = new ClassPathResource("db/migration/V10__scan_lifecycle_timestamps.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        String mysqlAlter = "ALTER TABLE scans\n  MODIFY COLUMN created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,\n"
                + "  MODIFY COLUMN started_at TIMESTAMP NULL DEFAULT CURRENT_TIMESTAMP;";
        String h2Alter = "ALTER TABLE scans ALTER COLUMN created_at SET NOT NULL;\n"
                + "ALTER TABLE scans ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP;\n"
                + "ALTER TABLE scans ALTER COLUMN started_at DROP NOT NULL;\n"
                + "ALTER TABLE scans ALTER COLUMN started_at SET DEFAULT CURRENT_TIMESTAMP;";
        org.junit.jupiter.api.Assertions.assertTrue(migration.contains(mysqlAlter));
        migration = migration.replace(mysqlAlter, h2Alter);
        new ResourceDatabasePopulator(new ByteArrayResource(migration.getBytes(StandardCharsets.UTF_8))).execute(dataSource);

        try (Connection connection = dataSource.getConnection(); Statement sql = connection.createStatement()) {
            try (var legacy = sql.executeQuery("SELECT created_at, started_at, finished_at FROM scans WHERE scan_id=1")) {
                legacy.next();
                assertEquals(LocalDateTime.of(2026, 1, 2, 3, 4, 5), legacy.getTimestamp("created_at").toLocalDateTime());
                assertEquals(LocalDateTime.of(2026, 1, 2, 3, 4, 5), legacy.getTimestamp("started_at").toLocalDateTime());
                assertNull(legacy.getTimestamp("finished_at"));
            }
            sql.execute("INSERT INTO scans(source_id, project_id, status, started_at) VALUES(10, 1, 'QUEUED', NULL)");
            try (var pending = sql.executeQuery("SELECT created_at, started_at, status FROM scans WHERE scan_id=2")) {
                pending.next();
                assertNotNull(pending.getTimestamp("created_at"));
                assertNull(pending.getTimestamp("started_at"));
                assertEquals("QUEUED", pending.getString("status"));
            }
            assertThrows(SQLException.class, () -> sql.execute(
                    "INSERT INTO scans(source_id, project_id, status, started_at) VALUES(10, 2, 'QUEUED', NULL)"));
        }
    }
}
