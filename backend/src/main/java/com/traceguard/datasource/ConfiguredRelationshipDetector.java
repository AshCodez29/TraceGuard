package com.traceguard.datasource;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

final class ConfiguredRelationshipDetector extends RuleDetectorSupport {
    private final SchemaDiscoveryService schemaDiscovery;
    private final List<ScanRuleConfiguration.RelationshipRule> rules;

    ConfiguredRelationshipDetector(SchemaDiscoveryService schemaDiscovery,
            List<ScanRuleConfiguration.RelationshipRule> rules) {
        super("configured-relationships");
        this.schemaDiscovery = schemaDiscovery;
        this.rules = rules;
    }

    @Override
    public DetectorSummary detect(DetectionExecutionContext context, String database) throws SQLException {
        List<DetectionFinding> findings = context.findings();
        start(findings);
        SchemaDiscoveryResponse schema = context.discoverSchema(schemaDiscovery, database);
        Set<RelationshipKey> seen = new HashSet<>();
        for (var rule : rules) {
            String kind = rule.kind() == null ? "" : rule.kind().toUpperCase(java.util.Locale.ROOT);
            RelationshipKey key = new RelationshipKey(kind, normalized(rule.fromTable()), normalized(rule.fromColumn()),
                    normalized(rule.toTable()), normalized(rule.toColumn()));
            if (!seen.add(key)) continue;
            SchemaDiscoveryResponse.TableMetadata source = table(schema, rule.fromTable());
            SchemaDiscoveryResponse.TableMetadata target = table(schema, rule.toTable());
            String sourceColumn = column(source, rule.fromColumn());
            String targetColumn = column(target, rule.toColumn());
            if (!(kind.equals("PARENT") || kind.equals("CHILD")) || source == null || target == null
                    || sourceColumn == null || targetColumn == null) {
                skipped("Configured relationship " + rule.ruleId() + " is incomplete or unmapped");
                continue;
            }
            context.addConfiguredRelationship(source.name(), sourceColumn, target.name(), targetColumn);
            evaluated();
            String from = quoted(source.name());
            String to = quoted(target.name());
            String sql;
            if (kind.equals("PARENT")) {
                sql = "SELECT COUNT(*) FROM " + from + " f LEFT JOIN " + to + " p ON f." + quoted(sourceColumn)
                        + "=p." + quoted(targetColumn) + " WHERE f." + quoted(sourceColumn)
                        + " IS NOT NULL AND p." + quoted(targetColumn) + " IS NULL";
            } else {
                sql = "SELECT COUNT(*) FROM " + from + " p WHERE NOT EXISTS (SELECT 1 FROM " + to
                        + " c WHERE c." + quoted(targetColumn) + "=p." + quoted(sourceColumn) + ")";
            }
            long affected = scalar(context, sql);
            long totalRows = context.rowCount(source.name());
            if (kind.equals("PARENT") && !hasForeignKey(schema, source.name(), sourceColumn, target.name(), targetColumn)) {
                Map<String, Object> evidence = new LinkedHashMap<>();
                evidence.put("expectedForeignKey", source.name() + "." + sourceColumn + " -> " + target.name() + "." + targetColumn);
                evidence.put("declared", false);
                context.addFinding(new DetectionFinding("configured-relationships", "MISSING_FK", "MEDIUM",
                        source.name(), sourceColumn, target.name(), targetColumn, 1, totalRows,
                        Long.toString(rule.ruleId()), List.of(evidence)));
            }
            if (affected == 0) continue;

            String sampleKey = firstKey(source, sourceColumn);
            String sampleSql = kind.equals("PARENT")
                    ? "SELECT f." + quoted(sampleKey) + ",f." + quoted(sourceColumn) + " AS offending_reference FROM "
                            + from + " f LEFT JOIN " + to + " p ON f." + quoted(sourceColumn) + "=p." + quoted(targetColumn)
                            + " WHERE f." + quoted(sourceColumn) + " IS NOT NULL AND p." + quoted(targetColumn) + " IS NULL ORDER BY f."
                            + quoted(sampleKey) + " LIMIT " + DetectionExecutionContext.MAX_EVIDENCE_ROWS
                    : "SELECT p." + quoted(sampleKey) + " FROM " + from + " p WHERE NOT EXISTS (SELECT 1 FROM " + to
                            + " c WHERE c." + quoted(targetColumn) + "=p." + quoted(sourceColumn) + ") ORDER BY p."
                            + quoted(sampleKey) + " LIMIT " + DetectionExecutionContext.MAX_EVIDENCE_ROWS;
            List<Map<String, Object>> evidence = context.query(sampleSql,
                    DetectionExecutionContext.MAX_QUERY_TIMEOUT_SECONDS, rows -> {
                        List<Map<String, Object>> samples = new ArrayList<>();
                        while (samples.size() < DetectionExecutionContext.MAX_EVIDENCE_ROWS && rows.next()) {
                            Map<String, Object> sample = new LinkedHashMap<>();
                            sample.put(sampleKey, rows.getBoundedString(1));
                            if (kind.equals("PARENT")) sample.put("offending_reference", rows.getBoundedString(2));
                            samples.add(sample);
                        }
                        return List.copyOf(samples);
                    });
            context.addFinding(new DetectionFinding("configured-relationships",
                    kind.equals("CHILD") ? "BROKEN_TRACE_CHAIN" : "ORPHAN_RECORD", "HIGH",
                    source.name(), sourceColumn, target.name(), targetColumn, affected, totalRows,
                    Long.toString(rule.ruleId()), evidence));
        }
        return summary(context.findings());
    }

    private static boolean hasForeignKey(SchemaDiscoveryResponse schema, String childTable, String childColumn,
            String parentTable, String parentColumn) {
        return schema.relationships().stream().filter(relation -> same(relation.table(), childTable)
                        && same(relation.referencedDatabase(), schema.database())
                        && same(relation.referencedTable(), parentTable))
                .filter(relation -> relation.columns() != null)
                .flatMap(relation -> relation.columns().stream().filter(java.util.Objects::nonNull))
                .anyMatch(mapping -> same(mapping.columnName(), childColumn)
                        && same(mapping.referencedColumn(), parentColumn));
    }

    private static boolean same(String left, String right) {
        return left != null && right != null && left.equalsIgnoreCase(right);
    }

    private record RelationshipKey(String kind, String fromTable, String fromColumn, String toTable, String toColumn) {}
}
