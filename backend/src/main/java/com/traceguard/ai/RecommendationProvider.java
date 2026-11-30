package com.traceguard.ai;

import java.util.List;

public interface RecommendationProvider {
    List<RecommendationContent> generate(List<NormalizedFinding> findings);
}
