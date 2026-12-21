package com.smartnav.core.domain.profile;

import com.smartnav.core.domain.profile.ProfileDtos.ContactView;
import com.smartnav.core.domain.profile.ProfileDtos.ProfileView;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Uses DatabaseClient with explicit PostgreSQL enum casts (::language_code)
 * so R2DBC binds safely without enum codec mismatches.
 */
@Repository
public class ProfileRepository {

    private final DatabaseClient db;

    public ProfileRepository(DatabaseClient db) {
        this.db = db;
    }

    public Mono<ProfileView> findByDeviceId(String deviceId) {
        String sql = """
                SELECT id, device_id, display_name, phone_e164, preferred_language::text AS preferred_language,
                       auto_detect_language, wake_word_enabled, speech_rate, high_contrast,
                       onboarding_completed, profile_version, updated_at
                FROM user_profiles
                WHERE device_id = :deviceId
                """;
        return db.sql(sql)
                .bind("deviceId", deviceId)
                .map((row, meta) -> mapProfile(row, List.of()))
                .one();
    }

    public Mono<ProfileView> upsertProfile(
            String deviceId,
            String displayName,
            String phoneE164,
            String lang,
            boolean autoDetect,
            boolean wakeWord,
            BigDecimal speechRate,
            boolean highContrast,
            boolean onboardingCompleted
    ) {
        String sql = """
                INSERT INTO user_profiles (
                    device_id, display_name, phone_e164, preferred_language,
                    auto_detect_language, wake_word_enabled, speech_rate,
                    high_contrast, onboarding_completed
                )
                VALUES (
                    :deviceId, :displayName, :phoneE164, :lang::language_code,
                    :autoDetect, :wakeWord, :speechRate,
                    :highContrast, :onboardingCompleted
                )
                ON CONFLICT (device_id) DO UPDATE SET
                    display_name = EXCLUDED.display_name,
                    phone_e164 = EXCLUDED.phone_e164,
                    preferred_language = EXCLUDED.preferred_language,
                    auto_detect_language = EXCLUDED.auto_detect_language,
                    wake_word_enabled = EXCLUDED.wake_word_enabled,
                    speech_rate = EXCLUDED.speech_rate,
                    high_contrast = EXCLUDED.high_contrast,
                    onboarding_completed = EXCLUDED.onboarding_completed
                RETURNING id, device_id, display_name, phone_e164, preferred_language::text AS preferred_language,
                          auto_detect_language, wake_word_enabled, speech_rate, high_contrast,
                          onboarding_completed, profile_version, updated_at
                """;
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql)
                .bind("deviceId", deviceId)
                .bind("displayName", displayName)
                .bind("lang", lang)
                .bind("autoDetect", autoDetect)
                .bind("wakeWord", wakeWord)
                .bind("speechRate", speechRate)
                .bind("highContrast", highContrast)
                .bind("onboardingCompleted", onboardingCompleted);

        spec = phoneE164 != null
                ? spec.bind("phoneE164", phoneE164)
                : spec.bindNull("phoneE164", String.class);

        return spec.map((row, meta) -> mapProfile(row, List.of())).one();
    }

    public Mono<Void> deleteByDeviceId(String deviceId) {
        return db.sql("DELETE FROM user_profiles WHERE device_id = :deviceId")
                .bind("deviceId", deviceId)
                .fetch()
                .rowsUpdated()
                .then();
    }

    public Flux<ContactView> findActiveContactsByProfileId(UUID profileId) {
        String sql = """
                SELECT id, profile_id, contact_name, phone_e164, relationship,
                       priority_order, is_test_contact, is_active, updated_at
                FROM emergency_contacts
                WHERE profile_id = :profileId AND is_active = TRUE
                ORDER BY priority_order ASC
                """;
        return db.sql(sql)
                .bind("profileId", profileId)
                .map((row, meta) -> mapContact(row))
                .all();
    }

    public Mono<ContactView> upsertContactByPriority(
            UUID profileId,
            String contactName,
            String phoneE164,
            String relationship,
            short priorityOrder,
            boolean isTestContact
    ) {
        // Deactivate any previous active contact occupying the same priority slot
        String deactivateSql = """
                UPDATE emergency_contacts
                SET is_active = FALSE
                WHERE profile_id = :profileId AND priority_order = :priority AND is_active = TRUE
                """;
        String insertSql = """
                INSERT INTO emergency_contacts (
                    profile_id, contact_name, phone_e164, relationship,
                    priority_order, is_test_contact, is_active
                )
                VALUES (
                    :profileId, :contactName, :phoneE164, :relationship,
                    :priority, :isTest, TRUE
                )
                RETURNING id, profile_id, contact_name, phone_e164, relationship,
                          priority_order, is_test_contact, is_active, updated_at
                """;
        return db.sql(deactivateSql)
                .bind("profileId", profileId)
                .bind("priority", priorityOrder)
                .fetch()
                .rowsUpdated()
                .then(db.sql(insertSql)
                        .bind("profileId", profileId)
                        .bind("contactName", contactName)
                        .bind("phoneE164", phoneE164)
                        .bind("relationship", relationship)
                        .bind("priority", priorityOrder)
                        .bind("isTest", isTestContact)
                        .map((row, meta) -> mapContact(row))
                        .one());
    }

    public Mono<ContactView> updateContact(
            UUID profileId,
            UUID contactId,
            String contactName,
            String phoneE164,
            String relationship,
            short priorityOrder,
            boolean isTestContact
    ) {
        String sql = """
                UPDATE emergency_contacts
                SET contact_name = :contactName,
                    phone_e164 = :phoneE164,
                    relationship = :relationship,
                    priority_order = :priority,
                    is_test_contact = :isTest
                WHERE id = :contactId AND profile_id = :profileId AND is_active = TRUE
                RETURNING id, profile_id, contact_name, phone_e164, relationship,
                          priority_order, is_test_contact, is_active, updated_at
                """;
        return db.sql(sql)
                .bind("contactId", contactId)
                .bind("profileId", profileId)
                .bind("contactName", contactName)
                .bind("phoneE164", phoneE164)
                .bind("relationship", relationship)
                .bind("priority", priorityOrder)
                .bind("isTest", isTestContact)
                .map((row, meta) -> mapContact(row))
                .one();
    }

    public Mono<Long> deactivateContact(UUID profileId, UUID contactId) {
        String sql = """
                UPDATE emergency_contacts
                SET is_active = FALSE
                WHERE id = :contactId AND profile_id = :profileId AND is_active = TRUE
                """;
        return db.sql(sql)
                .bind("contactId", contactId)
                .bind("profileId", profileId)
                .fetch()
                .rowsUpdated();
    }

    private ProfileView mapProfile(Row row, List<ContactView> contacts) {
        return new ProfileView(
                row.get("id", UUID.class),
                row.get("device_id", String.class),
                row.get("display_name", String.class),
                row.get("phone_e164", String.class),
                row.get("preferred_language", String.class),
                Boolean.TRUE.equals(row.get("auto_detect_language", Boolean.class)),
                Boolean.TRUE.equals(row.get("wake_word_enabled", Boolean.class)),
                row.get("speech_rate", BigDecimal.class),
                Boolean.TRUE.equals(row.get("high_contrast", Boolean.class)),
                Boolean.TRUE.equals(row.get("onboarding_completed", Boolean.class)),
                row.get("profile_version", Short.class),
                row.get("updated_at", OffsetDateTime.class),
                contacts
        );
    }

    private ContactView mapContact(Row row) {
        return new ContactView(
                row.get("id", UUID.class),
                row.get("profile_id", UUID.class),
                row.get("contact_name", String.class),
                row.get("phone_e164", String.class),
                row.get("relationship", String.class),
                row.get("priority_order", Short.class),
                Boolean.TRUE.equals(row.get("is_test_contact", Boolean.class)),
                Boolean.TRUE.equals(row.get("is_active", Boolean.class)),
                row.get("updated_at", OffsetDateTime.class)
        );
    }
}
