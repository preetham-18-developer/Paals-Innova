package com.smartnav.core.web.error;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiErrorResponse(
        boolean success,
        ErrorDetail error,
        String traceId,
        Instant timestamp
) {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorDetail(
            String code,
            String message,
            String service,
            boolean retryable,
            Long retryAfterSeconds
    ) {}

    public static ApiErrorResponse of(
            String code,
            String message,
            String service,
            boolean retryable,
            Long retryAfterSeconds,
            String traceId
    ) {
        return new ApiErrorResponse(
                false,
                new ErrorDetail(code, message, service, retryable, retryAfterSeconds),
                traceId,
                Instant.now()
        );
    }
}
