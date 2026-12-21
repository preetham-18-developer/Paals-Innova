package com.smartnav.core.web.error;

import org.springframework.http.HttpStatus;

public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String service;
    private final boolean retryable;
    private final Long retryAfterSeconds;

    public ApiException(HttpStatus status, String code, String message, String service, boolean retryable) {
        this(status, code, message, service, retryable, null);
    }

    public ApiException(
            HttpStatus status,
            String code,
            String message,
            String service,
            boolean retryable,
            Long retryAfterSeconds
    ) {
        super(message);
        this.status = status;
        this.code = code;
        this.service = service;
        this.retryable = retryable;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }
    public String getService() { return service; }
    public boolean isRetryable() { return retryable; }
    public Long getRetryAfterSeconds() { return retryAfterSeconds; }
}
