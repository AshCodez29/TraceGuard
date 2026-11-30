package com.traceguard.ai;

public record GenerateRecommendationsRequest(Boolean regenerate) {
    public boolean shouldRegenerate() { return Boolean.TRUE.equals(regenerate); }
}
