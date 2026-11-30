package com.traceguard.datasource;

import java.util.List;

public record ScanRuleConfiguration(List<RequiredRule> requiredRules, List<NaturalKeyRule> naturalKeyRules,
        List<RelationshipRule> relationshipRules) {
    public ScanRuleConfiguration {
        requiredRules = List.copyOf(requiredRules);
        naturalKeyRules = List.copyOf(naturalKeyRules);
        relationshipRules = List.copyOf(relationshipRules);
    }

    public record RequiredRule(long ruleId, String tableName, String columnName) {}
    public record NaturalKeyRule(long ruleId, String tableName, String columnName) {}
    public record RelationshipRule(long ruleId, String kind, String fromTable, String fromColumn,
            String toTable, String toColumn) {}
}
