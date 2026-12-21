package com.smartnav.core.domain.profile;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class ProfileDtos {

    private ProfileDtos() {}

    public record UpsertProfileRequest(
            @Size(max = 80) String displayName,
            @Size(max = 32) String phoneNumber,
            @Pattern(regexp = "en|te|hi") String preferredLanguage,
            Boolean autoDetectLanguage,
            Boolean wakeWordEnabled,
            @DecimalMin("0.50") @DecimalMax("2.00") BigDecimal speechRate,
            Boolean highContrast,
            Boolean onboardingCompleted
    ) {}

    public record PatchPreferencesRequest(
            @Pattern(regexp = "en|te|hi") String preferredLanguage,
            Boolean autoDetectLanguage,
            Boolean wakeWordEnabled,
            @DecimalMin("0.50") @DecimalMax("2.00") BigDecimal speechRate,
            Boolean highContrast
    ) {}

    public record ContactRequest(
            @NotBlank @Size(max = 100) String contactName,
            @NotBlank @Size(max = 32) String phoneE164,
            @Size(max = 60) String relationship,
            @Min(1) @Max(2) short priorityOrder,
            Boolean isTestContact
    ) {}

    public record ProfileView(
            UUID profileId,
            String deviceId,
            String displayName,
            String phoneNumber,
            String preferredLanguage,
            boolean autoDetectLanguage,
            boolean wakeWordEnabled,
            BigDecimal speechRate,
            boolean highContrast,
            boolean onboardingCompleted,
            short profileVersion,
            OffsetDateTime updatedAt,
            List<ContactView> contacts
    ) {}

    public record ContactView(
            UUID contactId,
            UUID profileId,
            String contactName,
            String phoneE164,
            String relationship,
            short priorityOrder,
            boolean isTestContact,
            boolean isActive,
            OffsetDateTime updatedAt
    ) {}

    public record DataEnvelope<T>(boolean success, T data) {
        public static <T> DataEnvelope<T> ok(T data) {
            return new DataEnvelope<>(true, data);
        }
    }
}
