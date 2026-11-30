package com.traceguard.ai;

import java.time.Instant;

public record RecommendationRunSummary(long runId, String status, String modelName,
        Instant startedAt, Instant completedAt, int totalFindings, int completedFindings, String errorCode) {}
