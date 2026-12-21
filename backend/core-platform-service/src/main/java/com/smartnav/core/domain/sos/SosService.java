package com.smartnav.core.domain.sos;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartnav.core.common.PhoneValidator;
import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import com.smartnav.core.domain.profile.ProfileDtos.ContactView;
import com.smartnav.core.domain.profile.ProfileRepository;
import com.smartnav.core.domain.sos.SosDispatcherService.DispatchTask;
import com.smartnav.core.domain.sos.SosDtos.DispatchPlan;
import com.smartnav.core.domain.sos.SosDtos.SosAckResponse;
import com.smartnav.core.domain.sos.SosDtos.SosEventView;
import com.smartnav.core.domain.sos.SosDtos.SosTriggerRequest;
import com.smartnav.core.web.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Coordinates fast <=150ms SOS acknowledgement:
 * - Idempotency check via Redis fast-path + Postgres UNIQUE(event_id)
 * - 60s atomic Redis cooldown per recipient (live mode only)
 * - Persists PENDING_DISPATCH row and triggers async n8n -> Twilio dispatch
 */
@Service
public class SosService {

    private static final String SVC = "core-platform-service";

    private final SosEventRepository sosRepo;
    private final ProfileRepository profileRepo;
    private final RedisCoordinator redis;
    private final SosDispatcherService dispatcher;
    private final AppProperties props;
    private final ObjectMapper objectMapper;

    private record ResolvedRecipient(UUID profileId, UUID contactId, String name, String phoneE164) {}

    public SosService(
            SosEventRepository sosRepo,
            ProfileRepository profileRepo,
            RedisCoordinator redis,
            SosDispatcherService dispatcher,
            AppProperties props,
            ObjectMapper objectMapper
    ) {
        this.sosRepo = sosRepo;
        this.profileRepo = profileRepo;
        this.redis = redis;
        this.dispatcher = dispatcher;
        this.props = props;
        this.objectMapper = objectMapper;
    }

    public Mono<SosAckResponse> triggerSos(String deviceId, String idempotencyHeader, String clientIp, SosTriggerRequest req) {
        boolean testMode = Boolean.TRUE.equals(req.testMode()) || "safe_test".equals(req.triggerMethod());
        if (!testMode && !props.sos().isN8nConfigured() && !props.sos().isTwilioConfigured()) {
            return Mono.error(new ApiException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "SERVICE_UNAVAILABLE",
                    "Live SOS providers (n8n/Twilio) are not configured. Dial 112 for emergencies or use testMode=true.",
                    SVC, false));
        }

        String eventId = resolveEventId(req.eventId(), idempotencyHeader);
        String lang = req.language() != null ? req.language() : "en";
        boolean hasLoc = req.location() != null && req.location().hasValidPair();
        String mapsUrl = hasLoc
                ? String.format(Locale.ROOT, "https://maps.google.com/?q=%.6f,%.6f",
                        req.location().latitude(), req.location().longitude())
                : null;
        String payloadHash = computeSha256(eventId + "|" + req.triggerMethod() + "|" + testMode + "|" + req.phoneNumber() + "|" + mapsUrl);

        return checkIdempotency(eventId, payloadHash, testMode, hasLoc, mapsUrl)
                .switchIfEmpty(Mono.defer(() -> resolveRecipient(deviceId, req)
                        .flatMap(recipient -> proceedWithNewEvent(eventId, payloadHash, lang, testMode, hasLoc, mapsUrl, clientIp, req, recipient))));
    }

    public Mono<SosEventView> getEvent(String eventId) {
        return sosRepo.findByEventId(eventId)
                .switchIfEmpty(Mono.error(new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "SOS event not found.", SVC, false)));
    }

    public Mono<List<SosEventView>> listRecentEvents(String deviceId, int limit) {
        return profileRepo.findByDeviceId(deviceId)
                .flatMap(p -> sosRepo.findRecentByProfileId(p.profileId(), limit).collectList())
                .defaultIfEmpty(List.of());
    }

    public Mono<Void> handleTwilioStatusCallback(String messageSid, String messageStatus) {
        if (messageSid == null || messageSid.isBlank()) {
            return Mono.empty();
        }
        return sosRepo.updateFromTwilioCallback(messageSid.trim(), messageStatus).then();
    }

    private Mono<SosAckResponse> checkIdempotency(String eventId, String payloadHash, boolean testMode, boolean hasLoc, String mapsUrl) {
        return redis.getIdempotencyRecord(eventId)
                .flatMap(json -> {
                    try {
                        JsonNode node = objectMapper.readTree(json);
                        String storedHash = node.path("payloadSha256").asText("");
                        String storedStatus = node.path("status").asText("ACCEPTED_FOR_DISPATCH");
                        if (!storedHash.equals(payloadHash)) {
                            return Mono.<SosAckResponse>error(new ApiException(
                                    HttpStatus.CONFLICT, "DUPLICATE_EVENT",
                                    "eventId already used with a different SOS payload.", SVC, false));
                        }
                        return Mono.just(buildAck(eventId, storedStatus, testMode, true, hasLoc, mapsUrl));
                    } catch (Exception e) {
                        return Mono.empty();
                    }
                })
                .switchIfEmpty(Mono.defer(() -> sosRepo.findByEventId(eventId)
                        .flatMap(existing -> {
                            if (!existing.payloadSha256().trim().equals(payloadHash)) {
                                return Mono.error(new ApiException(
                                        HttpStatus.CONFLICT, "DUPLICATE_EVENT",
                                        "eventId already used with a different SOS payload.", SVC, false));
                            }
                            return Mono.just(buildAck(eventId, existing.status(), existing.testMode(), true,
                                    existing.latitude() != null && existing.longitude() != null, mapsUrl));
                        })));
    }

    private Mono<SosAckResponse> proceedWithNewEvent(
            String eventId,
            String payloadHash,
            String lang,
            boolean testMode,
            boolean hasLoc,
            String mapsUrl,
            String clientIp,
            SosTriggerRequest req,
            ResolvedRecipient recipient
    ) {
        Mono<Void> cooldownGate = testMode
                ? Mono.empty()
                : redis.acquireSosCooldown(recipient.phoneE164(), eventId, props.sos().cooldownSeconds())
                        .flatMap(cd -> cd.acquired()
                                ? Mono.empty()
                                : Mono.error(new ApiException(
                                        HttpStatus.TOO_MANY_REQUESTS,
                                        "SOS_COOLDOWN_ACTIVE",
                                        "Emergency SOS was already sent to this contact. Retry after " + cd.retryAfterSeconds() + " seconds.",
                                        SVC, true, cd.retryAfterSeconds())));

        OffsetDateTime capturedAt = (hasLoc && req.location().capturedAt() != null)
                ? req.location().capturedAt().atOffset(ZoneOffset.UTC)
                : null;
        String initialStatus = testMode ? "TEST_SIMULATED" : "PENDING_DISPATCH";

        return cooldownGate.then(sosRepo.insertEvent(
                        eventId,
                        payloadHash,
                        recipient.profileId(),
                        recipient.contactId(),
                        recipient.name(),
                        recipient.phoneE164(),
                        req.triggerMethod(),
                        req.triggerPhrase(),
                        lang,
                        testMode,
                        initialStatus,
                        hasLoc ? req.location().latitude() : null,
                        hasLoc ? req.location().longitude() : null,
                        hasLoc ? req.location().accuracyMeters() : null,
                        capturedAt,
                        clientIp))
                .flatMap(saved -> cacheIdempotency(eventId, payloadHash, initialStatus)
                        .then(Mono.fromRunnable(() -> {
                            if (!testMode) {
                                dispatcher.enqueueAsync(new DispatchTask(
                                        eventId,
                                        recipient.name(),
                                        recipient.phoneE164(),
                                        req.triggerMethod(),
                                        req.triggerPhrase(),
                                        lang,
                                        false,
                                        mapsUrl,
                                        hasLoc ? req.location().latitude() : null,
                                        hasLoc ? req.location().longitude() : null,
                                        hasLoc ? req.location().accuracyMeters() : null
                                ));
                            }
                        }))
                        .thenReturn(buildAck(eventId, initialStatus, testMode, false, hasLoc, mapsUrl)))
                .onErrorResume(err -> {
                    if (!testMode && !(err instanceof ApiException)) {
                        return redis.releaseSosCooldown(recipient.phoneE164()).then(Mono.error(err));
                    }
                    return Mono.error(err);
                });
    }

    private Mono<ResolvedRecipient> resolveRecipient(String deviceId, SosTriggerRequest req) {
        if (req.phoneNumber() != null && !req.phoneNumber().isBlank()) {
            String normalized = PhoneValidator.normalizeAndValidate(req.phoneNumber(), "phoneNumber");
            String name = (req.contactName() != null && !req.contactName().isBlank())
                    ? req.contactName().trim() : "Emergency Contact";
            Mono<UUID> profileIdMono = (deviceId != null && !deviceId.isBlank())
                    ? profileRepo.findByDeviceId(deviceId.trim()).map(p -> p.profileId())
                    : Mono.empty();
            return profileIdMono
                    .map(pid -> new ResolvedRecipient(pid, null, name, normalized))
                    .defaultIfEmpty(new ResolvedRecipient(null, null, name, normalized));
        }

        if (deviceId == null || deviceId.isBlank()) {
            return Mono.error(new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "Provide phoneNumber or X-Device-Id with saved emergency contacts.", SVC, false));
        }

        return profileRepo.findByDeviceId(deviceId.trim())
                .switchIfEmpty(Mono.error(new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                        "No profile found for device. Save an emergency contact first.", SVC, false)))
                .flatMap(profile -> profileRepo.findActiveContactsByProfileId(profile.profileId())
                        .collectList()
                        .flatMap(contacts -> {
                            if (contacts.isEmpty()) {
                                return Mono.error(new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                                        "No active emergency contacts saved.", SVC, false));
                            }
                            ContactView chosen = pickContact(contacts, req.contactIds());
                            return Mono.just(new ResolvedRecipient(
                                    profile.profileId(), chosen.contactId(), chosen.contactName(), chosen.phoneE164()));
                        }));
    }

    private ContactView pickContact(List<ContactView> contacts, List<UUID> requestedIds) {
        if (requestedIds != null && !requestedIds.isEmpty()) {
            for (ContactView c : contacts) {
                if (requestedIds.contains(c.contactId())) {
                    return c;
                }
            }
        }
        return contacts.get(0);
    }

    private SosAckResponse buildAck(String eventId, String status, boolean testMode, boolean dup, boolean hasLoc, String mapsUrl) {
        DispatchPlan plan = new DispatchPlan(
                props.sos().isN8nConfigured() ? "n8n_webhook" : (props.sos().isTwilioConfigured() ? "twilio_whatsapp" : "none"),
                props.sos().isN8nConfigured() && props.sos().isTwilioConfigured() ? "twilio_whatsapp" : "none"
        );
        return new SosAckResponse(eventId, status, testMode, dup, hasLoc, mapsUrl, plan, "112", Instant.now());
    }

    private Mono<Void> cacheIdempotency(String eventId, String payloadHash, String status) {
        String json = "{\"payloadSha256\":\"" + payloadHash + "\",\"status\":\"" + status + "\"}";
        return redis.putIdempotencyRecord(eventId, json, props.sos().idempotencyTtlSeconds());
    }

    private static String resolveEventId(String bodyId, String headerId) {
        String chosen = (bodyId != null && !bodyId.isBlank()) ? bodyId.trim()
                : (headerId != null && !headerId.isBlank() ? headerId.trim() : null);
        return chosen != null ? chosen : "sos_" + UUID.randomUUID();
    }

    static String computeSha256(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
