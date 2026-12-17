package com.lingcanvas.ai.creation.api;

import java.util.Map;
import org.springframework.http.HttpStatus;

/** A business error with a client-safe code, message and optional details. */
public final class ApiException extends RuntimeException {
    final HttpStatus status;
    final String code;
    final Map<String, ?> details;
    final long retryAfterSeconds;

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public Map<String, ?> details() { return details; }
    public long retryAfterSeconds() { return retryAfterSeconds; }

    public ApiException(HttpStatus status, String code, String message, Map<String, ?> details) {
        this(status, code, message, details, 1);
    }

    public ApiException(HttpStatus status, String code, String message, Map<String, ?> details, long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }
}
