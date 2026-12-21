package com.smartnav.core.domain.sos;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import com.smartnav.core.domain.profile.ProfileRepository;
import com.smartnav.core.domain.sos.SosDtos.LocationDto;
import com.smartnav.core.domain.sos.SosDtos.SosEventView;
import com.smartnav.core.domain.sos.SosDtos.SosTriggerRequest;
import com.smartnav.core.web.error.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SosServiceTest {

    private SosEventRepository sosRepo;
    private ProfileRepository profileRepo;
    private RedisCoordinator redis;
    private SosDispatcherService dispatcher;
    private SosService service;

    @BeforeEach
    void setup() {
        sosRepo = mock(SosEventRepository.class);
        profileRepo = mock(ProfileRepository.class);
        when(profileRepo.findByDeviceId(anyString())).thenReturn(Mono.empty());
        redis = mock(RedisCoordinator.class);
        dispatcher = mock(SosDispatcherService.class);

        AppProperties props = new AppProperties(
                "tok", new AppProperties.Cors(""),
                new AppProperties.Downstream("", "", "", 250),
                new AppProperties.Sos(
                        "https://example.n8n.cloud/webhook/sos", "",
                        "AC123", "token", "whatsapp:+14155238886", "",
                        60, 86400, 4000, 5000, List.of(2000L, 4000L)
                ),
                new AppProperties.Ws(30),
                new AppProperties.Cache(300, 300)
        );
        service = new SosService(sosRepo, profileRepo, redis, dispatcher, props, new ObjectMapper());
    }

    @Test
    void testModeSkipsCooldownAndNeverDispatchesLiveAlert() {
        SosTriggerRequest req = new SosTriggerRequest(
                "sos_test_1", "safe_test", null, "en", true,
                new LocationDto(17.385, 78.486, 12.0, Instant.now()),
                "Doc", "+919876543210", null
        );
        when(redis.getIdempotencyRecord("sos_test_1")).thenReturn(Mono.empty());
        when(sosRepo.findByEventId("sos_test_1")).thenReturn(Mono.empty());
        when(sosRepo.insertEvent(anyString(), anyString(), any(), any(), anyString(), anyString(),
                anyString(), any(), anyString(), anyBoolean(), anyString(), any(), any(), any(), any(), any()))
                .thenReturn(Mono.just(sampleEvent("sos_test_1", "TEST_SIMULATED", true)));
        when(redis.putIdempotencyRecord(anyString(), anyString(), anyLong())).thenReturn(Mono.empty());

        StepVerifier.create(service.triggerSos("dev-1", null, "127.0.0.1", req))
                .assertNext(ack -> {
                    assertEquals("TEST_SIMULATED", ack.status());
                    assertTrue(ack.testMode());
                    assertTrue(ack.hasLocation());
                    assertEquals("112", ack.emergencyHelpline());
                })
                .verifyComplete();

        verify(redis, never()).acquireSosCooldown(anyString(), anyString(), anyLong());
        verify(dispatcher, never()).enqueueAsync(any());
    }

    @Test
    void liveSosReturnsFastAckAndEnqueuesAsyncDispatch() {
        SosTriggerRequest req = new SosTriggerRequest(
                "sos_live_1", "voice", "help me", "en", false,
                null, "Mom", "+91 98765 43210", null
        );
        when(redis.getIdempotencyRecord("sos_live_1")).thenReturn(Mono.empty());
        when(sosRepo.findByEventId("sos_live_1")).thenReturn(Mono.empty());
        when(redis.acquireSosCooldown("+919876543210", "sos_live_1", 60))
                .thenReturn(Mono.just(new RedisCoordinator.CooldownResult(true, 0)));
        when(sosRepo.insertEvent(anyString(), anyString(), any(), any(), anyString(), anyString(),
                anyString(), any(), anyString(), anyBoolean(), anyString(), any(), any(), any(), any(), any()))
                .thenReturn(Mono.just(sampleEvent("sos_live_1", "PENDING_DISPATCH", false)));
        when(redis.putIdempotencyRecord(anyString(), anyString(), anyLong())).thenReturn(Mono.empty());

        StepVerifier.create(service.triggerSos("dev-1", null, "127.0.0.1", req))
                .assertNext(ack -> {
                    assertEquals("PENDING_DISPATCH", ack.status());
                    assertFalse(ack.testMode());
                    assertFalse(ack.duplicateSuppressed());
                    assertEquals("n8n_webhook", ack.dispatchPlan().primary());
                    assertEquals("twilio_whatsapp", ack.dispatchPlan().fallback());
                })
                .verifyComplete();

        verify(dispatcher).enqueueAsync(any());
    }

    @Test
    void blocksDuplicateRecipientWithinCooldownWindowWith429() {
        SosTriggerRequest req = new SosTriggerRequest(
                "sos_live_2", "manual", null, "en", false,
                null, "Mom", "+919876543210", null
        );
        when(redis.getIdempotencyRecord("sos_live_2")).thenReturn(Mono.empty());
        when(sosRepo.findByEventId("sos_live_2")).thenReturn(Mono.empty());
        when(redis.acquireSosCooldown("+919876543210", "sos_live_2", 60))
                .thenReturn(Mono.just(new RedisCoordinator.CooldownResult(false, 42)));

        StepVerifier.create(service.triggerSos("dev-1", null, "127.0.0.1", req))
                .expectErrorSatisfies(err -> {
                    ApiException api = (ApiException) err;
                    assertEquals(HttpStatus.TOO_MANY_REQUESTS, api.getStatus());
                    assertEquals("SOS_COOLDOWN_ACTIVE", api.getCode());
                    assertEquals(42L, api.getRetryAfterSeconds());
                })
                .verify();

        verify(dispatcher, never()).enqueueAsync(any());
    }

    @Test
    void rejectsEventIdReuseWithDifferentPayloadHash409() {
        SosTriggerRequest req = new SosTriggerRequest(
                "sos_dup_1", "manual", null, "en", false,
                null, "Mom", "+919876543210", null
        );
        when(redis.getIdempotencyRecord("sos_dup_1"))
                .thenReturn(Mono.just("{\"payloadSha256\":\"0000000000000000000000000000000000000000000000000000000000000000\",\"status\":\"ACCEPTED_BY_N8N\"}"));

        StepVerifier.create(service.triggerSos("dev-1", null, "127.0.0.1", req))
                .expectErrorSatisfies(err -> {
                    ApiException api = (ApiException) err;
                    assertEquals(HttpStatus.CONFLICT, api.getStatus());
                    assertEquals("DUPLICATE_EVENT", api.getCode());
                })
                .verify();
    }

    private SosEventView sampleEvent(String eventId, String status, boolean testMode) {
        return new SosEventView(
                UUID.randomUUID(), eventId, "hash", null, null, "Mom", "+919876543210",
                "manual", null, "en", testMode, status, "none", false, null, null,
                null, null, null, null, null, (short) 0, null, null, OffsetDateTime.now()
        );
    }
}
