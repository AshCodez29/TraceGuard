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

    public SchemaDiscoveryController(SchemaDiscoveryService discoveryService) {
        this.discoveryService = discoveryService;
    }

    @PostMapping("/discover")
    public ResponseEntity<SchemaDiscoveryResponse> discover(@Valid @RequestBody SchemaDiscoveryRequest request) {
        return ResponseEntity.ok(discoveryService.discover(request));
    }
}
