package com.smartnav.core.domain.config;

import com.smartnav.core.config.AppProperties;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PublicConfigControllerTest {

    @Test
    void returnsPublicConfigWithoutExposingSecretsOrWebhookUrls() {
        AppProperties props = new AppProperties(
                "super-secret-internal-token",
                new AppProperties.Cors("http://localhost:5173"),
                new AppProperties.Downstream("http://voice:8001", "http://vision:8002", "http://cv:8003", 250),
                new AppProperties.Sos(
                        "https://example.n8n.cloud/webhook/secret",
                        "https://example.n8n.cloud/webhook-test/secret",
                        "AC123", "secret-token", "whatsapp:+14155238886", "",
                        60, 86400, 4000, 5000, List.of(2000L, 4000L, 8000L)
                ),
                new AppProperties.Ws(30),
                new AppProperties.Cache(300, 300)
        );

        PublicConfigController controller = new PublicConfigController(props);

        StepVerifier.create(controller.getPublicConfig())
                .assertNext(resp -> {
                    assertEquals(200, resp.getStatusCode().value());
                    assertTrue(resp.getHeaders().getCacheControl().contains("max-age=300"));
                    var data = resp.getBody().data();
                    assertEquals(List.of("en", "te", "hi"), data.supportedLanguages());
                    assertTrue(data.modules().stream().anyMatch(m -> "staircase".equals(m.id())));
                    assertEquals(List.of("n8n", "twilio_whatsapp"), data.sos().channelsConfigured());
                    String serialized = data.toString();
                    assertFalse(serialized.contains("example.n8n.cloud"));
                    assertFalse(serialized.contains("secret-token"));
                    assertFalse(serialized.contains("AC123"));
                })
                .verifyComplete();
    }
}
