package com.traceguard.datasource;

/** A configured relationship verified against discovered target metadata. */
public record DetectedRelationship(String fromTable, String fromColumn, String toTable, String toColumn) {}
