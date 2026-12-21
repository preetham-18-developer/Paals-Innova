package com.smartnav.core.domain.profile;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.smartnav.core.common.PhoneValidator;
import com.smartnav.core.common.RedisCoordinator;
import com.smartnav.core.config.AppProperties;
import com.smartnav.core.domain.profile.ProfileDtos.ContactRequest;
import com.smartnav.core.domain.profile.ProfileDtos.ContactView;
import com.smartnav.core.domain.profile.ProfileDtos.PatchPreferencesRequest;
import com.smartnav.core.domain.profile.ProfileDtos.ProfileView;
import com.smartnav.core.domain.profile.ProfileDtos.UpsertProfileRequest;
import com.smartnav.core.web.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Service
public class ProfileService {

    private static final String SVC = "core-platform-service";

    private final ProfileRepository repository;
    private final RedisCoordinator redis;
    private final ObjectMapper objectMapper;
    private final long profileTtlSeconds;

    public ProfileService(
            ProfileRepository repository,
            RedisCoordinator redis,
            ObjectMapper objectMapper,
            AppProperties props
    ) {
        this.repository = repository;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.profileTtlSeconds = props.cache().profileTtlSeconds();
    }

    public Mono<ProfileView> getProfile(String deviceId) {
        String cleanDeviceId = requireDeviceId(deviceId);
        return redis.getCachedProfile(cleanDeviceId)
                .flatMap(this::deserializeProfile)
                .switchIfEmpty(Mono.defer(() -> loadFromDbAndCache(cleanDeviceId)));
    }

    public Mono<ProfileView> upsertProfile(String deviceId, UpsertProfileRequest req) {
        String cleanDeviceId = requireDeviceId(deviceId);
        String phone = PhoneValidator.normalizeOptional(req.phoneNumber(), "phoneNumber");
        String lang = req.preferredLanguage() != null ? req.preferredLanguage() : "en";
        String name = req.displayName() != null ? req.displayName().trim() : "";
        boolean autoDetect = req.autoDetectLanguage() == null || req.autoDetectLanguage();
        boolean wakeWord = Boolean.TRUE.equals(req.wakeWordEnabled());
        BigDecimal rate = req.speechRate() != null ? req.speechRate() : new BigDecimal("1.00");
        boolean highContrast = Boolean.TRUE.equals(req.highContrast());
        boolean completed = Boolean.TRUE.equals(req.onboardingCompleted());

        return repository.upsertProfile(cleanDeviceId, name, phone, lang, autoDetect, wakeWord, rate, highContrast, completed)
                .flatMap(saved -> redis.evictProfile(cleanDeviceId).then(loadFromDbAndCache(cleanDeviceId)));
    }

    public Mono<ProfileView> patchPreferences(String deviceId, PatchPreferencesRequest req) {
        String cleanDeviceId = requireDeviceId(deviceId);
        return repository.findByDeviceId(cleanDeviceId)
                .switchIfEmpty(Mono.defer(() -> repository.upsertProfile(
                        cleanDeviceId, "", null, "en", true, false, new BigDecimal("1.00"), false, false)))
                .flatMap(existing -> repository.upsertProfile(
                        cleanDeviceId,
                        existing.displayName(),
                        existing.phoneNumber(),
                        req.preferredLanguage() != null ? req.preferredLanguage() : existing.preferredLanguage(),
                        req.autoDetectLanguage() != null ? req.autoDetectLanguage() : existing.autoDetectLanguage(),
                        req.wakeWordEnabled() != null ? req.wakeWordEnabled() : existing.wakeWordEnabled(),
                        req.speechRate() != null ? req.speechRate() : existing.speechRate(),
                        req.highContrast() != null ? req.highContrast() : existing.highContrast(),
                        existing.onboardingCompleted()
                ))
                .flatMap(saved -> redis.evictProfile(cleanDeviceId).then(loadFromDbAndCache(cleanDeviceId)));
    }

    public Mono<Void> deleteProfile(String deviceId) {
        String cleanDeviceId = requireDeviceId(deviceId);
        return repository.deleteByDeviceId(cleanDeviceId)
                .then(redis.evictProfile(cleanDeviceId));
    }

    public Mono<List<ContactView>> listContacts(String deviceId) {
        return getProfile(deviceId)
                .map(ProfileView::contacts)
                .onErrorResume(ApiException.class, ex ->
                        ex.getStatus() == HttpStatus.NOT_FOUND ? Mono.just(List.of()) : Mono.error(ex));
    }

    public Mono<ContactView> addContact(String deviceId, ContactRequest req) {
        String cleanDeviceId = requireDeviceId(deviceId);
        String normalizedPhone = PhoneValidator.normalizeAndValidate(req.phoneE164(), "phoneE164");
        String relationship = req.relationship() != null ? req.relationship().trim() : "";
        boolean isTest = Boolean.TRUE.equals(req.isTestContact());

        return ensureProfileId(cleanDeviceId)
                .flatMap(profileId -> repository.upsertContactByPriority(
                        profileId, req.contactName().trim(), normalizedPhone, relationship, req.priorityOrder(), isTest))
                .flatMap(saved -> redis.evictProfile(cleanDeviceId).thenReturn(saved));
    }

    public Mono<ContactView> updateContact(String deviceId, UUID contactId, ContactRequest req) {
        String cleanDeviceId = requireDeviceId(deviceId);
        String normalizedPhone = PhoneValidator.normalizeAndValidate(req.phoneE164(), "phoneE164");
        String relationship = req.relationship() != null ? req.relationship().trim() : "";
        boolean isTest = Boolean.TRUE.equals(req.isTestContact());

        return repository.findByDeviceId(cleanDeviceId)
                .switchIfEmpty(Mono.error(new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Profile not found.", SVC, false)))
                .flatMap(profile -> repository.updateContact(
                        profile.profileId(), contactId, req.contactName().trim(), normalizedPhone, relationship, req.priorityOrder(), isTest))
                .switchIfEmpty(Mono.error(new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Emergency contact not found.", SVC, false)))
                .flatMap(saved -> redis.evictProfile(cleanDeviceId).thenReturn(saved));
    }

    public Mono<Void> deleteContact(String deviceId, UUID contactId) {
        String cleanDeviceId = requireDeviceId(deviceId);
        return repository.findByDeviceId(cleanDeviceId)
                .switchIfEmpty(Mono.error(new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Profile not found.", SVC, false)))
                .flatMap(profile -> repository.deactivateContact(profile.profileId(), contactId))
                .flatMap(rows -> {
                    if (rows == 0) {
                        return Mono.error(new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Emergency contact not found.", SVC, false));
                    }
                    return redis.evictProfile(cleanDeviceId);
                });
    }

    private Mono<UUID> ensureProfileId(String deviceId) {
        return repository.findByDeviceId(deviceId)
                .switchIfEmpty(Mono.defer(() -> repository.upsertProfile(
                        deviceId, "", null, "en", true, false, new BigDecimal("1.00"), false, false)))
                .map(ProfileView::profileId);
    }

    private Mono<ProfileView> loadFromDbAndCache(String deviceId) {
        return repository.findByDeviceId(deviceId)
                .switchIfEmpty(Mono.error(new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Profile not found for device.", SVC, false)))
                .flatMap(profile -> repository.findActiveContactsByProfileId(profile.profileId())
                        .collectList()
                        .map(contacts -> new ProfileView(
                                profile.profileId(),
                                profile.deviceId(),
                                profile.displayName(),
                                profile.phoneNumber(),
                                profile.preferredLanguage(),
                                profile.autoDetectLanguage(),
                                profile.wakeWordEnabled(),
                                profile.speechRate(),
                                profile.highContrast(),
                                profile.onboardingCompleted(),
                                profile.profileVersion(),
                                profile.updatedAt(),
                                contacts
                        )))
                .flatMap(full -> cacheProfileSafe(deviceId, full).thenReturn(full));
    }

    private Mono<Void> cacheProfileSafe(String deviceId, ProfileView view) {
        try {
            String json = objectMapper.writeValueAsString(view);
            return redis.cacheProfile(deviceId, json, profileTtlSeconds);
        } catch (Exception e) {
            return Mono.empty();
        }
    }

    private Mono<ProfileView> deserializeProfile(String json) {
        try {
            return Mono.just(objectMapper.readValue(json, ProfileView.class));
        } catch (Exception e) {
            return Mono.empty();
        }
    }

    public static String requireDeviceId(String deviceId) {
        if (deviceId == null || deviceId.isBlank() || deviceId.length() > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR",
                    "Missing or invalid X-Device-Id header.", SVC, false);
        }
        return deviceId.trim();
    }
}
