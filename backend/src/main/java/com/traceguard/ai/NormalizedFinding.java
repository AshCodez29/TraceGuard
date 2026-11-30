package com.traceguard.ai;

import java.util.List;
import java.util.Map;

/** Allowlisted, bounded facts. This model intentionally has no evidence/sample field. */
public record NormalizedFinding(String issueType, String detectorType, String description, String originalSeverity,
        String tableName, String columnName, String relatedTable, String relatedColumn,
        long affectedRows, long totalRows, Map<String, Object> relationshipMetadata,
        List<String> keyColumns) {}
