package com.traceguard.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Fail-closed allowlist and pattern filter for every target-derived value sent to Gemini. */
public final class TargetMetadataPrivacyFilter {
    private static final int MAX_RAW_LENGTH = 2_048;
    private static final int MAX_MAPPINGS = 16;
    private static final int MAX_KEY_COLUMNS = 64;
    private static final Pattern EMAIL = Pattern.compile(
            "(?i)[a-z0-9._%+-]{1,64}@[a-z0-9.-]{1,255}\\.[a-z]{2,63}");
    private static final Pattern PHONE = Pattern.compile("(?<![A-Za-z0-9])\\+?\\d[\\d() .\\-/]{5,}\\d(?![A-Za-z0-9])");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{8,}");
    private static final Pattern KNOWN_SECRET = Pattern.compile(
            "(?i)(?:AIza[0-9A-Za-z_-]{20,}|AKIA[0-9A-Z]{16}|(?:sk|pk|rk|ghp|gho|ghu|ghs|ghr|github_pat)[_-][A-Za-z0-9_-]{12,})");
    private static final Pattern SECRET_LABEL = Pattern.compile(
            "(?i)(?:password|passwd|passphrase|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|credential|authorization)");
    private static final Pattern ASSIGNED_SECRET = Pattern.compile(
            "(?i)(?:password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|private[_-]?key|credential|authorization)\\s*[:=]\\s*[^\\s,;]{4,}");
    private static final Pattern LONG_OPAQUE = Pattern.compile("(?i)(?<![A-Za-z0-9])[A-Za-z0-9_-]{40,}(?![A-Za-z0-9])");

    public NormalizedFinding filter(NormalizedFinding finding) {
        if (finding == null) throw new IllegalArgumentException("Finding is required");
        return new NormalizedFinding(
                clean(finding.issueType(), "unknown_issue", 40),
                clean(finding.detectorType(), "unknown_detector", 60),
                clean(finding.description(), "description_withheld", 512),
                safeSeverity(finding.originalSeverity()),
                clean(finding.tableName(), "redacted_table", 256),
                optional(finding.columnName(), "redacted_column", 256),
                optional(finding.relatedTable(), "redacted_related_table", 256),
                optional(finding.relatedColumn(), "redacted_related_column", 256),
                Math.max(0, finding.affectedRows()), Math.max(0, finding.totalRows()),
                safeRelationshipMetadata(finding.relationshipMetadata()),
                safeKeyColumns(finding.keyColumns()));
    }

    private static String safeSeverity(String value) {
        if (value == null) return "UNKNOWN";
        return switch (value.strip().toUpperCase(java.util.Locale.ROOT)) {
            case "LOW", "MEDIUM", "HIGH", "CRITICAL" -> value.strip().toUpperCase(java.util.Locale.ROOT);
            default -> "UNKNOWN";
        };
    }

    private static String optional(String value, String placeholder, int maxLength) {
        return value == null ? null : clean(value, placeholder, maxLength);
    }

    private static List<String> safeKeyColumns(List<String> source) {
        if (source == null || source.isEmpty()) return List.of();
        if (source.size() > MAX_KEY_COLUMNS) return List.of("redacted_columns");
        return source.stream().map(value -> clean(value, "redacted_column", 256)).toList();
    }

    private static Map<String, Object> safeRelationshipMetadata(Map<String, Object> source) {
        if (source == null || source.isEmpty()) return Map.of();
        try {
            Map<String, Object> safe = new LinkedHashMap<>();
            Object database = source.get("parentDatabase");
            if (database instanceof String text) safe.put("parentDatabase", clean(text, "redacted_database", 256));
            Object relationship = source.get("relationshipName");
            if (relationship instanceof String text) safe.put("relationshipName", clean(text, "redacted_constraint", 256));
            Object rawMappings = source.get("columnMappings");
            if (rawMappings instanceof List<?> mappings && !mappings.isEmpty() && mappings.size() <= MAX_MAPPINGS) {
                List<Map<String, Object>> filtered = new ArrayList<>();
                for (Object raw : mappings) {
                    if (!(raw instanceof Map<?, ?> mapping)) continue;
                    Object ordinal = mapping.get("ordinalPosition");
                    Object child = mapping.get("columnName");
                    Object parent = mapping.get("referencedColumn");
                    if (ordinal instanceof Number number && number.intValue() > 0
                            && child instanceof String childName && parent instanceof String parentName) {
                        filtered.add(Map.of("ordinalPosition", number.intValue(),
                                "columnName", clean(childName, "redacted_column", 256),
                                "referencedColumn", clean(parentName, "redacted_column", 256)));
                    }
                }
                if (!filtered.isEmpty()) safe.put("columnMappings", List.copyOf(filtered));
            }
            return Map.copyOf(safe);
        } catch (RuntimeException filteringFailure) {
            // Optional relationship context is omitted rather than passed through on any filtering error.
            return Map.of();
        }
    }

    private static String clean(String value, String placeholder, int maxLength) {
        if (value == null || value.length() > MAX_RAW_LENGTH) return placeholder;
        try {
            String sanitized = value.replaceAll("[\\p{Cntrl}]", "").strip();
            if (sanitized.isEmpty()) return placeholder;
            if (containsSensitivePattern(sanitized)) return placeholder;
            return sanitized.length() > maxLength ? sanitized.substring(0, maxLength) : sanitized;
        } catch (RuntimeException filteringFailure) {
            // Never fall back to the original target-derived value.
            return placeholder;
        }
    }

    private static boolean containsSensitivePattern(String value) {
        return EMAIL.matcher(value).find()
                || hasPhone(value)
                || JWT.matcher(value).find()
                || KNOWN_SECRET.matcher(value).find()
                || ASSIGNED_SECRET.matcher(value).find()
                || SECRET_LABEL.matcher(value).find()
                || LONG_OPAQUE.matcher(value).find();
    }

    private static boolean hasPhone(String value) {
        var matcher = PHONE.matcher(value);
        while (matcher.find()) {
            long digits = matcher.group().chars().filter(Character::isDigit).count();
            if (digits >= 7) return true;
        }
        return false;
    }
}
