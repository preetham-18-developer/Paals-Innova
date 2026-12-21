package com.smartnav.core.domain.sos;

import com.smartnav.core.domain.sos.SosDtos.SosEventView;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Explicit PostgreSQL enum/inet casts prevent R2DBC type-binding failures.
 */
@Repository
public class SosEventRepository {

    private final DatabaseClient db;

    public SosEventRepository(DatabaseClient db) {
        this.db = db;
    }

    public Mono<SosEventView> findByEventId(String eventId) {
        String sql = baseSelect() + " WHERE event_id = :eventId";
        return db.sql(sql)
                .bind("eventId", eventId)
                .map((row, meta) -> mapRow(row))
                .one();
    }

    public Flux<SosEventView> findRecentByProfileId(UUID profileId, int limit) {
        String sql = baseSelect() + " WHERE profile_id = :profileId ORDER BY created_at DESC LIMIT :limit";
        return db.sql(sql)
                .bind("profileId", profileId)
                .bind("limit", Math.min(Math.max(limit, 1), 100))
                .map((row, meta) -> mapRow(row))
                .all();
    }

    public Mono<SosEventView> insertEvent(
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
            Double latitude,
            Double longitude,
            Double accuracyMeters,
            OffsetDateTime locationCapturedAt,
            String clientIp
    ) {
        String sql = """
                INSERT INTO sos_events (
                    event_id, payload_sha256, profile_id, contact_id,
                    recipient_name, recipient_phone_e164,
                    trigger_method, trigger_phrase, language, test_mode, status,
                    latitude, longitude, accuracy_meters, location_captured_at, client_ip
                )
                VALUES (
                    :eventId, :sha256, :profileId, :contactId,
                    :recipientName, :recipientPhone,
                    :triggerMethod::sos_trigger_method, :triggerPhrase, :lang::language_code,
                    :testMode, :status::sos_event_status,
                    :lat, :lng, :acc, :locAt, :clientIp::inet
                )
                RETURNING id, event_id, payload_sha256, profile_id, contact_id,
                          recipient_name, recipient_phone_e164,
                          trigger_method::text AS trigger_method, trigger_phrase,
                          language::text AS language, test_mode,
                          status::text AS status, channel_used::text AS channel_used,
                          fallback_attempted, provider_message_id, provider_status_raw,
                          latitude, longitude, accuracy_meters,
                          error_code, error_detail, attempt_count,
                          dispatched_at, delivered_at, created_at
                """;
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql)
                .bind("eventId", eventId)
                .bind("sha256", payloadSha256)
                .bind("recipientName", recipientName)
                .bind("recipientPhone", recipientPhoneE164)
                .bind("triggerMethod", triggerMethod)
                .bind("lang", language)
                .bind("testMode", testMode)
                .bind("status", status);

        spec = bindNullable(spec, "profileId", profileId, UUID.class);
        spec = bindNullable(spec, "contactId", contactId, UUID.class);
        spec = bindNullable(spec, "triggerPhrase", triggerPhrase, String.class);
        spec = bindNullable(spec, "lat", latitude, Double.class);
        spec = bindNullable(spec, "lng", longitude, Double.class);
        spec = bindNullable(spec, "acc", accuracyMeters, Double.class);
        spec = bindNullable(spec, "locAt", locationCapturedAt, OffsetDateTime.class);
        spec = bindNullable(spec, "clientIp", clientIp, String.class);

        return spec.map((row, meta) -> mapRow(row)).one();
    }

    public Mono<Long> updateDispatchOutcome(
            String eventId,
            String status,
            String channelUsed,
            boolean fallbackAttempted,
            String providerMessageId,
            String providerStatusRaw,
            String errorCode,
            String errorDetail,
            short attemptCount
    ) {
        String sql = """
                UPDATE sos_events
                SET status = :status::sos_event_status,
                    channel_used = :channel::sos_channel,
                    fallback_attempted = :fallback,
                    provider_message_id = :msgId,
                    provider_status_raw = :rawStatus,
                    error_code = :errCode,
                    error_detail = :errDetail,
                    attempt_count = :attempts,
                    dispatched_at = COALESCE(dispatched_at, NOW())
                WHERE event_id = :eventId
                """;
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql)
                .bind("eventId", eventId)
                .bind("status", status)
                .bind("channel", channelUsed)
                .bind("fallback", fallbackAttempted)
                .bind("attempts", attemptCount);

        spec = bindNullable(spec, "msgId", providerMessageId, String.class);
        spec = bindNullable(spec, "rawStatus", providerStatusRaw, String.class);
        spec = bindNullable(spec, "errCode", errorCode, String.class);
        spec = bindNullable(spec, "errDetail", errorDetail, String.class);

        return spec.fetch().rowsUpdated();
    }

    public Mono<Long> updateFromTwilioCallback(String messageSid, String rawStatus) {
        String normalized = "delivered".equalsIgnoreCase(rawStatus) || "read".equalsIgnoreCase(rawStatus)
                ? "DELIVERED"
                : ("failed".equalsIgnoreCase(rawStatus) || "undelivered".equalsIgnoreCase(rawStatus)
                        ? "FAILED"
                        : "ACCEPTED_BY_TWILIO");
        String sql = """
                UPDATE sos_events
                SET status = :status::sos_event_status,
                    provider_status_raw = :rawStatus,
                    delivered_at = CASE WHEN :status = 'DELIVERED' THEN NOW() ELSE delivered_at END
                WHERE provider_message_id = :msgId
                """;
        return db.sql(sql)
                .bind("status", normalized)
                .bind("rawStatus", rawStatus == null ? "" : rawStatus)
                .bind("msgId", messageSid)
                .fetch()
                .rowsUpdated();
    }

    private <T> DatabaseClient.GenericExecuteSpec bindNullable(
            DatabaseClient.GenericExecuteSpec spec, String name, T val, Class<T> type) {
        return val != null ? spec.bind(name, val) : spec.bindNull(name, type);
    }

    private String baseSelect() {
        return """
                SELECT id, event_id, payload_sha256, profile_id, contact_id,
                       recipient_name, recipient_phone_e164,
                       trigger_method::text AS trigger_method, trigger_phrase,
                       language::text AS language, test_mode,
                       status::text AS status, channel_used::text AS channel_used,
                       fallback_attempted, provider_message_id, provider_status_raw,
                       latitude, longitude, accuracy_meters,
                       error_code, error_detail, attempt_count,
                       dispatched_at, delivered_at, created_at
                FROM sos_events
                """;
    }

    private SosEventView mapRow(Row row) {
        return new SosEventView(
                row.get("id", UUID.class),
                row.get("event_id", String.class),
                row.get("payload_sha256", String.class),
                row.get("profile_id", UUID.class),
                row.get("contact_id", UUID.class),
                row.get("recipient_name", String.class),
                row.get("recipient_phone_e164", String.class),
                row.get("trigger_method", String.class),
                row.get("trigger_phrase", String.class),
                row.get("language", String.class),
                Boolean.TRUE.equals(row.get("test_mode", Boolean.class)),
                row.get("status", String.class),
                row.get("channel_used", String.class),
                Boolean.TRUE.equals(row.get("fallback_attempted", Boolean.class)),
                row.get("provider_message_id", String.class),
                row.get("provider_status_raw", String.class),
                row.get("latitude", Double.class),
                row.get("longitude", Double.class),
                row.get("accuracy_meters", Double.class),
                row.get("error_code", String.class),
                row.get("error_detail", String.class),
                row.get("attempt_count", Short.class) != null ? row.get("attempt_count", Short.class) : (short) 0,
                row.get("dispatched_at", OffsetDateTime.class),
                row.get("delivered_at", OffsetDateTime.class),
                row.get("created_at", OffsetDateTime.class)
        );
    }
}
