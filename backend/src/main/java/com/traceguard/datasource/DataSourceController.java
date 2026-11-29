package com.traceguard.datasource;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/data-sources")
public class DataSourceController {
    private final DataSourceConnectionService connectionService;

    public DataSourceController(DataSourceConnectionService connectionService) {
        this.connectionService = connectionService;
    }

    @PostMapping("/validate")
    public ResponseEntity<ConnectionValidationResponse> validate(@Valid @RequestBody ConnectionValidationRequest request) {
        return ResponseEntity.ok(connectionService.validate(request));
    }
}
