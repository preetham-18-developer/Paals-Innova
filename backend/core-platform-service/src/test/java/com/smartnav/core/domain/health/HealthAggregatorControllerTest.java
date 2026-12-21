package com.smartnav.core.domain.health;

import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.RowsFetchSpec;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HealthAggregatorControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void coreStaysUpWhenAllPythonServicesAreDown() {
        DatabaseClient db = mock(DatabaseClient.class);
        DatabaseClient.GenericExecuteSpec spec = mock(DatabaseClient.GenericExecuteSpec.class);
        RowsFetchSpec<Map<String, Object>> fetchSpec = mock(RowsFetchSpec.class);
        when(db.sql(anyString())).thenReturn(spec);
        when(spec.fetch()).thenReturn(fetchSpec);
        when(fetchSpec.first()).thenReturn(Mono.just(Map.of("?column?", 1)));

        RedisCoordinator redis = mock(RedisCoordinator.class);
        when(redis.ping()).thenReturn(Mono.just(true));

        WebClient failingProbe = WebClient.builder()
                .exchangeFunction(req -> Mono.just(ClientResponse.create(HttpStatus.BAD_GATEWAY).build()))
                .build();

        AppProperties props = new AppProperties(
                "tok", new AppProperties.Cors(""),
                new AppProperties.Downstream("http://voice:8001", "http://vision:8002", "http://cv:8003", 200),
                new AppProperties.Sos("", "", "", "", "", "", 60, 86400, 4000, 5000, List.of()),
                new AppProperties.Ws(30),
                new AppProperties.Cache(300, 300)
        );

        HealthAggregatorController controller = new HealthAggregatorController(
                db, redis, failingProbe, props, CircuitBreakerRegistry.ofDefaults());

        StepVerifier.create(controller.aggregateHealth())
                .assertNext(env -> {
                    assertEquals("UP", env.data().core());
                    assertEquals("UP", env.data().postgres());
                    assertEquals("UP", env.data().redis());
                    assertEquals("DEGRADED", env.data().services().get("voice-intent-service").status());
                    assertEquals("DEGRADED", env.data().services().get("vision-reasoning-service").status());
                    assertEquals("DEGRADED", env.data().services().get("cv-hazard-service").status());
                })
                .verifyComplete();
    }
}
