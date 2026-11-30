package com.traceguard.ai;

import java.time.Instant;
import java.util.List;

public record RecommendationRunResponse(long runId, long scanId, String status, String modelName,
        Instant startedAt, Instant completedAt, int totalFindings, int completedFindings,
        String errorCode, List<RecommendationItem> recommendations) {}
