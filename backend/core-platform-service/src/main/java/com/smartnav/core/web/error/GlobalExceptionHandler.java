package com.smartnav.core.web.error;

import com.smartnav.core.web.filter.TraceIdWebFilter;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;

import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiErrorResponse> handleApiException(ApiException ex, ServerWebExchange exchange) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(ex.getStatus());
        if (ex.getRetryAfterSeconds() != null && ex.getRetryAfterSeconds() > 0) {
            builder.header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()));
        }
        return builder.body(ApiErrorResponse.of(
                ex.getCode(),
                ex.getMessage(),
                ex.getService(),
                ex.isRetryable(),
                ex.getRetryAfterSeconds(),
                traceId(exchange)
        ));
    }

    @ExceptionHandler(WebExchangeBindException.class)
    public ResponseEntity<ApiErrorResponse> handleValidation(WebExchangeBindException ex, ServerWebExchange exchange) {
        String msg = ex.getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiErrorResponse.of("VALIDATION_ERROR", msg, "core-platform-service", false, null, traceId(exchange)));
    }

    @ExceptionHandler(ServerWebInputException.class)
    public ResponseEntity<ApiErrorResponse> handleBadInput(ServerWebInputException ex, ServerWebExchange exchange) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiErrorResponse.of("VALIDATION_ERROR", "Malformed request payload.", "core-platform-service", false, null, traceId(exchange)));
    }

    @ExceptionHandler(CallNotPermittedException.class)
    public ResponseEntity<ApiErrorResponse> handleCircuitOpen(CallNotPermittedException ex, ServerWebExchange exchange) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "15")
                .body(ApiErrorResponse.of(
                        "CIRCUIT_OPEN",
                        "Downstream AI service is temporarily paused. Core features (SOS, Profiles, Navigation) remain online.",
                        ex.getCausingCircuitBreakerName(),
                        true,
                        15L,
                        traceId(exchange)
                ));
    }

    @ExceptionHandler(BulkheadFullException.class)
    public ResponseEntity<ApiErrorResponse> handleBulkheadFull(BulkheadFullException ex, ServerWebExchange exchange) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .body(ApiErrorResponse.of("BULKHEAD_FULL", "Service busy. Please retry shortly.", "core-platform-service", true, 5L, traceId(exchange)));
    }

    @ExceptionHandler(TimeoutException.class)
    public ResponseEntity<ApiErrorResponse> handleTimeout(TimeoutException ex, ServerWebExchange exchange) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                .body(ApiErrorResponse.of("UPSTREAM_TIMEOUT", "Downstream service timed out.", "core-platform-service", true, null, traceId(exchange)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiErrorResponse> handleUnexpected(Exception ex, ServerWebExchange exchange) {
        log.error("Unhandled error traceId={}", traceId(exchange), ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiErrorResponse.of("INTERNAL_ERROR", "An unexpected internal error occurred.", "core-platform-service", true, null, traceId(exchange)));
    }

    private String traceId(ServerWebExchange exchange) {
        return exchange.getAttributeOrDefault(TraceIdWebFilter.TRACE_ID_ATTR, "");
    }
}
