package com.smartnav.core.domain.profile;

import com.smartnav.core.domain.profile.ProfileDtos.ContactRequest;
import com.smartnav.core.domain.profile.ProfileDtos.ContactView;
import com.smartnav.core.domain.profile.ProfileDtos.DataEnvelope;
import com.smartnav.core.domain.profile.ProfileDtos.PatchPreferencesRequest;
import com.smartnav.core.domain.profile.ProfileDtos.ProfileView;
import com.smartnav.core.domain.profile.ProfileDtos.UpsertProfileRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.UUID;

@RestController
public class ProfileController {

    private static final String DEVICE_HEADER = "X-Device-Id";
    private final ProfileService profileService;

    public ProfileController(ProfileService profileService) {
        this.profileService = profileService;
    }

    @GetMapping({"/api/v2/profile", "/api/v2/profiles/me"})
    public Mono<DataEnvelope<ProfileView>> getProfile(@RequestHeader(value = DEVICE_HEADER, required = false) String deviceId) {
        return profileService.getProfile(deviceId).map(DataEnvelope::ok);
    }

    @PutMapping({"/api/v2/profile", "/api/v2/profiles/me"})
    public Mono<DataEnvelope<ProfileView>> upsertProfile(
            @RequestHeader(value = DEVICE_HEADER, required = false) String deviceId,
            @Valid @RequestBody UpsertProfileRequest request
    ) {
        return profileService.upsertProfile(deviceId, request).map(DataEnvelope::ok);
    }

    @PatchMapping({"/api/v2/profile/preferences", "/api/v2/profiles/me/preferences"})
    public Mono<DataEnvelope<ProfileView>> patchPreferences(
            @RequestHeader(value = DEVICE_HEADER, required = false) String deviceId,
            @Valid @RequestBody PatchPreferencesRequest request
    ) {
        return profileService.patchPreferences(deviceId, request).map(DataEnvelope::ok);
    }

    @DeleteMapping({"/api/v2/profile", "/api/v2/profiles/me"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> deleteProfile(@RequestHeader(value = DEVICE_HEADER, required = false) String deviceId) {
        return profileService.deleteProfile(deviceId);
    }

    @GetMapping({"/api/v2/contacts", "/api/v2/profiles/me/contacts"})
    public Mono<DataEnvelope<List<ContactView>>> listContacts(
            @RequestHeader(value = DEVICE_HEADER, required = false) String deviceId
    ) {
        return profileService.listContacts(deviceId).map(DataEnvelope::ok);
    }

    @PostMapping({"/api/v2/contacts", "/api/v2/profiles/me/contacts"})
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<DataEnvelope<ContactView>> addContact(
            @RequestHeader(value = DEVICE_HEADER, required = false) String deviceId,
            @Valid @RequestBody ContactRequest request
    ) {
        return profileService.addContact(deviceId, request).map(DataEnvelope::ok);
    }

    @PutMapping({"/api/v2/contacts/{contactId}", "/api/v2/profiles/me/contacts/{contactId}"})
    public Mono<DataEnvelope<ContactView>> updateContact(
            @RequestHeader(value = DEVICE_HEADER, required = false) String deviceId,
            @PathVariable UUID contactId,
            @Valid @RequestBody ContactRequest request
    ) {
        return profileService.updateContact(deviceId, contactId, request).map(DataEnvelope::ok);
    }

    @DeleteMapping({"/api/v2/contacts/{contactId}", "/api/v2/profiles/me/contacts/{contactId}"})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> deleteContact(
            @RequestHeader(value = DEVICE_HEADER, required = false) String deviceId,
            @PathVariable UUID contactId
    ) {
        return profileService.deleteContact(deviceId, contactId);
    }
}
