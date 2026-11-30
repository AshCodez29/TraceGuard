package com.traceguard.ai;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/** API response; trusted identifiers and deterministic severity are server-populated. */
public record RecommendationItem(long issueId, long scanId, String issueType, String originalSeverity,
        RecommendationPriority recommendedPriority, String explanation, List<String> likelyCauses,
        String businessImpact, List<RecommendationAction> recommendedActions, List<String> risks,
        List<String> verificationSteps, BigDecimal confidence, Instant generatedAt, String modelName) {}
