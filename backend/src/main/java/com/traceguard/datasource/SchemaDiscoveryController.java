package com.traceguard.datasource;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/data-sources")
public class SchemaDiscoveryController {
    private final SchemaDiscoveryService discoveryService;
    private final OrphanDetectionService orphanDetectionService;

    public SchemaDiscoveryController(SchemaDiscoveryService discoveryService, OrphanDetectionService orphanDetectionService) {
        this.discoveryService = discoveryService;
        this.orphanDetectionService = orphanDetectionService;
    }

    @PostMapping("/discover")
    public ResponseEntity<SchemaDiscoveryResponse> discover(@Valid @RequestBody SchemaDiscoveryRequest request) {
        return ResponseEntity.ok(discoveryService.discover(request));
    }

    @PostMapping("/detect-orphans")
    public ResponseEntity<OrphanDetectionResponse> detectOrphans(@Valid @RequestBody SchemaDiscoveryRequest request) {
        return ResponseEntity.ok(orphanDetectionService.detect(request));
    }
}
