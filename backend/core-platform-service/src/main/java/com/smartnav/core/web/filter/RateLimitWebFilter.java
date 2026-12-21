package com.smartnav.core.web.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.web.error.ApiErrorResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;

/**
 * Per-route-group sliding-window rate limiter backed by Redis Lua script.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RateLimitWebFilter implements WebFilter {

    private final RedisCoordinator redisCoordinator;
    private final ObjectMapper objectMapper;

    public RateLimitWebFilter(RedisCoordinator redisCoordinator, ObjectMapper objectMapper) {
        this.redisCoordinator = redisCoordinator;
        this.objectMapper = objectMapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getRequest().getMethod() == HttpMethod.OPTIONS) {
            return chain.filter(exchange);
        }

        String path = exchange.getRequest().getPath().value();
        Rule rule = resolveRule(path);
        if (rule == null) {
            return chain.filter(exchange);
        }

        String subject = resolveSubject(exchange, rule.preferDeviceId());
        return redisCoordinator.checkRateLimit(rule.group(), subject, rule.maxRequests(), rule.windowSeconds())
                .flatMap(result -> {
                    if (result.allowed()) {
                        return chain.filter(exchange);
                    }
                    return writeRateLimitResponse(exchange, result.retryAfterSeconds());
                });
    }

    private Rule resolveRule(String path) {
        if (path.startsWith("/actuator/") || path.equals("/api/health") || path.equals("/api/v2/sos/webhooks/twilio-status")) {
            return null;
        }
        if (path.startsWith("/api/v2/sos")) {
            return new Rule("sos", 10, 60, false);
        }
        if (path.startsWith("/api/v2/voice")) {
            return new Rule("voice_intent", 30, 60, false);
        }
        if (path.startsWith("/api/v2/vision")) {
            return new Rule("vision", 25, 60, false);
        }
        if (path.startsWith("/api/v2/cv")) {
            return new Rule("cv_rest", 60, 60, false);
        }
        if (path.startsWith("/api/v2/profile") || path.startsWith("/api/v2/contacts")) {
            return new Rule("profile", 60, 60, true);
        }
        if (path.startsWith("/api/v2/config") || path.startsWith("/api/v2/health")) {
            return new Rule("config", 60, 60, false);
        }
        return null;
    }

    private String resolveSubject(ServerWebExchange exchange, boolean preferDeviceId) {
        if (preferDeviceId) {
            String deviceId = exchange.getRequest().getHeaders().getFirst("X-Device-Id");
            if (deviceId != null && !deviceId.isBlank() && deviceId.length() <= 128) {
                return deviceId.trim();
            }
        }
        String fwd = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
        if (fwd != null && !fwd.isBlank()) {
            return fwd.split(",")[0].trim();
        }
        String realIp = exchange.getRequest().getHeaders().getFirst("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        InetSocketAddress addr = exchange.getRequest().getRemoteAddress();
        return addr != null ? addr.getAddress().getHostAddress() : "local";
    }

    private Mono<Void> writeRateLimitResponse(ServerWebExchange exchange, long retryAfterSeconds) {
        exchange.getResponse().setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        exchange.getResponse().getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));

        String traceId = exchange.getAttributeOrDefault(TraceIdWebFilter.TRACE_ID_ATTR, "");
        ApiErrorResponse body = ApiErrorResponse.of(
                "RATE_LIMITED",
                "Too many requests. Please retry in " + retryAfterSeconds + " seconds.",
                "core-platform-service",
                true,
                retryAfterSeconds,
                traceId
        );

        byte[] bytes;
        try {
            bytes = objectMapper.writeValueAsBytes(body);
        } catch (Exception e) {
            bytes = "{\"success\":false,\"error\":{\"code\":\"RATE_LIMITED\"}}".getBytes();
        }
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(bytes);
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }

    private record Rule(String group, int maxRequests, long windowSeconds, boolean preferDeviceId) {}
}
