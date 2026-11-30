package com.traceguard.ai;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;

/** Rejects incomplete or unbounded provider output before any persistence or API success response. */
final class RecommendationContentValidator {
    List<RecommendationContent> validate(List<RecommendationContent> content, int expectedCount) {
        if (content == null || content.size() != expectedCount) throw invalid();
        return content.stream().map(this::validateOne).toList();
    }

    private RecommendationContent validateOne(RecommendationContent item) {
        if (item == null) throw invalid();
        String priority = enumValue(item.recommendedPriority(), "CRITICAL", "HIGH", "MEDIUM", "LOW");
        String explanation = text(item.explanation(), 4_000);
        List<String> causes = texts(item.likelyCauses(), 8, 1_000, false);
        String impact = text(item.businessImpact(), 2_000);
        if (item.recommendedActions() == null || item.recommendedActions().isEmpty() || item.recommendedActions().size() > 8) throw invalid();
        List<RecommendationAction> actions = item.recommendedActions().stream().map(this::action).toList();
        List<String> risks = texts(item.risks(), 8, 1_000, false);
        List<String> checks = texts(item.verificationSteps(), 8, 1_000, false);
        BigDecimal confidence = item.confidence();
        if (confidence == null || confidence.compareTo(BigDecimal.ZERO) < 0 || confidence.compareTo(BigDecimal.ONE) > 0) throw invalid();
        return new RecommendationContent(priority, explanation, causes, impact, actions, risks, checks,
                confidence.setScale(3, RoundingMode.HALF_UP));
    }

    private RecommendationAction action(RecommendationAction action) {
        if (action == null) throw invalid();
        String sql = action.illustrativeSql() == null || action.illustrativeSql().isBlank()
                ? "" : text(action.illustrativeSql(), 2_000);
        return new RecommendationAction(text(action.title(), 200), text(action.description(), 1_500),
                text(action.suggestedApproach(), 1_500), sql,
                enumValue(action.riskLevel(), "LOW", "MEDIUM", "HIGH", "CRITICAL"));
    }

    private static List<String> texts(List<String> values, int maximum, int maxLength, boolean allowEmpty) {
        if (values == null || values.size() > maximum || (!allowEmpty && values.isEmpty())) throw invalid();
        return values.stream().map(value -> text(value, maxLength)).toList();
    }

    private static String text(String value, int maxLength) {
        if (value == null) throw invalid();
        String cleaned = value.strip().replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "");
        if (cleaned.isBlank() || cleaned.length() > maxLength) throw invalid();
        return cleaned;
    }

    private static String enumValue(String value, String... allowed) {
        if (value == null) throw invalid();
        String normalized = value.strip().toUpperCase(Locale.ROOT);
        for (String candidate : allowed) if (candidate.equals(normalized)) return normalized;
        throw invalid();
    }

    private static GeminiProviderException invalid() {
        return new GeminiProviderException("INVALID_PROVIDER_RESPONSE");
    }
}
