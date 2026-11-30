package com.traceguard.projects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.traceguard.datasource.DetectionFinding;
import com.traceguard.datasource.DetectedRelationship;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Persists a complete detector result set atomically in the TraceGuard application database. */
@Service
public class ScanFindingPersistenceService {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;

    public ScanFindingPersistenceService(JdbcTemplate jdbc, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public int persistAndComplete(long scanId, List<DetectionFinding> findings,
            List<DetectedRelationship> relationships) {
        Integer persisted = transaction.execute(status -> {
            for (DetectedRelationship relationship : relationships) persistRelationship(scanId, relationship);
            for (DetectionFinding finding : findings) persistOne(scanId, finding);
            int transitioned = jdbc.update("UPDATE scans SET status='COMPLETED',finished_at=CURRENT_TIMESTAMP,issues_found=? "
                    + "WHERE scan_id=? AND status='RUNNING'", findings.size(), scanId);
            if (transitioned != 1) throw new IllegalStateException("Scan could not transition from RUNNING to COMPLETED");
            return findings.size();
        });
        return persisted == null ? 0 : persisted;
    }

    private void persistRelationship(long scanId, DetectedRelationship relationship) {
        jdbc.update("INSERT INTO scan_relationships(scan_id,from_table,from_column,to_table,to_column,origin,status,method,reasoning) "
                        + "VALUES(?,?,?,?,?,'DECLARED','DECLARED','RULE_PACK','Configured integrity relationship')",
                scanId, relationship.fromTable(), relationship.fromColumn(), relationship.toTable(), relationship.toColumn());
    }

    private void persistOne(long scanId, DetectionFinding finding) {
        Integer issueTypeId = jdbc.queryForObject("SELECT issue_type_id FROM issue_types WHERE code=?",
                Integer.class, finding.issueType());
        Long issueId = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Long>) connection -> {
            String insert = "INSERT INTO issues(scan_id,issue_type_id,severity,table_name,column_name,related_table,"
                    + "related_column,affected_rows,total_rows,status) VALUES(?,?,?,?,?,?,?,?,?,'OPEN')";
            try (PreparedStatement statement = connection.prepareStatement(insert, Statement.RETURN_GENERATED_KEYS)) {
                statement.setLong(1, scanId);
                statement.setInt(2, issueTypeId);
                statement.setString(3, finding.severity());
                statement.setString(4, finding.tableName());
                statement.setString(5, finding.columnName());
                statement.setString(6, finding.relatedTable());
                statement.setString(7, finding.relatedColumn());
                statement.setLong(8, finding.affectedRows());
                statement.setLong(9, finding.totalRows());
                if (statement.executeUpdate() != 1) throw new SQLException("Issue insert did not create one row");
                try (ResultSet generated = statement.getGeneratedKeys()) {
                    Long key = generatedKey(generated, "ISSUE_ID");
                    if (key != null) return key;
                } catch (SQLException ignored) {
                    // Recover on this same insert connection below.
                }
            }
            try (Statement recovery = connection.createStatement(); ResultSet row = recovery.executeQuery("SELECT LAST_INSERT_ID()")) {
                if (row.next()) {
                    long key = row.getLong(1);
                    if (!row.wasNull() && key > 0) return key;
                }
            }
            return null;
        });
        if (issueId == null || issueId <= 0) {
            throw new IllegalStateException("Application database did not return an issue identifier");
        }

        // Persist bounded structural metadata only. Evidence values are stored separately and are never
        // included in this AI context record or sent to Gemini.
        try {
            jdbc.update("INSERT INTO issue_detection_context(issue_id,detector_type,rule_id,context_json) VALUES(?,?,?,CAST(? AS JSON))",
                    issueId, finding.detectorType(), finding.ruleId(), objectMapper.writeValueAsString(finding.metadata()));
        } catch (JsonProcessingException serializationFailure) {
            throw new IllegalStateException("Could not serialize bounded detector metadata", serializationFailure);
        }

        List<Map<String, Object>> evidence = finding.evidence().isEmpty()
                ? List.of(Map.of()) : finding.evidence();
        int order = 1;
        for (Map<String, Object> sample : evidence) {
            Map<String, Object> persistedSample = new LinkedHashMap<>(sample);
            persistedSample.put("_traceguard", metadata(scanId, finding));
            try {
                jdbc.update("INSERT INTO issue_samples(issue_id,sample_order,sample_json) VALUES(?,?,CAST(? AS JSON))",
                        issueId, order++, objectMapper.writeValueAsString(persistedSample));
            } catch (JsonProcessingException serializationFailure) {
                throw new IllegalStateException("Could not serialize bounded scan evidence", serializationFailure);
            }
        }
    }

    private static Long generatedKey(ResultSet keys, String expectedColumn) throws SQLException {
        if (keys == null || !keys.next()) return null;
        ResultSetMetaData metadata = keys.getMetaData();
        int columns = metadata.getColumnCount();
        for (int column = 1; column <= columns; column++) {
            if (expectedColumn.equalsIgnoreCase(metadata.getColumnLabel(column))
                    || expectedColumn.equalsIgnoreCase(metadata.getColumnName(column))) {
                long value = keys.getLong(column);
                return keys.wasNull() || value <= 0 ? null : value;
            }
        }
        if (columns == 1) {
            long value = keys.getLong(1);
            return keys.wasNull() || value <= 0 ? null : value;
        }
        return null;
    }

    private static Map<String, Object> metadata(long scanId, DetectionFinding finding) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("scanId", scanId);
        values.put("detectorType", finding.detectorType());
        values.put("issueType", finding.issueType());
        values.put("severity", finding.severity());
        values.put("affectedRows", finding.affectedRows());
        values.put("totalRows", finding.totalRows());
        if (finding.ruleId() != null) values.put("ruleId", finding.ruleId());
        return values;
    }
}
