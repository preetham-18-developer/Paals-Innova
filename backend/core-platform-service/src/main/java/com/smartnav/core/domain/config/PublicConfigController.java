package com.smartnav.core.domain.config;

import com.smartnav.core.config.AppProperties;
import com.smartnav.core.domain.profile.ProfileDtos.DataEnvelope;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Exposes strictly non-secret public runtime configuration.
 * Never returns n8n webhook URLs, Twilio credentials, or internal service URLs.
 */
@RestController
public class PublicConfigController {

    private final AppProperties props;

    public record ModuleEntry(String id, String route, boolean enabled) {}
    public record SosPublicConfig(int countdownSeconds, long cooldownSeconds, List<String> channelsConfigured) {}
    public record WsPublicConfig(String cameraQuality, String staircaseHazard) {}
    public record PublicConfigPayload(
            List<String> supportedLanguages,
            List<ModuleEntry> modules,
            SosPublicConfig sos,
            WsPublicConfig wsEndpoints
    ) {}

    public PublicConfigController(AppProperties props) {
        this.props = props;
    }

    @GetMapping("/api/v2/config")
    public Mono<ResponseEntity<DataEnvelope<PublicConfigPayload>>> getPublicConfig() {
        List<String> channels = new ArrayList<>();
        if (props.sos().isN8nConfigured()) channels.add("n8n");
        if (props.sos().isTwilioConfigured()) channels.add("twilio_whatsapp");

        PublicConfigPayload payload = new PublicConfigPayload(
                List.of("en", "te", "hi"),
                List.of(
                        new ModuleEntry("pathguide", "/navigate", true),
                        new ModuleEntry("night_vision", "/navigate?mode=ON", true),
                        new ModuleEntry("object_detection", "/objects", true),
                        new ModuleEntry("vision_aid", "/vision", true),
                        new ModuleEntry("queue_detector", "/queue", true),
                        new ModuleEntry("optima_vision", "/camera-check", true),
                        new ModuleEntry("staircase", "/staircase", true)
                ),
                new SosPublicConfig(5, props.sos().cooldownSeconds(), channels),
                new WsPublicConfig("/ws/v2/cv/camera-quality", "/ws/v2/cv/staircase")
        );

        return Mono.just(ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(300)).cachePublic())
                .body(DataEnvelope.ok(payload)));
    }
}
