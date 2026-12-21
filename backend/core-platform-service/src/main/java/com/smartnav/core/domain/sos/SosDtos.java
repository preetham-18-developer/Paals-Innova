package com.smartnav.core.domain.sos;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public final class SosDtos {

    private SosDtos() {}

    public record LocationDto(
            @DecimalMin("-90.0") @DecimalMax("90.0") Double latitude,
            @DecimalMin("-180.0") @DecimalMax("180.0") Double longitude,
            @DecimalMin("0.0") Double accuracyMeters,
            Instant capturedAt
    ) {
        public boolean hasValidPair() {
            return latitude != null && longitude != null;
        }
    }

    public record SosTriggerRequest(
            @Size(max = 96) String eventId,
            @NotBlank @Pattern(regexp = "manual|voice|shake|safe_test") String triggerMethod,
            @Size(max = 300) String triggerPhrase,
            @Pattern(regexp = "en|te|hi") String language,
            Boolean testMode,
            LocationDto location,
            @Size(max = 100) String contactName,
            @Size(max = 32) String phoneNumber,
            List<UUID> contactIds
    ) {}

    public record DispatchPlan(String primary, String fallback) {}

    public record SosAckResponse(
            String eventId,
            String status,
            boolean testMode,
            boolean duplicateSuppressed,
            boolean hasLocation,
            String mapsUrl,
            DispatchPlan dispatchPlan,
            String emergencyHelpline,
            Instant acceptedAt
    ) {}

    public record SosEventView(
            UUID id,
            String eventId,
            String payloadSha256,
            UUID profileId,
            UUID contactId,
            String recipientName,
            String recipientPhoneE164,
            String triggerMethod,
            String triggerPhrase,
            String language,
            boolean testMode,
            String status,
            String channelUsed,
            boolean fallbackAttempted,
            String providerMessageId,
            String providerStatusRaw,
            Double latitude,
            Double longitude,
            Double accuracyMeters,
            String errorCode,
            String errorDetail,
            short attemptCount,
            OffsetDateTime dispatchedAt,
            OffsetDateTime deliveredAt,
            OffsetDateTime createdAt
    ) {}
}
