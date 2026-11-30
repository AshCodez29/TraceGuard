package com.traceguard.ai;

import java.util.List;

public record ScanRecommendationsResponse(long scanId, String status, RecommendationRunResponse latestRun,
        List<RecommendationRunSummary> history) {}
