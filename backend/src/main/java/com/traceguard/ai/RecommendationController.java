package com.traceguard.ai;

import java.security.Principal;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/scans/{scanId}/recommendations")
public class RecommendationController {
    private final RecommendationService recommendations;

    public RecommendationController(RecommendationService recommendations) {
        this.recommendations = recommendations;
    }

    @PostMapping
    public ResponseEntity<RecommendationRunResponse> generate(@PathVariable long scanId,
            @RequestBody(required = false) GenerateRecommendationsRequest request, Principal principal) {
        return ResponseEntity.ok(recommendations.generate(scanId, principal.getName(), request));
    }

    @GetMapping
    public ScanRecommendationsResponse get(@PathVariable long scanId,
            @RequestParam(required = false) Long runId, Principal principal) {
        return recommendations.get(scanId, principal.getName(), runId);
    }
}

@RestControllerAdvice(assignableTypes = RecommendationController.class)
class RecommendationControllerAdvice {
    @ExceptionHandler(RecommendationException.class)
    public ResponseEntity<RecommendationApiError> recommendationError(RecommendationException exception) {
        return ResponseEntity.status(exception.status()).body(new RecommendationApiError(
                exception.code(), exception.getMessage(), exception.runId(), exception.runStatus()));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<RecommendationApiError> statusError(ResponseStatusException exception) {
        HttpStatus status = HttpStatus.valueOf(exception.getStatusCode().value());
        String code = status.is4xxClientError() ? "request_rejected" : "recommendation_service_unavailable";
        String message = exception.getReason() == null ? "Recommendation request failed" : exception.getReason();
        return ResponseEntity.status(status).body(new RecommendationApiError(code, message, null, null));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<RecommendationApiError> unexpected(Exception exception) {
        return ResponseEntity.internalServerError().body(new RecommendationApiError(
                "internal_error", "Recommendation request failed", null, null));
    }
}
