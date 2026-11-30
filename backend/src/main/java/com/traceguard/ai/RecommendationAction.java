package com.traceguard.ai;

public record RecommendationAction(String title, String description, String suggestedApproach,
        String illustrativeSql, String riskLevel) {}
