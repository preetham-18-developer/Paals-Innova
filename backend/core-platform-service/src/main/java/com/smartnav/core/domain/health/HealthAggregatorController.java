package com.smartnav.core.domain.health;

import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import com.smartnav.core.domain.profile.ProfileDtos.DataEnvelope;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Unified health aggregator. Core platform stays UP even if all 3 Python AI services
 * are offline or degraded (fault-isolation invariant).
 */
@RestController
public class HealthAggregatorController {

    private final DatabaseClient db;
    private final RedisCoordinator redis;
    private final WebClient probeClient;
    private final AppProperties props;
    private final CircuitBreakerRegistry cbRegistry;

    public record ServiceHealth(String status, String circuitState, Long latencyMs) {}
    public record AggregateHealth(
            String core,
            String postgres,
            String redis,
            Map<String, ServiceHealth> services
    ) {}

    public HealthAggregatorController(
            DatabaseClient db,
            RedisCoordinator redis,
            @Qualifier("healthProbeWebClient") WebClient probeClient,
            AppProperties props,
            CircuitBreakerRegistry cbRegistry
    ) {
        this.db = db;
        this.redis = redis;
        this.probeClient = probeClient;
        this.props = props;
        this.cbRegistry = cbRegistry;
    }

    @GetMapping({"/api/health", "/api/v2/health/aggregate"})
    public Mono<DataEnvelope<AggregateHealth>> aggregateHealth() {
        Mono<String> pgStatus = db.sql("SELECT 1")
                .fetch()
                .first()
                .map(ignored -> "UP")
                .timeout(Duration.ofMillis(200))
                .onErrorReturn("DOWN");

        Mono<String> redisStatus = redis.ping()
                .map(ok -> ok ? "UP" : "DOWN")
                .onErrorReturn("DOWN");

        Mono<ServiceHealth> voiceHealth = probeService(props.downstream().voiceIntentUrl(), "voiceIntentCB");
        Mono<ServiceHealth> visionHealth = probeService(props.downstream().visionReasoningUrl(), "visionReasoningCB");
        Mono<ServiceHealth> cvHealth = probeService(props.downstream().cvHazardUrl(), "cvHazardCB");

        return Mono.zip(pgStatus, redisStatus, voiceHealth, visionHealth, cvHealth)
                .map(tuple -> {
                    Map<String, ServiceHealth> services = new LinkedHashMap<>();
                    services.put("voice-intent-service", tuple.getT3());
                    services.put("vision-reasoning-service", tuple.getT4());
                    services.put("cv-hazard-service", tuple.getT5());
                    return DataEnvelope.ok(new AggregateHealth("UP", tuple.getT1(), tuple.getT2(), services));
                });
    }

    private Mono<ServiceHealth> probeService(String baseUrl, String cbName) {
        String cbState = cbRegistry.circuitBreaker(cbName).getState().name();
        if (baseUrl == null || baseUrl.isBlank()) {
            return Mono.just(new ServiceHealth("UNCONFIGURED", cbState, null));
        }
        long startNs = System.nanoTime();
        long timeoutMs = Math.max(100L, props.downstream().healthProbeTimeoutMs());
        return probeClient.get()
                .uri(baseUrl + "/health")
                .retrieve()
                .toBodilessEntity()
                .map(resp -> {
                    long ms = (System.nanoTime() - startNs) / 1_000_000L;
                    String status = resp.getStatusCode().is2xxSuccessful() ? "UP" : "DEGRADED";
                    return new ServiceHealth(status, cbState, ms);
                })
                .timeout(Duration.ofMillis(timeoutMs))
                .onErrorReturn(new ServiceHealth("DEGRADED", cbState, null));
    }
}
