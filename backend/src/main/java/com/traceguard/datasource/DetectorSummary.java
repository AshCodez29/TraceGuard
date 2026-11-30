package com.traceguard.datasource;

import java.util.List;

public record DetectorSummary(String detectorType, int rulesEvaluated, int findingsProduced,
        int rulesSkipped, List<String> skippedReasons) {
    public DetectorSummary {
        skippedReasons = List.copyOf(skippedReasons);
    }
}
