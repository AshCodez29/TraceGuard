package com.traceguard.datasource;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SchemaDiscoveryService {
    private static final int MAX_TABLES = 500;
    private static final int MAX_METADATA_ENTRIES = 20_000;
    private static final int MAX_RESPONSE_BYTES = 2_000_000;
    private static final int MAX_DEFAULT_CHARS = 256;
    private static final int MAX_FILTER_CHARS = 256;

    private final DataSourceConnectionService secureConnections;
    private final ObjectMapper objectMapper;

    public SchemaDiscoveryService(DataSourceConnectionService secureConnections, ObjectMapper objectMapper) {
        this.secureConnections = secureConnections;
        this.objectMapper = objectMapper;
    }

    public SchemaDiscoveryResponse discover(SchemaDiscoveryRequest request) {
        SchemaDiscoveryResponse response = secureConnections.withReadOnlyConnection(
                request.connectionRequest(), connection -> extract(connection, request.database()));
        try {
            if (objectMapper.writeValueAsBytes(response).length > MAX_RESPONSE_BYTES) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Discovered schema exceeds the response size limit");
            }
        } catch (JsonProcessingException serializationFailure) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Could not format discovered schema");
        }
        return response;
    }

    private SchemaDiscoveryResponse extract(Connection connection, String database) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<SchemaDiscoveryResponse.TableMetadata> tables = new ArrayList<>();
        List<FkRow> foreignKeyRows = new ArrayList<>();
        int[] entryCount = {0};

        try (ResultSet tableRows = metadata.getTables(database, null, "%", new String[]{"TABLE"})) {
            while (tableRows.next()) {
                if (tables.size() >= MAX_TABLES) tooLarge();
                String tableName = tableRows.getString("TABLE_NAME");
                String tableType = tableRows.getString("TABLE_TYPE");
                List<SchemaDiscoveryResponse.ColumnMetadata> columns = columns(metadata, database, tableName, entryCount);
                SchemaDiscoveryResponse.PrimaryKeyMetadata primaryKey = primaryKey(metadata, database, tableName, entryCount);
                List<SchemaDiscoveryResponse.IndexMetadata> indexes = indexes(metadata, database, tableName, entryCount);
                foreignKeyRows.addAll(foreignKeys(metadata, database, tableName, entryCount));
                tables.add(new SchemaDiscoveryResponse.TableMetadata(tableName, tableType, columns, primaryKey, indexes));
            }
        }
        tables.sort(Comparator.comparing(SchemaDiscoveryResponse.TableMetadata::name, String.CASE_INSENSITIVE_ORDER));
        List<SchemaDiscoveryResponse.RelationshipMetadata> relationships = relationships(foreignKeyRows, entryCount);
        SchemaDiscoveryResponse result = new SchemaDiscoveryResponse("mysql", database, tables.size(),
                List.copyOf(tables), List.copyOf(relationships));
        return result;
    }

    private List<SchemaDiscoveryResponse.ColumnMetadata> columns(DatabaseMetaData metadata, String database,
            String table, int[] entryCount) throws SQLException {
        List<SchemaDiscoveryResponse.ColumnMetadata> columns = new ArrayList<>();
        String escape = metadata.getSearchStringEscape();
        String tablePattern = escapePattern(table, escape);
        try (ResultSet rows = metadata.getColumns(database, null, tablePattern, "%")) {
            while (rows.next()) {
                count(entryCount);
                String returnedTable = rows.getString("TABLE_NAME");
                if (!sameTableName(metadata, table, returnedTable)) continue;
                int nullableCode = rows.getInt("NULLABLE");
                Boolean nullable = rows.wasNull() || nullableCode == DatabaseMetaData.columnNullableUnknown
                        ? null : nullableCode != DatabaseMetaData.columnNoNulls;
                columns.add(new SchemaDiscoveryResponse.ColumnMetadata(
                        rows.getString("COLUMN_NAME"), rows.getString("TYPE_NAME"), nullableInt(rows, "DATA_TYPE"),
                        nullableInt(rows, "COLUMN_SIZE"), nullableInt(rows, "DECIMAL_DIGITS"), nullable,
                        safeDefault(rows.getString("COLUMN_DEF")), nullableInt(rows, "ORDINAL_POSITION"),
                        safeBoolean(rows, "IS_AUTOINCREMENT"), safeBoolean(rows, "IS_GENERATEDCOLUMN")));
            }
        }
        columns.sort(Comparator.comparing(SchemaDiscoveryResponse.ColumnMetadata::ordinalPosition,
                Comparator.nullsLast(Integer::compareTo)));
        return List.copyOf(columns);
    }

    private SchemaDiscoveryResponse.PrimaryKeyMetadata primaryKey(DatabaseMetaData metadata, String database,
            String table, int[] entryCount) throws SQLException {
        TreeMap<Integer, String> orderedColumns = new TreeMap<>();
        String name = null;
        try (ResultSet rows = metadata.getPrimaryKeys(database, null, table)) {
            while (rows.next()) {
                count(entryCount);
                if (name == null) name = rows.getString("PK_NAME");
                orderedColumns.put(rows.getInt("KEY_SEQ"), rows.getString("COLUMN_NAME"));
            }
        }
        if (orderedColumns.isEmpty()) return null;
        return new SchemaDiscoveryResponse.PrimaryKeyMetadata(name, List.copyOf(orderedColumns.values()));
    }

    private List<SchemaDiscoveryResponse.IndexMetadata> indexes(DatabaseMetaData metadata, String database,
            String table, int[] entryCount) throws SQLException {
        Map<String, IndexBuilder> builders = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try (ResultSet rows = metadata.getIndexInfo(database, null, table, false, false)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME");
                if (name == null) continue; // JDBC table-statistic rows are not indexes.
                count(entryCount);
                IndexBuilder builder = builders.get(name);
                if (builder == null) {
                    Boolean nonUnique = nullableBoolean(rows, "NON_UNIQUE");
                    builder = new IndexBuilder(name, nonUnique == null ? null : !nonUnique,
                            nullableInt(rows, "TYPE"), safeText(rows.getString("FILTER_CONDITION"), MAX_FILTER_CHARS));
                    builders.put(name, builder);
                }
                builder.columns.add(new IndexColumnRow(nullableInt(rows, "ORDINAL_POSITION"),
                        rows.getString("COLUMN_NAME"), rows.getString("ASC_OR_DESC")));
            }
        }
        return builders.values().stream().map(IndexBuilder::build).toList();
    }

    private List<FkRow> foreignKeys(DatabaseMetaData metadata, String database, String table,
            int[] entryCount) throws SQLException {
        List<FkRow> rowsFound = new ArrayList<>();
        try (ResultSet rows = metadata.getImportedKeys(database, null, table)) {
            while (rows.next()) {
                count(entryCount);
                String childTable = rows.getString("FKTABLE_NAME");
                if (childTable == null || childTable.isBlank()) childTable = table;
                rowsFound.add(new FkRow(rows.getString("FK_NAME"), childTable,
                        rows.getString("PKTABLE_CAT"), rows.getString("PKTABLE_SCHEM"), rows.getString("PKTABLE_NAME"),
                        rows.getString("FKCOLUMN_NAME"), rows.getString("PKCOLUMN_NAME"), nullableInt(rows, "KEY_SEQ"),
                        nullableInt(rows, "UPDATE_RULE"), nullableInt(rows, "DELETE_RULE"), nullableInt(rows, "DEFERRABILITY")));
            }
        }
        return rowsFound;
    }

    private List<SchemaDiscoveryResponse.RelationshipMetadata> relationships(List<FkRow> rows, int[] entryCount) {
        Map<NamedForeignKey, List<FkRow>> namedGroups = new LinkedHashMap<>();
        Map<UnnamedForeignKey, List<FkRow>> unnamedGroups = new LinkedHashMap<>();
        List<FkRow> ungrouped = new ArrayList<>();
        for (FkRow row : rows) {
            if (row.name != null && !row.name.isBlank()) {
                namedGroups.computeIfAbsent(new NamedForeignKey(row.table, row.name, parentOf(row), row.updateRule,
                        row.deleteRule, row.deferrability), ignored -> new ArrayList<>()).add(row);
            } else if (row.hasCompleteUnnamedKey()) {
                unnamedGroups.computeIfAbsent(new UnnamedForeignKey(row.table, parentOf(row), row.updateRule,
                        row.deleteRule, row.deferrability), ignored -> new ArrayList<>()).add(row);
            } else {
                ungrouped.add(row);
            }
        }
        List<SchemaDiscoveryResponse.RelationshipMetadata> result = new ArrayList<>();
        namedGroups.values().forEach(group -> result.add(toRelationship(group, entryCount)));
        for (List<FkRow> candidates : unnamedGroups.values()) {
            candidates.sort(Comparator.comparing(FkRow::sequence));
            if (isUnambiguousComposite(candidates)) result.add(toRelationship(candidates, entryCount));
            else for (FkRow row : candidates) result.add(toRelationship(List.of(row), entryCount));
        }
        for (FkRow row : ungrouped) result.add(toRelationship(List.of(row), entryCount));
        result.sort(Comparator.comparing(SchemaDiscoveryResponse.RelationshipMetadata::table, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(r -> r.name() == null ? "" : r.name(), String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    private static SchemaDiscoveryResponse.RelationshipMetadata toRelationship(List<FkRow> group, int[] entryCount) {
        List<FkRow> ordered = new ArrayList<>(group);
        ordered.sort(Comparator.comparing(FkRow::sequence, Comparator.nullsLast(Integer::compareTo)));
        FkRow first = ordered.get(0);
        List<SchemaDiscoveryResponse.RelationshipColumnMetadata> columns = ordered.stream()
                .map(row -> new SchemaDiscoveryResponse.RelationshipColumnMetadata(row.sequence, row.column,
                        row.referencedColumn)).toList();
        count(entryCount);
        return new SchemaDiscoveryResponse.RelationshipMetadata(first.name, first.table, first.referencedDatabase(),
                first.referencedTable, columns, first.updateRule, first.deleteRule, first.deferrability);
    }

    private static boolean isUnambiguousComposite(List<FkRow> candidates) {
        // Without FK_NAME, only a complete 1..N sequence for one child, parent, and rule set is
        // evidence of a composite FK. Gaps, duplicate sequence numbers, or incomplete rows stay
        // separate. If a driver omits rows so unrelated keys resemble one complete sequence,
        // JDBC metadata has no remaining identifier to distinguish them.
        if (candidates.size() < 2) return false;
        for (int i = 0; i < candidates.size(); i++) {
            if (candidates.get(i).sequence != i + 1) return false;
        }
        return true;
    }

    private static ParentKey parentOf(FkRow row) {
        return new ParentKey(row.referencedCatalog, row.referencedSchema, row.referencedTable);
    }

    private static String escapePattern(String table, String escape) {
        if (table == null || escape == null || escape.isBlank() || escape.indexOf('%') >= 0
                || escape.indexOf('_') >= 0 || escape.chars().anyMatch(Character::isISOControl)) return table;
        return table.replace(escape, escape + escape).replace("%", escape + "%").replace("_", escape + "_");
    }

    private static boolean sameTableName(DatabaseMetaData metadata, String expected, String actual) throws SQLException {
        if (expected == null || actual == null) return false;
        if (expected.equals(actual)) return true;
        boolean caseInsensitive = metadata.storesLowerCaseIdentifiers() || metadata.storesUpperCaseIdentifiers()
                || metadata.storesMixedCaseIdentifiers();
        return caseInsensitive && expected.equalsIgnoreCase(actual);
    }

    private static Integer nullableInt(ResultSet rows, String column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    private static Boolean nullableBoolean(ResultSet rows, String column) throws SQLException {
        boolean value = rows.getBoolean(column);
        return rows.wasNull() ? null : value;
    }

    private static Boolean safeBoolean(ResultSet rows, String column) throws SQLException {
        String value = rows.getString(column);
        if (value == null) return null;
        if ("YES".equalsIgnoreCase(value)) return true;
        if ("NO".equalsIgnoreCase(value)) return false;
        return null;
    }

    private static String safeDefault(String value) {
        if (value == null || value.length() > MAX_DEFAULT_CHARS) return null;
        return value.chars().anyMatch(Character::isISOControl) ? null : value;
    }

    private static String safeText(String value, int maxLength) {
        return value == null || value.length() > maxLength || value.chars().anyMatch(Character::isISOControl) ? null : value;
    }

    private static void count(int[] entryCount) {
        if (++entryCount[0] > MAX_METADATA_ENTRIES) tooLarge();
    }

    private static void tooLarge() {
        throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Discovered schema exceeds the metadata limit");
    }

    private record ParentKey(String catalog, String schema, String table) {}
    private record NamedForeignKey(String childTable, String name, ParentKey parent, Integer updateRule,
            Integer deleteRule, Integer deferrability) {}
    private record UnnamedForeignKey(String childTable, ParentKey parent, Integer updateRule,
            Integer deleteRule, Integer deferrability) {}

    private record FkRow(String name, String table, String referencedCatalog, String referencedSchema,
            String referencedTable, String column, String referencedColumn, Integer sequence,
            Integer updateRule, Integer deleteRule, Integer deferrability) {
        String referencedDatabase() { return referencedCatalog == null ? referencedSchema : referencedCatalog; }
        boolean hasCompleteUnnamedKey() {
            return table != null && !table.isBlank() && referencedTable != null && !referencedTable.isBlank()
                    && column != null && !column.isBlank() && referencedColumn != null && !referencedColumn.isBlank()
                    && sequence != null && sequence > 0;
        }
    }

    private record IndexColumnRow(Integer position, String name, String direction) {}

    private static final class IndexBuilder {
        private final String name;
        private final Boolean unique;
        private final Integer type;
        private final String filter;
        private final List<IndexColumnRow> columns = new ArrayList<>();
        IndexBuilder(String name, Boolean unique, Integer type, String filter) {
            this.name = name; this.unique = unique; this.type = type; this.filter = filter;
        }
        SchemaDiscoveryResponse.IndexMetadata build() {
            columns.sort(Comparator.comparing(IndexColumnRow::position, Comparator.nullsLast(Integer::compareTo)));
            List<SchemaDiscoveryResponse.IndexColumnMetadata> mapped = columns.stream()
                    .map(c -> new SchemaDiscoveryResponse.IndexColumnMetadata(c.position, c.name, c.direction)).toList();
            return new SchemaDiscoveryResponse.IndexMetadata(name, unique, type, filter, mapped);
        }
    }
}
