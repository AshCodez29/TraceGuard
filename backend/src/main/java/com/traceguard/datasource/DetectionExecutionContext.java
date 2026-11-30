package com.traceguard.datasource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.io.Reader;
import java.util.Locale;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Connection-scoped read capabilities. The underlying connection and transaction remain private. */
final class DetectionExecutionContext {
    static final int MAX_QUERY_TIMEOUT_SECONDS = 5;
    static final int MAX_EVIDENCE_ROWS = 5;
    static final int MAX_EVIDENCE_VALUE_CHARS = 256;
    static final int MAX_TOTAL_FINDINGS = 2_200;

    private final Connection connection;
    private final Map<String, SchemaDiscoveryResponse> schemas = new HashMap<>();
    private final Map<String, Long> rowCounts = new HashMap<>();
    private final List<DetectionFinding> findings = new ArrayList<>();
    private final Map<String, DetectedRelationship> configuredRelationships = new LinkedHashMap<>();

    DetectionExecutionContext(Connection connection) {
        this.connection = connection;
    }

    SchemaDiscoveryResponse discoverSchema(SchemaDiscoveryService schemaDiscovery, String database) throws SQLException {
        String key = database.toLowerCase(Locale.ROOT);
        SchemaDiscoveryResponse cached = schemas.get(key);
        if (cached != null) return cached;
        SchemaDiscoveryResponse discovered = schemaDiscovery.extract(connection, database);
        schemas.put(key, discovered);
        return discovered;
    }

    long rowCount(String tableName) throws SQLException {
        String key = tableName.toLowerCase(Locale.ROOT);
        Long cached = rowCounts.get(key);
        if (cached != null) return cached;
        long count = query("SELECT COUNT(*) FROM " + quoteIdentifier(tableName), MAX_QUERY_TIMEOUT_SECONDS,
                rows -> rows.next() ? rows.getLong(1) : 0L);
        rowCounts.put(key, count);
        return count;
    }

    void addFinding(DetectionFinding finding) {
        if (findings.size() >= MAX_TOTAL_FINDINGS) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "Detection finding count exceeds the scan limit");
        }
        if (finding.evidence().size() > MAX_EVIDENCE_ROWS) {
            throw new IllegalArgumentException("Detection evidence exceeds the sample limit");
        }
        for (Map<String, Object> sample : finding.evidence()) {
            if (sample.size() > 32 || sample.keySet().stream().anyMatch(key -> key == null || key.length() > 128)
                    || sample.values().stream().anyMatch(value -> value == null
                            || value instanceof String string && string.length() > MAX_EVIDENCE_VALUE_CHARS)) {
                throw new IllegalArgumentException("Detection evidence is not bounded");
            }
        }
        findings.add(finding);
    }

    List<DetectionFinding> findings() {
        return List.copyOf(findings);
    }

    void addConfiguredRelationship(String fromTable, String fromColumn, String toTable, String toColumn) {
        String key = (fromTable + "\u0000" + fromColumn + "\u0000" + toTable + "\u0000" + toColumn)
                .toLowerCase(Locale.ROOT);
        configuredRelationships.putIfAbsent(key, new DetectedRelationship(fromTable, fromColumn, toTable, toColumn));
    }

    List<DetectedRelationship> configuredRelationships() {
        return List.copyOf(configuredRelationships.values());
    }

    static String quoteIdentifier(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    static String bounded(String value) {
        if (value == null) return "<NULL>";
        String clean = value.chars().map(ch -> Character.isISOControl(ch) ? '?' : ch)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return clean.length() <= MAX_EVIDENCE_VALUE_CHARS ? clean : clean.substring(0, MAX_EVIDENCE_VALUE_CHARS);
    }

    private static String boundedString(ResultSet resultSet, int column) throws SQLException {
        try (Reader reader = resultSet.getCharacterStream(column)) {
            if (reader == null) return "<NULL>";
            char[] buffer = new char[MAX_EVIDENCE_VALUE_CHARS + 1];
            int count = 0;
            while (count < buffer.length) {
                int read = reader.read(buffer, count, buffer.length - count);
                if (read < 0) break;
                count += read;
            }
            String value = new String(buffer, 0, Math.min(count, MAX_EVIDENCE_VALUE_CHARS));
            if (count > MAX_EVIDENCE_VALUE_CHARS) value += "…";
            return bounded(value);
        } catch (java.io.IOException failure) {
            throw new SQLException("Could not read bounded evidence value", failure);
        }
    }

    <T> T query(String sql, int timeoutSeconds, ResultSetWork<T> work) throws SQLException {
        if (!isSingleSelect(sql)) {
            throw new IllegalArgumentException("Detection queries must be a single SELECT statement");
        }
        if (timeoutSeconds < 1 || timeoutSeconds > MAX_QUERY_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("Detection query timeout is outside the allowed range");
        }
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(timeoutSeconds);
            try (ResultSet resultSet = statement.executeQuery(sql)) {
                return work.apply(new ResultCursorView(resultSet));
            }
        }
    }

    private static boolean isSingleSelect(String sql) {
        if (sql == null) return false;
        String query = sql.stripLeading();
        if (!query.regionMatches(true, 0, "SELECT", 0, 6)
                || (query.length() > 6 && (Character.isLetterOrDigit(query.charAt(6)) || query.charAt(6) == '_'))) return false;
        char quote = 0;
        StringBuilder executableSql = new StringBuilder(query.length());
        for (int i = 0; i < query.length(); i++) {
            char current = query.charAt(i);
            if (quote != 0) {
                if (current == '\\' && quote != '`' && i + 1 < query.length()) {
                    executableSql.append(' ');
                    i++;
                } else if (current == quote) {
                    if (i + 1 < query.length() && query.charAt(i + 1) == quote) {
                        executableSql.append("  ");
                        i++;
                    } else {
                        executableSql.append(' ');
                        quote = 0;
                    }
                } else executableSql.append(' ');
            } else if (current == '`' || current == '\'' || current == '"') {
                quote = current;
                executableSql.append(' ');
            } else if (current == ';') {
                return false;
            } else executableSql.append(current);
        }
        if (quote != 0) return false;
        String normalized = executableSql.toString().toUpperCase(Locale.ROOT);
        return !normalized.matches("(?s).*\\bINTO\\s+(OUTFILE|DUMPFILE)\\b.*")
                && !normalized.matches("(?s).*\\bFOR\\s+UPDATE\\b.*")
                && !normalized.matches("(?s).*\\bLOCK\\s+IN\\s+SHARE\\s+MODE\\b.*");
    }

    @FunctionalInterface
    interface ResultSetWork<T> {
        T apply(ResultCursor resultSet) throws SQLException;
    }

    interface ResultCursor {
        boolean next() throws SQLException;
        String getString(int column) throws SQLException;
        String getString(String column) throws SQLException;
        long getLong(int column) throws SQLException;
        int getInt(int column) throws SQLException;
        String getBoundedString(int column) throws SQLException;
        boolean wasNull() throws SQLException;
    }

    private record ResultCursorView(ResultSet resultSet) implements ResultCursor {
        @Override public boolean next() throws SQLException { return resultSet.next(); }
        @Override public String getString(int column) throws SQLException { return resultSet.getString(column); }
        @Override public String getString(String column) throws SQLException { return resultSet.getString(column); }
        @Override public long getLong(int column) throws SQLException { return resultSet.getLong(column); }
        @Override public int getInt(int column) throws SQLException { return resultSet.getInt(column); }
        @Override public String getBoundedString(int column) throws SQLException { return boundedString(resultSet, column); }
        @Override public boolean wasNull() throws SQLException { return resultSet.wasNull(); }
    }
}
