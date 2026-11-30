package com.traceguard.ai;

import org.springframework.http.HttpStatus;

public class RecommendationException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final Long runId;
    private final String runStatus;

    public RecommendationException(HttpStatus status, String code, String message) {
        this(status, code, message, null, null);
    }

    public RecommendationException(HttpStatus status, String code, String message, Long runId, String runStatus) {
        super(message);
        this.status = status;
        this.code = code;
        this.runId = runId;
        this.runStatus = runStatus;
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public Long runId() { return runId; }
    public String runStatus() { return runStatus; }
}
