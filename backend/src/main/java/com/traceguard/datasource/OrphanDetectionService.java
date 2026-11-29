package com.traceguard.datasource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class OrphanDetectionService {
    private static final int QUERY_TIMEOUT_SECONDS = 5;
    private static final int MAX_RELATIONSHIPS_TO_CHECK = 200;
    private static final int MAX_SKIPPED_DETAILS = 100;
    private static final int MAX_SAMPLE_VALUES = 5;
    private static final int MAX_SAMPLE_VALUE_CHARS = 256;

    private final DataSourceConnectionService secureConnections;
    private final SchemaDiscoveryService schemaDiscovery;

    public OrphanDetectionService(DataSourceConnectionService secureConnections, SchemaDiscoveryService schemaDiscovery) {
        this.secureConnections = secureConnections;
        this.schemaDiscovery = schemaDiscovery;
    }

    public OrphanDetectionResponse detect(SchemaDiscoveryRequest request) {
        return secureConnections.withReadOnlyConnection(request.connectionRequest(),
                connection -> detect(connection, request.database()));
    }

    private OrphanDetectionResponse detect(Connection connection, String database) throws SQLException {
        SchemaDiscoveryResponse schema = schemaDiscovery.extract(connection, database);
        List<SchemaDiscoveryResponse.RelationshipMetadata> relationships = schema.relationships().stream()
                .sorted(Comparator.comparing(SchemaDiscoveryResponse.RelationshipMetadata::table,
                                Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                        .thenComparing(r -> valueOrEmpty(singleColumnName(r)), String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(r -> valueOrEmpty(r.referencedDatabase()), String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(r -> valueOrEmpty(r.referencedTable()), String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(r -> valueOrEmpty(r.name()), String.CASE_INSENSITIVE_ORDER))
                .toList();

        Map<UnnamedRelationshipKey, Integer> unnamedCounts = new LinkedHashMap<>();
        for (SchemaDiscoveryResponse.RelationshipMetadata relationship : relationships) {
            if (isUnnamed(relationship)) unnamedCounts.merge(unnamedKey(relationship), 1, Integer::sum);
        }

        List<OrphanDetectionResponse.Finding> findings = new ArrayList<>();
        List<OrphanDetectionResponse.SkippedRelationship> skippedDetails = new ArrayList<>();
        int skippedCount = 0;
        int checkedCount = 0;
        for (SchemaDiscoveryResponse.RelationshipMetadata relationship : relationships) {
            String skipReason = null;
            if (isUnnamed(relationship) && unnamedCounts.getOrDefault(unnamedKey(relationship), 0) > 1) {
                skipReason = "Unnamed relationship metadata is ambiguous";
            } else {
                skipReason = unsupportedReason(relationship, database);
            }
            if (skipReason == null && checkedCount >= MAX_RELATIONSHIPS_TO_CHECK) {
                skipReason = "Per-request relationship check limit reached";
            }
            if (skipReason != null) {
                skippedCount++;
                if (skippedDetails.size() < MAX_SKIPPED_DETAILS) skippedDetails.add(skipped(relationship, skipReason));
                continue;
            }

            SchemaDiscoveryResponse.RelationshipColumnMetadata mapping = relationship.columns().get(0);
            long orphanCount = countOrphans(connection, database, relationship, mapping);
            checkedCount++;
            if (orphanCount > 0) {
                List<String> samples = sampleOrphans(connection, database, relationship, mapping);
                findings.add(new OrphanDetectionResponse.Finding(relationship.name(), relationship.table(),
                        mapping.columnName(), relationship.referencedDatabase(), relationship.referencedTable(),
                        mapping.referencedColumn(), orphanCount, List.copyOf(samples)));
            }
        }
        return new OrphanDetectionResponse("mysql", database, checkedCount, skippedCount,
                List.copyOf(findings), List.copyOf(skippedDetails));
    }

    private long countOrphans(Connection connection, String database,
            SchemaDiscoveryResponse.RelationshipMetadata relationship,
            SchemaDiscoveryResponse.RelationshipColumnMetadata mapping) throws SQLException {
        String sql = "SELECT COUNT(*) FROM " + quoteIdentifier(relationship.table()) + " c WHERE c."
                + quoteIdentifier(mapping.columnName()) + " IS NOT NULL AND NOT EXISTS (SELECT 1 FROM "
                + parentReference(database, relationship.referencedDatabase(), relationship.referencedTable())
                + " p WHERE p." + quoteIdentifier(mapping.referencedColumn()) + " = c."
                + quoteIdentifier(mapping.columnName()) + ")";
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet result = statement.executeQuery(sql)) {
                if (!result.next()) throw new SQLException("Orphan count query returned no result");
                return result.getLong(1);
            }
        } catch (SQLException failure) {
            if (isTimeout(failure)) throw queryTimedOut();
            throw failure;
        }
    }

    private List<String> sampleOrphans(Connection connection, String database,
            SchemaDiscoveryResponse.RelationshipMetadata relationship,
            SchemaDiscoveryResponse.RelationshipColumnMetadata mapping) throws SQLException {
        String sql = "SELECT DISTINCT c." + quoteIdentifier(mapping.columnName()) + " AS orphan_value FROM "
                + quoteIdentifier(relationship.table()) + " c WHERE c." + quoteIdentifier(mapping.columnName())
                + " IS NOT NULL AND NOT EXISTS (SELECT 1 FROM "
                + parentReference(database, relationship.referencedDatabase(), relationship.referencedTable())
                + " p WHERE p." + quoteIdentifier(mapping.referencedColumn()) + " = c."
                + quoteIdentifier(mapping.columnName()) + ") ORDER BY c." + quoteIdentifier(mapping.columnName())
                + " LIMIT " + MAX_SAMPLE_VALUES;
        List<String> samples = new ArrayList<>();
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet result = statement.executeQuery(sql)) {
                while (result.next()) {
                    String value = result.getString(1);
                    if (value != null) samples.add(boundEvidence(value));
                }
            }
        } catch (SQLException failure) {
            if (isTimeout(failure)) throw queryTimedOut();
            throw failure;
        }
        return samples;
    }

    private static String parentReference(String currentDatabase, String parentDatabase, String parentTable) {
        if (currentDatabase.equals(parentDatabase)) return quoteIdentifier(parentTable);
        return quoteIdentifier(parentDatabase) + "." + quoteIdentifier(parentTable);
    }

    private static String quoteIdentifier(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static String boundEvidence(String value) {
        String sanitized = value.chars().map(character -> Character.isISOControl(character) ? '?' : character)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return sanitized.length() <= MAX_SAMPLE_VALUE_CHARS
                ? sanitized : sanitized.substring(0, MAX_SAMPLE_VALUE_CHARS);
    }

    private static boolean isTimeout(SQLException failure) {
        return failure instanceof SQLTimeoutException || "HYT00".equals(failure.getSQLState())
                || "S1T00".equals(failure.getSQLState());
    }

    private static ResponseStatusException queryTimedOut() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Orphan detection query timed out");
    }

    private static String unsupportedReason(SchemaDiscoveryResponse.RelationshipMetadata relationship, String database) {
        if (relationship.columns() == null || relationship.columns().isEmpty()) return "Foreign-key column metadata is missing";
        if (relationship.columns().size() != 1) return "Composite foreign keys are not supported by this rule";
        SchemaDiscoveryResponse.RelationshipColumnMetadata mapping = relationship.columns().get(0);
        if (!present(relationship.table()) || !present(mapping.columnName()) || !present(mapping.referencedColumn())
                || !present(relationship.referencedTable()) || !present(relationship.referencedDatabase())) {
            return "Foreign-key table or column metadata is incomplete";
        }
        if (mapping.ordinalPosition() == null || mapping.ordinalPosition() != 1) {
            return "Foreign-key sequence metadata is incomplete";
        }
        if (!present(database)) return "Current database metadata is incomplete";
        return null;
    }

    private static OrphanDetectionResponse.SkippedRelationship skipped(
            SchemaDiscoveryResponse.RelationshipMetadata relationship, String reason) {
        String childColumn = singleColumnName(relationship);
        return new OrphanDetectionResponse.SkippedRelationship(relationship.name(), relationship.table(), childColumn,
                relationship.referencedDatabase(), relationship.referencedTable(), referencedColumn(relationship), reason);
    }

    private static String singleColumnName(SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        return relationship.columns() != null && relationship.columns().size() == 1
                ? relationship.columns().get(0).columnName() : null;
    }

    private static String referencedColumn(SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        return relationship.columns() != null && relationship.columns().size() == 1
                ? relationship.columns().get(0).referencedColumn() : null;
    }

    private static boolean isUnnamed(SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        return relationship.name() == null || relationship.name().isBlank();
    }

    private static UnnamedRelationshipKey unnamedKey(SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        return new UnnamedRelationshipKey(normalize(relationship.table()), normalize(relationship.referencedDatabase()),
                normalize(relationship.referencedTable()));
    }

    private static String normalize(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String valueOrEmpty(String value) { return value == null ? "" : value; }
    private static boolean present(String value) { return value != null && !value.isBlank(); }

    private record UnnamedRelationshipKey(String childTable, String parentDatabase, String parentTable) {}
}
