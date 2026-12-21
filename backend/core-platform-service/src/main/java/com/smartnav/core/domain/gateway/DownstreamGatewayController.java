package com.smartnav.core.domain.gateway;

import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import com.smartnav.core.domain.profile.ProfileDtos.DataEnvelope;
import com.smartnav.core.web.error.ApiException;
import com.smartnav.core.web.filter.TraceIdWebFilter;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.bulkhead.operator.BulkheadOperator;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * Isolated gateway proxy routes to the 3 Python FastAPI microservices.
 * Protected by per-service Resilience4j CircuitBreaker + Bulkhead + TimeLimiter.
 */
@RestController
public class DownstreamGatewayController {

    private final WebClient voiceClient;
    private final WebClient visionClient;
    private final WebClient cvClient;
    private final CircuitBreakerRegistry cbRegistry;
    private final BulkheadRegistry bhRegistry;
    private final RedisCoordinator redis;
    private final AppProperties props;

    public record WsTicketRequest(@Pattern(regexp = "camera_quality|staircase") String scope) {}
    public record WsTicketResponse(String ticket, String scope, long expiresInSeconds) {}

    public DownstreamGatewayController(
            @Qualifier("voiceIntentWebClient") WebClient voiceClient,
            @Qualifier("visionReasoningWebClient") WebClient visionClient,
            @Qualifier("cvHazardWebClient") WebClient cvClient,
            CircuitBreakerRegistry cbRegistry,
            BulkheadRegistry bhRegistry,
            RedisCoordinator redis,
            AppProperties props
    ) {
        this.voiceClient = voiceClient;
        this.visionClient = visionClient;
        this.cvClient = cvClient;
        this.cbRegistry = cbRegistry;
        this.bhRegistry = bhRegistry;
        this.redis = redis;
        this.props = props;
    }

    @PostMapping("/api/v2/voice/intent")
    public Mono<ResponseEntity<byte[]>> proxyVoiceIntent(ServerWebExchange exchange) {
        return forwardRaw(voiceClient, "/v2/intent", "voiceIntentCB", 6500L, exchange);
    }

    @PostMapping("/api/v2/voice/intent/text")
    public Mono<ResponseEntity<byte[]>> proxyVoiceIntentText(ServerWebExchange exchange) {
        return forwardRaw(voiceClient, "/v2/intent/text", "voiceIntentCB", 3500L, exchange);
    }

    @PostMapping("/api/v2/vision/analyze")
    public Mono<ResponseEntity<byte[]>> proxyVisionAnalyze(ServerWebExchange exchange) {
        return forwardRaw(visionClient, "/v2/analyze", "visionReasoningCB", 7500L, exchange);
    }

    @PostMapping("/api/v2/cv/camera-quality")
    public Mono<ResponseEntity<byte[]>> proxyCameraQuality(ServerWebExchange exchange) {
        return forwardRaw(cvClient, "/v2/camera-quality", "cvHazardCB", 350L, exchange);
    }

    @PostMapping("/api/v2/cv/staircase/classify")
    public Mono<ResponseEntity<byte[]>> proxyStaircaseClassify(ServerWebExchange exchange) {
        return forwardRaw(cvClient, "/v2/staircase/classify", "cvHazardCB", 400L, exchange);
    }

    @PostMapping("/api/v2/cv/ws-ticket")
    public Mono<DataEnvelope<WsTicketResponse>> issueWsTicket(
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            @Valid @RequestBody(required = false) WsTicketRequest body
    ) {
        String scope = (body != null && body.scope() != null) ? body.scope() : "camera_quality";
        String owner = (deviceId != null && !deviceId.isBlank()) ? deviceId.trim() : "anonymous";
        long ttl = props.ws().ticketTtlSeconds();
        return redis.issueWsTicket(owner, scope, ttl)
                .map(ticket -> DataEnvelope.ok(new WsTicketResponse(ticket, scope, ttl)));
    }

    Mono<ResponseEntity<byte[]>> forwardRaw(
            WebClient client,
            String targetPath,
            String cbName,
            long timeoutMs,
            ServerWebExchange exchange
    ) {
        ServerHttpRequest req = exchange.getRequest();
        String traceId = exchange.getAttributeOrDefault(TraceIdWebFilter.TRACE_ID_ATTR, "");
        MediaType contentType = req.getHeaders().getContentType() != null
                ? req.getHeaders().getContentType()
                : MediaType.APPLICATION_JSON;

        Mono<ResponseEntity<byte[]>> call = client.post()
                .uri(targetPath)
                .contentType(contentType)
                .header(TraceIdWebFilter.REQUEST_ID_HEADER, traceId)
                .body(req.getBody(), org.springframework.core.io.buffer.DataBuffer.class)
                .exchangeToMono(resp -> resp.bodyToMono(byte[].class)
                        .defaultIfEmpty(new byte[0])
                        .map(bytes -> ResponseEntity.status(resp.statusCode())
                                .contentType(resp.headers().contentType().orElse(MediaType.APPLICATION_JSON))
                                .body(bytes)))
                .timeout(Duration.ofMillis(timeoutMs))
                .transformDeferred(BulkheadOperator.of(bhRegistry.bulkhead(cbName)))
                .transformDeferred(CircuitBreakerOperator.of(cbRegistry.circuitBreaker(cbName)));

        return call.onErrorResume(err -> {
            if (err instanceof CallNotPermittedException) {
                return Mono.error(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "CIRCUIT_OPEN",
                        "Downstream AI service is temporarily paused. SOS, Profiles, and Navigation remain online.",
                        cbName, true, 15L));
            }
            if (err instanceof BulkheadFullException) {
                return Mono.error(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "BULKHEAD_FULL",
                        "AI service is busy. Please retry.", cbName, true, 5L));
            }
            if (err instanceof TimeoutException) {
                return Mono.error(new ApiException(HttpStatus.GATEWAY_TIMEOUT, "UPSTREAM_TIMEOUT",
                        "AI service timed out.", cbName, true));
            }
            return Mono.error(new ApiException(HttpStatus.BAD_GATEWAY, "UPSTREAM_AI_ERROR",
                    "AI service is unreachable.", cbName, true));
        });
    }
}
