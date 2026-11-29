package com.traceguard.datasource;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record SchemaDiscoveryRequest(
        @NotBlank @Size(max = 16) @Pattern(regexp = "(?i)mysql") String engine,
        @NotBlank @Size(max = 253) @Pattern(regexp = "[A-Za-z0-9.:-]+") String host,
        @NotNull @Min(1) @Max(65535) Integer port,
        @NotBlank @Size(max = 64) @Pattern(regexp = "[A-Za-z0-9_$]+") String database,
        @NotBlank @Size(max = 80) String username,
        @NotNull @Size(max = 256) String password) {

    ConnectionValidationRequest connectionRequest() {
        return new ConnectionValidationRequest(engine, host, port, database, username, password);
    }
}
