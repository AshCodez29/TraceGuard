package com.traceguard.ai;

import java.math.BigDecimal;
import java.util.List;

/** Provider-generated advisory content. Trusted issue identifiers are deliberately absent. */
public record RecommendationContent(Integer findingIndex, String recommendedPriority, String explanation,
        List<String> likelyCauses, String businessImpact, List<RecommendationAction> recommendedActions,
        List<String> risks, List<String> verificationSteps, BigDecimal confidence) {
    /** Convenience constructor for trusted test providers; the HTTP client requires an explicit index. */
    public RecommendationContent(String recommendedPriority, String explanation,
            List<String> likelyCauses, String businessImpact, List<RecommendationAction> recommendedActions,
            List<String> risks, List<String> verificationSteps, BigDecimal confidence) {
        this(null, recommendedPriority, explanation, likelyCauses, businessImpact, recommendedActions,
                risks, verificationSteps, confidence);
    }
}
