package com.traceguard.datasource;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

abstract class RuleDetectorSupport implements ConnectionScopedDetector<DetectorSummary> {
    static final int MAX_RULES = 500;
    static final int MAX_SKIPPED_REASONS = 100;

    private final String detectorType;
    private final List<String> skippedReasons = new ArrayList<>();
    private int skipped;
    private int evaluated;
    private int initialFindings;

    RuleDetectorSupport(String detectorType) {
        this.detectorType = detectorType;
    }

    @Override public final String name() { return detectorType; }

    final DetectorSummary summary(List<DetectionFinding> findings) {
        return new DetectorSummary(detectorType, evaluated, findings.size() - initialFindings, skipped,
                List.copyOf(skippedReasons));
    }

    final void start(List<DetectionFinding> findings) {
        initialFindings = findings.size();
    }

    final void evaluated() { evaluated++; }

    final void skipped(String reason) {
        skipped++;
        if (skippedReasons.size() < MAX_SKIPPED_REASONS) skippedReasons.add(reason);
    }

    static SchemaDiscoveryResponse.TableMetadata table(SchemaDiscoveryResponse schema, String name) {
        if (name == null) return null;
        return schema.tables().stream().filter(candidate -> candidate.name().equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    static String column(SchemaDiscoveryResponse.TableMetadata table, String name) {
        if (table == null || name == null) return null;
        return table.columns().stream().map(SchemaDiscoveryResponse.ColumnMetadata::name)
                .filter(candidate -> candidate.equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    static String firstKey(SchemaDiscoveryResponse.TableMetadata table, String fallback) {
        if (table != null && table.primaryKey() != null && table.primaryKey().columns() != null
                && !table.primaryKey().columns().isEmpty()) return table.primaryKey().columns().get(0);
        return fallback;
    }

    static long scalar(DetectionExecutionContext context, String sql) throws SQLException {
        return context.query(sql, DetectionExecutionContext.MAX_QUERY_TIMEOUT_SECONDS,
                result -> result.next() ? result.getLong(1) : 0L);
    }

    static List<Map<String, Object>> sampleValues(DetectionExecutionContext context, String sql, String label)
            throws SQLException {
        return context.query(sql, DetectionExecutionContext.MAX_QUERY_TIMEOUT_SECONDS, rows -> {
            List<Map<String, Object>> samples = new ArrayList<>();
            while (samples.size() < DetectionExecutionContext.MAX_EVIDENCE_ROWS && rows.next()) {
                Map<String, Object> sample = new LinkedHashMap<>();
                sample.put(label, rows.getBoundedString(1));
                samples.add(sample);
            }
            return List.copyOf(samples);
        });
    }

    static String quoted(String name) { return DetectionExecutionContext.quoteIdentifier(name); }

    static String normalized(String value) { return value == null ? "" : value.toLowerCase(Locale.ROOT); }

    static List<String> orderedDistinctColumns(List<String> names) {
        return names.stream().filter(name -> name != null && !name.isBlank()).distinct()
                .sorted(String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder())).toList();
    }
}
