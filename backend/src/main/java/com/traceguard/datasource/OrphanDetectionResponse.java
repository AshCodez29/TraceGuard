package com.traceguard.datasource;

import java.util.List;

public record OrphanDetectionResponse(String engine, String database, int relationshipsChecked,
        int relationshipsSkipped, List<Finding> findings, List<SkippedRelationship> skippedRelationships) {

    public record Finding(String relationshipName, String childTable, String childColumn,
            String parentDatabase, String parentTable, String parentColumn, long orphanCount,
            List<String> sampleValues) {}

    public record SkippedRelationship(String relationshipName, String childTable, String childColumn,
            String parentDatabase, String parentTable, String parentColumn, String reason) {}
}
