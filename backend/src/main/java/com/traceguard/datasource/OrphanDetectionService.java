package com.traceguard.datasource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Objects;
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
    private static final int MAX_FOREIGN_KEY_COLUMNS = 16;
    private static final int MAX_RESPONSE_BYTES = 2_000_000;

    private final DataSourceConnectionService secureConnections;
    private final SchemaDiscoveryService schemaDiscovery;
    private final ObjectMapper objectMapper;

    public OrphanDetectionService(DataSourceConnectionService secureConnections, SchemaDiscoveryService schemaDiscovery,
            ObjectMapper objectMapper) {
        this.secureConnections = secureConnections;
        this.schemaDiscovery = schemaDiscovery;
        this.objectMapper = objectMapper;
    }

    public OrphanDetectionResponse detect(SchemaDiscoveryRequest request) {
        return secureConnections.withReadOnlyConnection(request.connectionRequest(),
                connection -> detectInSnapshot(connection, request.database()));
    }

    private OrphanDetectionResponse detectInSnapshot(Connection connection, String database) throws SQLException {
        beginConsistentRead(connection);
        try {
            OrphanDetectionResponse result = detect(connection, database);
            if (objectMapper.writeValueAsBytes(result).length > MAX_RESPONSE_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                        "Orphan detection response exceeds the size limit");
            }
            connection.commit();
            return result;
        } catch (JsonProcessingException serializationFailure) {
            try { connection.rollback(); } catch (SQLException rollbackFailure) { serializationFailure.addSuppressed(rollbackFailure); }
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not format orphan detection response");
        } catch (SQLException | RuntimeException failure) {
            try { connection.rollback(); } catch (SQLException rollbackFailure) { failure.addSuppressed(rollbackFailure); }
            throw failure;
        }
    }

    private static void beginConsistentRead(Connection connection) throws SQLException {
        // MySQL repeatable-read provides one snapshot for transactional tables (for example InnoDB).
        // Nontransactional engines cannot provide this guarantee; this endpoint does not change engines.
        var metadata = connection.getMetaData();
        if (!metadata.supportsTransactions()) throw new SQLException("Target does not support read transactions");
        if (!connection.getAutoCommit()) throw new SQLException("Target connection already has an active transaction");
        int current = connection.getTransactionIsolation();
        if (current < Connection.TRANSACTION_REPEATABLE_READ) {
            if (!metadata.supportsTransactionIsolationLevel(Connection.TRANSACTION_REPEATABLE_READ)) {
                throw new SQLException("Target does not support repeatable-read isolation");
            }
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        }
        connection.setAutoCommit(false);
    }

    private OrphanDetectionResponse detect(Connection connection, String database) throws SQLException {
        SchemaDiscoveryResponse schema = schemaDiscovery.extract(connection, database);
        List<SchemaDiscoveryResponse.RelationshipMetadata> relationships = schema.relationships().stream()
                .sorted(Comparator.comparing(SchemaDiscoveryResponse.RelationshipMetadata::table,
                                Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
                        .thenComparing(r -> normalizedKey(r), String.CASE_INSENSITIVE_ORDER))
                .toList();

        Map<UnnamedRelationshipKey, Integer> unnamedCounts = new LinkedHashMap<>();
        for (var relationship : relationships) {
            if (isUnnamed(relationship)) unnamedCounts.merge(unnamedKey(relationship), 1, Integer::sum);
        }

        List<OrphanDetectionResponse.Finding> findings = new ArrayList<>();
        List<OrphanDetectionResponse.SkippedRelationship> skippedDetails = new ArrayList<>();
        int skippedCount = 0;
        int checkedCount = 0;
        for (var relationship : relationships) {
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings = orderedMappings(relationship);
            String skipReason;
            if (isUnnamed(relationship) && unnamedCounts.getOrDefault(unnamedKey(relationship), 0) > 1) {
                skipReason = "Unnamed relationship metadata is ambiguous";
            } else {
                skipReason = unsupportedReason(relationship, mappings, database);
            }
            if (skipReason == null && checkedCount >= MAX_RELATIONSHIPS_TO_CHECK) {
                skipReason = "Per-request relationship check limit reached";
            }
            if (skipReason != null) {
                skippedCount++;
                if (skippedDetails.size() < MAX_SKIPPED_DETAILS) skippedDetails.add(skipped(relationship, mappings, skipReason));
                continue;
            }

            long orphanCount = countOrphans(connection, database, relationship, mappings);
            checkedCount++;
            if (orphanCount > 0) {
                List<List<String>> tuples = sampleOrphans(connection, database, relationship, mappings);
                List<OrphanDetectionResponse.ColumnMapping> responseMappings = responseMappings(mappings);
                boolean scalar = mappings.size() == 1;
                findings.add(new OrphanDetectionResponse.Finding(relationship.name(), relationship.table(),
                        scalar ? mappings.get(0).columnName() : null, relationship.referencedDatabase(),
                        relationship.referencedTable(), scalar ? mappings.get(0).referencedColumn() : null,
                        orphanCount, scalar ? tuples.stream().map(tuple -> tuple.get(0)).toList() : List.of(),
                        responseMappings, tuples));
            }
        }
        return new OrphanDetectionResponse("mysql", database, checkedCount, skippedCount,
                List.copyOf(findings), List.copyOf(skippedDetails));
    }

    private long countOrphans(Connection connection, String database,
            SchemaDiscoveryResponse.RelationshipMetadata relationship,
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM ").append(quoteIdentifier(relationship.table())).append(" c WHERE ");
        appendNonNullPredicates(sql, mappings);
        sql.append(" AND NOT EXISTS (SELECT 1 FROM ")
                .append(parentReference(database, relationship.referencedDatabase(), relationship.referencedTable()))
                .append(" p WHERE ");
        appendEqualityPredicates(sql, mappings);
        sql.append(')');
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet result = statement.executeQuery(sql.toString())) {
                if (!result.next()) throw new SQLException("Orphan count query returned no result");
                return result.getLong(1);
            }
        } catch (SQLException failure) {
            if (isTimeout(failure)) throw queryTimedOut();
            throw failure;
        }
    }

    private List<List<String>> sampleOrphans(Connection connection, String database,
            SchemaDiscoveryResponse.RelationshipMetadata relationship,
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings) throws SQLException {
        StringBuilder sql = new StringBuilder("SELECT DISTINCT ");
        for (int i = 0; i < mappings.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append("c.").append(quoteIdentifier(mappings.get(i).columnName())).append(" AS c").append(i);
        }
        sql.append(" FROM ").append(quoteIdentifier(relationship.table())).append(" c WHERE ");
        appendNonNullPredicates(sql, mappings);
        sql.append(" AND NOT EXISTS (SELECT 1 FROM ")
                .append(parentReference(database, relationship.referencedDatabase(), relationship.referencedTable()))
                .append(" p WHERE ");
        appendEqualityPredicates(sql, mappings);
        sql.append(") ORDER BY ");
        for (int i = 0; i < mappings.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append("c.").append(quoteIdentifier(mappings.get(i).columnName()));
        }
        sql.append(" LIMIT ").append(MAX_SAMPLE_VALUES);

        List<List<String>> samples = new ArrayList<>();
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            try (ResultSet result = statement.executeQuery(sql.toString())) {
                while (samples.size() < MAX_SAMPLE_VALUES && result.next()) {
                    List<String> tuple = new ArrayList<>(mappings.size());
                    for (int i = 0; i < mappings.size(); i++) tuple.add(boundEvidence(result.getString(i + 1)));
                    samples.add(List.copyOf(tuple));
                }
            }
        } catch (SQLException failure) {
            if (isTimeout(failure)) throw queryTimedOut();
            throw failure;
        }
        return List.copyOf(samples);
    }

    private static void appendNonNullPredicates(StringBuilder sql,
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings) {
        for (int i = 0; i < mappings.size(); i++) {
            if (i > 0) sql.append(" AND ");
            sql.append("c.").append(quoteIdentifier(mappings.get(i).columnName())).append(" IS NOT NULL");
        }
    }

    private static void appendEqualityPredicates(StringBuilder sql,
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings) {
        for (int i = 0; i < mappings.size(); i++) {
            if (i > 0) sql.append(" AND ");
            var mapping = mappings.get(i);
            sql.append("p.").append(quoteIdentifier(mapping.referencedColumn())).append(" = c.")
                    .append(quoteIdentifier(mapping.columnName()));
        }
    }

    private static String parentReference(String currentDatabase, String parentDatabase, String parentTable) {
        if (currentDatabase.equals(parentDatabase)) return quoteIdentifier(parentTable);
        return quoteIdentifier(parentDatabase) + "." + quoteIdentifier(parentTable);
    }

    private static String quoteIdentifier(String identifier) { return "`" + identifier.replace("`", "``") + "`"; }

    private static String boundEvidence(String value) {
        if (value == null) return "<NULL>";
        String sanitized = value.chars().map(character -> Character.isISOControl(character) ? '?' : character)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return sanitized.length() <= MAX_SAMPLE_VALUE_CHARS ? sanitized : sanitized.substring(0, MAX_SAMPLE_VALUE_CHARS);
    }

    private static boolean isTimeout(SQLException failure) {
        return failure instanceof SQLTimeoutException || "HYT00".equals(failure.getSQLState())
                || "S1T00".equals(failure.getSQLState());
    }

    private static ResponseStatusException queryTimedOut() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Orphan detection query timed out");
    }

    private static String unsupportedReason(SchemaDiscoveryResponse.RelationshipMetadata relationship,
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings, String database) {
        if (mappings == null || mappings.isEmpty()) return "Foreign-key column metadata is missing";
        if (mappings.size() > MAX_FOREIGN_KEY_COLUMNS) return "Foreign key exceeds the supported column limit";
        if (!present(relationship.table()) || !present(relationship.referencedTable())
                || !present(relationship.referencedDatabase()) || !present(database)) {
            return "Foreign-key table or database metadata is incomplete";
        }
        for (int i = 0; i < mappings.size(); i++) {
            var mapping = mappings.get(i);
            if (mapping == null) return "Foreign-key column metadata is incomplete";
            if (!present(mapping.columnName()) || !present(mapping.referencedColumn()))
                return "Foreign-key column metadata is incomplete";
            if (mapping.ordinalPosition() == null || mapping.ordinalPosition() != i + 1)
                return "Foreign-key sequence metadata is incomplete or ambiguous";
        }
        if (mappings.stream().map(mapping -> normalize(mapping.columnName())).distinct().count() != mappings.size()
                || mappings.stream().map(mapping -> normalize(mapping.referencedColumn())).distinct().count() != mappings.size()) {
            return "Foreign-key column mapping is duplicated or ambiguous";
        }
        return null;
    }

    private static List<SchemaDiscoveryResponse.RelationshipColumnMetadata> orderedMappings(
            SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        if (relationship.columns() == null) return List.of();
        return relationship.columns().stream()
                .sorted(Comparator.nullsLast(Comparator.comparing(
                        SchemaDiscoveryResponse.RelationshipColumnMetadata::ordinalPosition,
                        Comparator.nullsLast(Integer::compareTo))))
                .toList();
    }

    private static OrphanDetectionResponse.SkippedRelationship skipped(
            SchemaDiscoveryResponse.RelationshipMetadata relationship,
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings, String reason) {
        boolean scalar = mappings.size() == 1 && mappings.get(0) != null;
        return new OrphanDetectionResponse.SkippedRelationship(relationship.name(), relationship.table(),
                scalar ? mappings.get(0).columnName() : null, relationship.referencedDatabase(), relationship.referencedTable(),
                scalar ? mappings.get(0).referencedColumn() : null, reason, responseMappings(mappings));
    }

    private static List<OrphanDetectionResponse.ColumnMapping> responseMappings(
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> mappings) {
        return mappings.stream().filter(Objects::nonNull).map(mapping -> new OrphanDetectionResponse.ColumnMapping(
                mapping.ordinalPosition(), mapping.columnName(), mapping.referencedColumn())).toList();
    }

    private static boolean isUnnamed(SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        return relationship.name() == null || relationship.name().isBlank();
    }

    private static UnnamedRelationshipKey unnamedKey(SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        return new UnnamedRelationshipKey(normalize(relationship.table()), normalize(relationship.referencedDatabase()),
                normalize(relationship.referencedTable()));
    }

    private static String normalizedKey(SchemaDiscoveryResponse.RelationshipMetadata relationship) {
        List<SchemaDiscoveryResponse.RelationshipColumnMetadata> columns = relationship.columns() == null
                ? List.of() : relationship.columns();
        return normalize(relationship.referencedDatabase()) + "\u0000" + normalize(relationship.referencedTable())
                + "\u0000" + columns.stream().filter(Objects::nonNull).map(column -> normalize(column.columnName())
                        + "\u0000" + normalize(column.referencedColumn()) + "\u0000" + column.ordinalPosition())
                        .reduce((a, b) -> a + "\u0001" + b).orElse("");
    }

    private static String normalize(String value) { return value == null ? "" : value.toLowerCase(Locale.ROOT); }
    private static boolean present(String value) { return value != null && !value.isBlank(); }

    private record UnnamedRelationshipKey(String childTable, String parentDatabase, String parentTable) {}
}
