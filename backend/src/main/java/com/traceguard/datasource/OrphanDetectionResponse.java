package com.traceguard.datasource;

import java.util.List;

public record OrphanDetectionResponse(String engine, String database, int relationshipsChecked,
        int relationshipsSkipped, List<Finding> findings, List<SkippedRelationship> skippedRelationships) {

    public record Finding(String relationshipName, String childTable, String childColumn,
            String parentDatabase, String parentTable, String parentColumn, long orphanCount,
            List<String> sampleValues, List<ColumnMapping> columnMappings, List<List<String>> sampleTuples) {
        public Finding(String relationshipName, String childTable, String childColumn,
                String parentDatabase, String parentTable, String parentColumn, long orphanCount,
                List<String> sampleValues) {
            this(relationshipName, childTable, childColumn, parentDatabase, parentTable, parentColumn, orphanCount,
                    sampleValues, childColumn == null || parentColumn == null ? List.of()
                            : List.of(new ColumnMapping(1, childColumn, parentColumn)),
                    sampleValues.stream().map(List::of).toList());
        }
    }

    public record SkippedRelationship(String relationshipName, String childTable, String childColumn,
            String parentDatabase, String parentTable, String parentColumn, String reason,
            List<ColumnMapping> columnMappings) {
        public SkippedRelationship(String relationshipName, String childTable, String childColumn,
                String parentDatabase, String parentTable, String parentColumn, String reason) {
            this(relationshipName, childTable, childColumn, parentDatabase, parentTable, parentColumn, reason,
                    childColumn == null || parentColumn == null ? List.of()
                            : List.of(new ColumnMapping(1, childColumn, parentColumn)));
        }
    }

    public record ColumnMapping(Integer ordinalPosition, String childColumn, String parentColumn) {}
}
