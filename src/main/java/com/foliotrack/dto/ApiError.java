package com.foliotrack.dto;

import org.springframework.http.HttpStatus;

import java.time.Instant;
import java.util.List;

// The single error shape every endpoint returns, so clients parse failures one way.
// fieldErrors is always present (empty when the error isn't about specific inputs).
public record ApiError(
        Instant timestamp,
        int status,
        String error,
        String message,
        String path,
        List<FieldViolation> fieldErrors) {

    // One place that turns a status into the body, used by GlobalExceptionHandler and by the security filters
    public static ApiError of(HttpStatus status, String message, String path, List<FieldViolation> fieldErrors) {
        return new ApiError(Instant.now(), status.value(), status.getReasonPhrase(), message, path, fieldErrors);
    }

    public record FieldViolation(String field, String message) {
    }
}
