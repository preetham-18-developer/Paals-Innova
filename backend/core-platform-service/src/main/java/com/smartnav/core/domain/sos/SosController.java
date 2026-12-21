package com.smartnav.core.domain.sos;

import com.smartnav.core.domain.profile.ProfileDtos.DataEnvelope;
import com.smartnav.core.domain.sos.SosDtos.SosAckResponse;
import com.smartnav.core.domain.sos.SosDtos.SosEventView;
import com.smartnav.core.domain.sos.SosDtos.SosTriggerRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.List;

@RestController
public class SosController {

    private final SosService sosService;

    public SosController(SosService sosService) {
        this.sosService = sosService;
    }

    @PostMapping({"/api/v2/sos", "/api/v2/sos/trigger"})
    public Mono<ResponseEntity<DataEnvelope<SosAckResponse>>> triggerSos(
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody SosTriggerRequest request,
            ServerHttpRequest httpRequest
    ) {
        String clientIp = extractClientIp(httpRequest);
        return sosService.triggerSos(deviceId, idempotencyKey, clientIp, request)
                .map(ack -> {
                    HttpStatus status = (ack.testMode() || ack.duplicateSuppressed())
                            ? HttpStatus.OK
                            : HttpStatus.ACCEPTED;
                    return ResponseEntity.status(status).body(DataEnvelope.ok(ack));
                });
    }

    @GetMapping("/api/v2/sos/events/{eventId}")
    public Mono<DataEnvelope<SosEventView>> getEvent(@PathVariable String eventId) {
        return sosService.getEvent(eventId).map(DataEnvelope::ok);
    }

    @GetMapping("/api/v2/sos/events")
    public Mono<DataEnvelope<List<SosEventView>>> listEvents(
            @RequestHeader(value = "X-Device-Id", required = false) String deviceId,
            @RequestParam(defaultValue = "20") int limit
    ) {
        return sosService.listRecentEvents(deviceId, limit).map(DataEnvelope::ok);
    }

    @PostMapping(value = "/api/v2/sos/webhooks/twilio-status", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public Mono<ResponseEntity<Void>> twilioStatusCallback(ServerWebExchange exchange) {
        return exchange.getFormData()
                .flatMap((MultiValueMap<String, String> form) ->
                        sosService.handleTwilioStatusCallback(form.getFirst("MessageSid"), form.getFirst("MessageStatus")))
                .thenReturn(ResponseEntity.ok().build());
    }

    private String extractClientIp(ServerHttpRequest req) {
        String fwd = req.getHeaders().getFirst("X-Forwarded-For");
        if (fwd != null && !fwd.isBlank()) {
            return fwd.split(",")[0].trim();
        }
        InetSocketAddress remote = req.getRemoteAddress();
        return remote != null ? remote.getAddress().getHostAddress() : null;
    }
}
