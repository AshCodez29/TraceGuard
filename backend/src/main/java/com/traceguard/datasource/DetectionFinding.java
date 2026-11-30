package com.traceguard.datasource;

import java.util.List;
import java.util.Map;

/** Persistable, deterministic finding produced while inspecting the target snapshot. */
public record DetectionFinding(String detectorType, String issueType, String severity, String tableName,
        String columnName, String relatedTable, String relatedColumn, long affectedRows, long totalRows,
        String ruleId, List<Map<String, Object>> evidence, Map<String, Object> metadata) {
    public DetectionFinding(String detectorType, String issueType, String severity, String tableName,
            String columnName, String relatedTable, String relatedColumn, long affectedRows, long totalRows,
            String ruleId, List<Map<String, Object>> evidence) {
        this(detectorType, issueType, severity, tableName, columnName, relatedTable, relatedColumn,
                affectedRows, totalRows, ruleId, evidence, Map.of());
    }

    public DetectionFinding {
        evidence = evidence == null ? List.of() : evidence.stream().map(Map::copyOf).toList();
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}
