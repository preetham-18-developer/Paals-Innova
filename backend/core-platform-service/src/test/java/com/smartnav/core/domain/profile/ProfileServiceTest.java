package com.smartnav.core.domain.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import com.smartnav.core.domain.profile.ProfileDtos.ProfileView;
import com.smartnav.core.domain.profile.ProfileDtos.UpsertProfileRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProfileServiceTest {

    private ProfileRepository repository;
    private RedisCoordinator redis;
    private ObjectMapper mapper;
    private ProfileService service;

    @BeforeEach
    void setup() {
        repository = mock(ProfileRepository.class);
        redis = mock(RedisCoordinator.class);
        mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        AppProperties props = new AppProperties(
                "tok", new AppProperties.Cors(""),
                new AppProperties.Downstream("", "", "", 250),
                new AppProperties.Sos("", "", "", "", "", "", 60, 86400, 4000, 5000, List.of()),
                new AppProperties.Ws(30),
                new AppProperties.Cache(300, 300)
        );
        service = new ProfileService(repository, redis, mapper, props);
    }

    @Test
    void returnsCachedProfileWithoutHittingPostgres() throws Exception {
        ProfileView cached = new ProfileView(
                UUID.randomUUID(), "dev-1", "Prem", "+919876543210", "en",
                true, false, new BigDecimal("1.00"), false, true, (short) 1,
                OffsetDateTime.now(), List.of()
        );
        when(redis.getCachedProfile("dev-1")).thenReturn(Mono.just(mapper.writeValueAsString(cached)));

        StepVerifier.create(service.getProfile("dev-1"))
                .assertNext(p -> assertEquals("Prem", p.displayName()))
                .verifyComplete();

        verify(repository, never()).findByDeviceId(anyString());
    }

    @Test
    void upsertEvictsCacheAndReloadsWithContacts() {
        UUID pid = UUID.randomUUID();
        ProfileView saved = new ProfileView(
                pid, "dev-2", "Anu", "+919876500000", "te",
                true, true, new BigDecimal("1.10"), false, true, (short) 1,
                OffsetDateTime.now(), List.of()
        );
        when(repository.upsertProfile(anyString(), anyString(), any(), anyString(), anyBoolean(), anyBoolean(), any(), anyBoolean(), anyBoolean()))
                .thenReturn(Mono.just(saved));
        when(redis.evictProfile("dev-2")).thenReturn(Mono.empty());
        when(repository.findByDeviceId("dev-2")).thenReturn(Mono.just(saved));
        when(repository.findActiveContactsByProfileId(pid)).thenReturn(Flux.empty());
        when(redis.cacheProfile(anyString(), anyString(), anyLong())).thenReturn(Mono.empty());

        UpsertProfileRequest req = new UpsertProfileRequest("Anu", "+91 98765 00000", "te", true, true, new BigDecimal("1.10"), false, true);

        StepVerifier.create(service.upsertProfile("dev-2", req))
                .assertNext(p -> {
                    assertEquals("Anu", p.displayName());
                    assertEquals("+919876500000", p.phoneNumber());
                    assertEquals("te", p.preferredLanguage());
                })
                .verifyComplete();

        verify(redis).evictProfile("dev-2");
        verify(redis).cacheProfile(anyString(), anyString(), anyLong());
    }
}
