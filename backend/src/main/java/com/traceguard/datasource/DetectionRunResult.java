package com.traceguard.datasource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Structured results and persistable findings from one committed target snapshot. */
public record DetectionRunResult(Map<String, Object> detectorResults, List<DetectionFinding> findings,
        List<DetectedRelationship> configuredRelationships) {
    public DetectionRunResult(Map<String, Object> detectorResults, List<DetectionFinding> findings) {
        this(detectorResults, findings, List.of());
    }

    public DetectionRunResult {
        detectorResults = Collections.unmodifiableMap(new LinkedHashMap<>(detectorResults));
        findings = List.copyOf(findings);
        configuredRelationships = List.copyOf(configuredRelationships);
    }

    public int issuesFound() { return findings.size(); }
}
