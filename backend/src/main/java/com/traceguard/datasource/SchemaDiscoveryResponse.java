package com.traceguard.datasource;

import java.util.List;

public record SchemaDiscoveryResponse(String engine, String database, int tableCount,
        List<TableMetadata> tables, List<RelationshipMetadata> relationships) {
    public record TableMetadata(String name, String tableType, List<ColumnMetadata> columns,
            PrimaryKeyMetadata primaryKey, List<IndexMetadata> indexes) {}

    public record ColumnMetadata(String name, String typeName, Integer jdbcType, Integer size,
            Integer decimalDigits, Boolean nullable, String defaultValue, Integer ordinalPosition,
            Boolean autoIncrement, Boolean generated) {}

    public record PrimaryKeyMetadata(String name, List<String> columns) {}

    public record IndexMetadata(String name, Boolean unique, Integer indexType,
            String filterCondition, List<IndexColumnMetadata> columns) {}

    public record IndexColumnMetadata(Integer ordinalPosition, String columnName, String direction) {}

    public record RelationshipMetadata(String name, String table, String referencedDatabase,
            String referencedTable, List<RelationshipColumnMetadata> columns, Integer updateRule,
            Integer deleteRule, Integer deferrability) {}

    public record RelationshipColumnMetadata(Integer ordinalPosition, String columnName,
            String referencedColumn) {}
}
