package com.traceguard.datasource;

public record ConnectionValidationResponse(boolean valid, String engine, String host, String database, String message) {}
