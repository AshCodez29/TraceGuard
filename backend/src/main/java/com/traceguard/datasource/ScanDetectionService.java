package com.traceguard.datasource;

import java.util.List;
import org.springframework.stereotype.Service;

/** Runs the configured deterministic detectors together on one secured target snapshot. */
@Service
public class ScanDetectionService {
    private final DetectionCoordinator coordinator;
    private final OrphanDetectionService orphanDetector;
    private final SchemaDiscoveryService schemaDiscovery;

    public ScanDetectionService(DetectionCoordinator coordinator, OrphanDetectionService orphanDetector,
            SchemaDiscoveryService schemaDiscovery) {
        this.coordinator = coordinator;
        this.orphanDetector = orphanDetector;
        this.schemaDiscovery = schemaDiscovery;
    }

    public DetectionRunResult detect(SchemaDiscoveryRequest request, ScanRuleConfiguration rules) {
        if (rules == null) throw new IllegalArgumentException("Scan rule configuration is required");
        if (rules.requiredRules().size() > RuleDetectorSupport.MAX_RULES
                || rules.naturalKeyRules().size() > RuleDetectorSupport.MAX_RULES
                || rules.relationshipRules().size() > RuleDetectorSupport.MAX_RULES) {
            throw new IllegalArgumentException("Scan rule configuration exceeds the supported limit");
        }
        return coordinator.execute(request, List.of(
                new RequiredColumnDetector(schemaDiscovery, rules.requiredRules()),
                new NaturalKeyDuplicateDetector(schemaDiscovery, rules.naturalKeyRules()),
                new ConfiguredRelationshipDetector(schemaDiscovery, rules.relationshipRules()),
                orphanDetector));
    }
}
