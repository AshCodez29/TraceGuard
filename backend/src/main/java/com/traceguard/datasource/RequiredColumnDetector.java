package com.traceguard.datasource;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class RequiredColumnDetector extends RuleDetectorSupport {
    private final SchemaDiscoveryService schemaDiscovery;
    private final List<ScanRuleConfiguration.RequiredRule> rules;

    RequiredColumnDetector(SchemaDiscoveryService schemaDiscovery, List<ScanRuleConfiguration.RequiredRule> rules) {
        super("required-columns");
        this.schemaDiscovery = schemaDiscovery;
        this.rules = rules;
    }

    @Override
    public DetectorSummary detect(DetectionExecutionContext context, String database) throws SQLException {
        List<DetectionFinding> findings = context.findings();
        start(findings);
        SchemaDiscoveryResponse schema = context.discoverSchema(schemaDiscovery, database);
        for (var rule : rules) {
            SchemaDiscoveryResponse.TableMetadata targetTable = table(schema, rule.tableName());
            String targetColumn = column(targetTable, rule.columnName());
            if (targetTable == null || targetColumn == null) {
                skipped("Required rule " + rule.ruleId() + " does not map to discovered metadata");
                continue;
            }
            evaluated();
            String tableName = targetTable.name();
            String keyColumn = firstKey(targetTable, targetColumn);
            String tableRef = quoted(tableName);
            String nullCountSql = "SELECT COUNT(*) FROM " + tableRef + " WHERE " + quoted(targetColumn) + " IS NULL";
            long nullRows = scalar(context, nullCountSql);
            if (nullRows == 0) continue;

            long totalRows = context.rowCount(tableName);
            String evidenceSql = "SELECT " + quoted(keyColumn) + " FROM " + tableRef + " WHERE "
                    + quoted(targetColumn) + " IS NULL ORDER BY " + quoted(keyColumn) + " LIMIT "
                    + DetectionExecutionContext.MAX_EVIDENCE_ROWS;
            List<Map<String, Object>> evidence = sampleValues(context, evidenceSql, keyColumn);
            context.addFinding(new DetectionFinding("required-columns", "NULL_VALUE", "HIGH", tableName,
                    targetColumn, null, null, nullRows, totalRows, Long.toString(rule.ruleId()), evidence));
        }
        return summary(context.findings());
    }
}
