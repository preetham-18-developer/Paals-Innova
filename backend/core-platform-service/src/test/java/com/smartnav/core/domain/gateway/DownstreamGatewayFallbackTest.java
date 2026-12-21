package com.smartnav.core.domain.gateway;

import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import com.smartnav.core.web.error.ApiException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.test.StepVerifier;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class DownstreamGatewayFallbackTest {

    @Test
    void openCircuitBreakerFailsFastWith503CircuitOpen() {
        CircuitBreakerRegistry cbRegistry = CircuitBreakerRegistry.ofDefaults();
        BulkheadRegistry bhRegistry = BulkheadRegistry.ofDefaults();
        cbRegistry.circuitBreaker("voiceIntentCB").transitionToOpenState();

        AppProperties props = new AppProperties(
                "tok", new AppProperties.Cors(""),
                new AppProperties.Downstream("http://voice:8001", "http://vision:8002", "http://cv:8003", 250),
                new AppProperties.Sos("", "", "", "", "", "", 60, 86400, 4000, 5000, List.of()),
                new AppProperties.Ws(30),
                new AppProperties.Cache(300, 300)
        );

        DownstreamGatewayController controller = new DownstreamGatewayController(
                WebClient.create("http://127.0.0.1:1"),
                WebClient.create("http://127.0.0.1:1"),
                WebClient.create("http://127.0.0.1:1"),
                cbRegistry,
                bhRegistry,
                mock(RedisCoordinator.class),
                props
        );

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/v2/voice/intent").body("{\"transcript\":\"hi\"}")
        );

        StepVerifier.create(controller.proxyVoiceIntent(exchange))
                .expectErrorSatisfies(err -> {
                    ApiException api = (ApiException) err;
                    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, api.getStatus());
                    assertEquals("CIRCUIT_OPEN", api.getCode());
                    assertEquals(15L, api.getRetryAfterSeconds());
                })
                .verify();
    }
}
