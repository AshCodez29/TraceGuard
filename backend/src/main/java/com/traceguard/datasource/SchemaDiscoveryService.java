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
        try (ResultSet rows = metadata.getColumns(database, null, table, "%")) {
            while (rows.next()) {
                count(entryCount);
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
                rowsFound.add(new FkRow(rows.getString("FK_NAME"), table,
                        rows.getString("PKTABLE_CAT"), rows.getString("PKTABLE_SCHEM"), rows.getString("PKTABLE_NAME"),
                        rows.getString("FKCOLUMN_NAME"), rows.getString("PKCOLUMN_NAME"), nullableInt(rows, "KEY_SEQ"),
                        nullableInt(rows, "UPDATE_RULE"), nullableInt(rows, "DELETE_RULE"), nullableInt(rows, "DEFERRABILITY")));
            }
        }
        return rowsFound;
    }

    private List<SchemaDiscoveryResponse.RelationshipMetadata> relationships(List<FkRow> rows, int[] entryCount) {
        Map<String, List<FkRow>> groups = new LinkedHashMap<>();
        int unnamed = 0;
        for (FkRow row : rows) {
            String key = row.table + "\u0000" + (row.name == null ? "unnamed-" + unnamed++ : row.name);
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }
        List<SchemaDiscoveryResponse.RelationshipMetadata> result = new ArrayList<>();
        for (List<FkRow> group : groups.values()) {
            group.sort(Comparator.comparing(FkRow::sequence, Comparator.nullsLast(Integer::compareTo)));
            FkRow first = group.get(0);
            List<SchemaDiscoveryResponse.RelationshipColumnMetadata> columns = group.stream()
                    .map(row -> new SchemaDiscoveryResponse.RelationshipColumnMetadata(row.sequence, row.column, row.referencedColumn)).toList();
            count(entryCount);
            result.add(new SchemaDiscoveryResponse.RelationshipMetadata(first.name, first.table,
                    first.referencedDatabase(), first.referencedTable, columns, first.updateRule, first.deleteRule, first.deferrability));
        }
        result.sort(Comparator.comparing(SchemaDiscoveryResponse.RelationshipMetadata::table, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(r -> r.name() == null ? "" : r.name(), String.CASE_INSENSITIVE_ORDER));
        return result;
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

    private record FkRow(String name, String table, String referencedCatalog, String referencedSchema,
            String referencedTable, String column, String referencedColumn, Integer sequence,
            Integer updateRule, Integer deleteRule, Integer deferrability) {
        String referencedDatabase() { return referencedCatalog == null ? referencedSchema : referencedCatalog; }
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
