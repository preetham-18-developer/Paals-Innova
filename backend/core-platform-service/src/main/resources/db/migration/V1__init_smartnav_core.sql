-- ============================================================================
-- SmartNav v2 (Argus AI) — Flyway V1 Migration
-- Migrated from docs/architecture/schema.sql (PostgreSQL 16)
-- ============================================================================

CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TYPE language_code AS ENUM ('en', 'te', 'hi');

CREATE TYPE sos_trigger_method AS ENUM (
    'manual',
    'voice',
    'shake',
    'safe_test'
);

CREATE TYPE sos_event_status AS ENUM (
    'PENDING_DISPATCH',
    'TEST_SIMULATED',
    'ACCEPTED_BY_N8N',
    'ACCEPTED_BY_TWILIO',
    'DELIVERED',
    'FAILED',
    'CANCELLED'
);

CREATE TYPE sos_channel AS ENUM (
    'n8n_webhook',
    'twilio_whatsapp',
    'none'
);

CREATE OR REPLACE FUNCTION set_updated_at()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TABLE user_profiles (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    device_id               VARCHAR(128) NOT NULL UNIQUE,
    external_auth_sub       VARCHAR(255) UNIQUE,
    display_name            VARCHAR(80) NOT NULL DEFAULT '',
    phone_e164              VARCHAR(16),
    preferred_language      language_code NOT NULL DEFAULT 'en',
    auto_detect_language    BOOLEAN NOT NULL DEFAULT TRUE,
    wake_word_enabled       BOOLEAN NOT NULL DEFAULT FALSE,
    speech_rate             NUMERIC(3, 2) NOT NULL DEFAULT 1.00
                            CHECK (speech_rate >= 0.50 AND speech_rate <= 2.00),
    high_contrast           BOOLEAN NOT NULL DEFAULT FALSE,
    onboarding_completed    BOOLEAN NOT NULL DEFAULT FALSE,
    profile_version         SMALLINT NOT NULL DEFAULT 1 CHECK (profile_version >= 1),
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_user_phone_e164
        CHECK (phone_e164 IS NULL OR phone_e164 ~ '^\+[1-9][0-9]{7,14}$')
);

CREATE INDEX idx_user_profiles_device_id
    ON user_profiles (device_id);

CREATE INDEX idx_user_profiles_language
    ON user_profiles (preferred_language);

CREATE TRIGGER trg_user_profiles_updated_at
    BEFORE UPDATE ON user_profiles
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

CREATE TABLE emergency_contacts (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    profile_id              UUID NOT NULL
                            REFERENCES user_profiles (id) ON DELETE CASCADE,
    contact_name            VARCHAR(100) NOT NULL,
    phone_e164              VARCHAR(16) NOT NULL
                            CHECK (phone_e164 ~ '^\+[1-9][0-9]{7,14}$'),
    relationship            VARCHAR(60) NOT NULL DEFAULT '',
    priority_order          SMALLINT NOT NULL CHECK (priority_order IN (1, 2)),
    is_test_contact         BOOLEAN NOT NULL DEFAULT FALSE,
    is_active               BOOLEAN NOT NULL DEFAULT TRUE,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX uq_emergency_contacts_active_priority
    ON emergency_contacts (profile_id, priority_order)
    WHERE is_active = TRUE;

CREATE INDEX idx_emergency_contacts_profile_active
    ON emergency_contacts (profile_id, priority_order)
    WHERE is_active = TRUE;

CREATE TRIGGER trg_emergency_contacts_updated_at
    BEFORE UPDATE ON emergency_contacts
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();

CREATE TABLE sos_events (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id                VARCHAR(96) NOT NULL UNIQUE,
    payload_sha256          CHAR(64) NOT NULL,
    profile_id              UUID REFERENCES user_profiles (id) ON DELETE SET NULL,
    contact_id              UUID REFERENCES emergency_contacts (id) ON DELETE SET NULL,
    recipient_name          VARCHAR(100) NOT NULL,
    recipient_phone_e164    VARCHAR(16) NOT NULL
                            CHECK (recipient_phone_e164 ~ '^\+[1-9][0-9]{7,14}$'),
    trigger_method          sos_trigger_method NOT NULL,
    trigger_phrase          VARCHAR(300),
    language                language_code NOT NULL DEFAULT 'en',
    test_mode               BOOLEAN NOT NULL DEFAULT FALSE,
    status                  sos_event_status NOT NULL DEFAULT 'PENDING_DISPATCH',
    channel_used            sos_channel NOT NULL DEFAULT 'none',
    fallback_attempted      BOOLEAN NOT NULL DEFAULT FALSE,
    provider_message_id     VARCHAR(128),
    provider_status_raw     VARCHAR(64),
    latitude                DOUBLE PRECISION
                            CHECK (latitude IS NULL OR (latitude >= -90.0 AND latitude <= 90.0)),
    longitude               DOUBLE PRECISION
                            CHECK (longitude IS NULL OR (longitude >= -180.0 AND longitude <= 180.0)),
    accuracy_meters         DOUBLE PRECISION
                            CHECK (accuracy_meters IS NULL OR accuracy_meters >= 0.0),
    location_captured_at    TIMESTAMPTZ,
    error_code              VARCHAR(64),
    error_detail            VARCHAR(500),
    client_ip               INET,
    attempt_count           SMALLINT NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    dispatched_at           TIMESTAMPTZ,
    delivered_at            TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_sos_location_pair
        CHECK ((latitude IS NULL) = (longitude IS NULL))
);

CREATE INDEX idx_sos_events_profile_created
    ON sos_events (profile_id, created_at DESC);

CREATE INDEX idx_sos_events_recipient_created
    ON sos_events (recipient_phone_e164, created_at DESC)
    WHERE test_mode = FALSE;

CREATE INDEX idx_sos_events_provider_msg_id
    ON sos_events (provider_message_id)
    WHERE provider_message_id IS NOT NULL;

CREATE INDEX idx_sos_events_pending_retry
    ON sos_events (status, created_at)
    WHERE status = 'PENDING_DISPATCH';

CREATE TRIGGER trg_sos_events_updated_at
    BEFORE UPDATE ON sos_events
    FOR EACH ROW EXECUTE FUNCTION set_updated_at();
