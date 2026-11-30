package com.traceguard.datasource;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class NaturalKeyDuplicateDetector extends RuleDetectorSupport {
    private static final int MAX_NATURAL_KEY_COLUMNS = 16;
    private final SchemaDiscoveryService schemaDiscovery;
    private final List<ScanRuleConfiguration.NaturalKeyRule> rules;

    NaturalKeyDuplicateDetector(SchemaDiscoveryService schemaDiscovery, List<ScanRuleConfiguration.NaturalKeyRule> rules) {
        super("natural-key-duplicates");
        this.schemaDiscovery = schemaDiscovery;
        this.rules = rules;
    }

    @Override
    public DetectorSummary detect(DetectionExecutionContext context, String database) throws SQLException {
        List<DetectionFinding> findings = context.findings();
        start(findings);
        SchemaDiscoveryResponse schema = context.discoverSchema(schemaDiscovery, database);
        Map<String, List<ScanRuleConfiguration.NaturalKeyRule>> grouped = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (var rule : rules) grouped.computeIfAbsent(rule.tableName(), ignored -> new ArrayList<>()).add(rule);

        for (var entry : grouped.entrySet()) {
            SchemaDiscoveryResponse.TableMetadata targetTable = table(schema, entry.getKey());
            if (targetTable == null) {
                entry.getValue().forEach(rule -> skipped("Natural-key rule " + rule.ruleId() + " has no discovered table"));
                continue;
            }
            List<ScanRuleConfiguration.NaturalKeyRule> selectedRules = new ArrayList<>();
            List<String> selectedColumns = new ArrayList<>();
            for (var rule : entry.getValue()) {
                String actual = column(targetTable, rule.columnName());
                if (actual == null) skipped("Natural-key rule " + rule.ruleId() + " has no discovered column");
                else { selectedRules.add(rule); selectedColumns.add(actual); }
            }
            if (selectedColumns.isEmpty()) continue;
            List<String> columns = orderedDistinctColumns(selectedColumns);
            if (columns.size() > MAX_NATURAL_KEY_COLUMNS) {
                skipped("Natural key for table " + targetTable.name() + " exceeds the supported column limit");
                continue;
            }
            for (int index = 0; index < selectedColumns.size(); index++) evaluated();
            String group = String.join(",", columns.stream().map(RuleDetectorSupport::quoted).toList());
            String from = quoted(targetTable.name());
            long duplicateGroups = scalar(context, "SELECT COUNT(*) FROM (SELECT 1 FROM " + from + " GROUP BY "
                    + group + " HAVING COUNT(*)>1) duplicate_groups");
            if (duplicateGroups == 0) continue;
            long duplicateRows = scalar(context, "SELECT COALESCE(SUM(duplicate_count),0) FROM (SELECT COUNT(*) duplicate_count FROM "
                    + from + " GROUP BY " + group + " HAVING COUNT(*)>1) duplicate_groups");
            String evidenceSql = "SELECT " + group + ",COUNT(*) AS duplicate_count FROM " + from + " GROUP BY "
                    + group + " HAVING COUNT(*)>1 ORDER BY " + group + " LIMIT " + DetectionExecutionContext.MAX_EVIDENCE_ROWS;
            List<Map<String, Object>> evidence = context.query(evidenceSql,
                    DetectionExecutionContext.MAX_QUERY_TIMEOUT_SECONDS, rows -> {
                        List<Map<String, Object>> samples = new ArrayList<>();
                        while (samples.size() < DetectionExecutionContext.MAX_EVIDENCE_ROWS && rows.next()) {
                            Map<String, Object> sample = new LinkedHashMap<>();
                            for (int index = 0; index < columns.size(); index++) {
                                sample.put(columns.get(index), rows.getBoundedString(index + 1));
                            }
                            sample.put("duplicate_count", rows.getBoundedString(columns.size() + 1));
                            samples.add(sample);
                        }
                        return List.copyOf(samples);
                    });
            long totalRows = context.rowCount(targetTable.name());
            String ruleIds = selectedRules.stream().map(rule -> Long.toString(rule.ruleId())).distinct()
                    .reduce((left, right) -> left + "," + right).orElse("");
            context.addFinding(new DetectionFinding("natural-key-duplicates", "DUPLICATE_EXACT", "MEDIUM",
                    targetTable.name(), String.join(",", columns), null, null, duplicateRows, totalRows, ruleIds, evidence));
        }
        return summary(context.findings());
    }
}
