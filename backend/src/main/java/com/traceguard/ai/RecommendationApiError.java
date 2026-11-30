package com.traceguard.ai;

public record RecommendationApiError(String error, String message, Long runId, String status) {}
