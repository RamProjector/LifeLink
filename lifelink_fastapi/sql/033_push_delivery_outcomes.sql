-- Durable, privacy-safe per-recipient FCM delivery outcomes.
-- No registration tokens, message bodies, or provider response bodies are stored.
BEGIN;

CREATE TABLE IF NOT EXISTS public.lifelink_push_delivery_outcomes (
    delivery_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_type VARCHAR(48) NOT NULL CHECK (
        event_type IN ('contact_request', 'donor_response', 'location_share', 'message', 'contact_share')
    ),
    event_key VARCHAR(160) NOT NULL,
    recipient_user_id TEXT NOT NULL,
    state VARCHAR(24) NOT NULL CHECK (
        state IN ('sent', 'invalid_token', 'transient_failure', 'permanent_failure')
    ),
    http_status SMALLINT CHECK (http_status IS NULL OR http_status BETWEEN 100 AND 599),
    error_code VARCHAR(64),
    attempt_count INTEGER NOT NULL DEFAULT 1 CHECK (attempt_count > 0),
    first_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_success_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_lifelink_push_delivery_event_recipient
        UNIQUE (event_type, event_key, recipient_user_id)
);

CREATE INDEX IF NOT EXISTS ix_lifelink_push_delivery_outcomes_recent
    ON public.lifelink_push_delivery_outcomes (last_attempt_at DESC);
CREATE INDEX IF NOT EXISTS ix_lifelink_push_delivery_outcomes_retry
    ON public.lifelink_push_delivery_outcomes (state, last_attempt_at)
    WHERE state IN ('transient_failure', 'invalid_token');

ALTER TABLE public.lifelink_push_delivery_outcomes ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.lifelink_push_delivery_outcomes FROM PUBLIC;
REVOKE ALL ON SEQUENCE public.lifelink_push_delivery_outcomes_delivery_id_seq FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.lifelink_push_delivery_outcomes FROM anon;
        REVOKE ALL ON SEQUENCE public.lifelink_push_delivery_outcomes_delivery_id_seq FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.lifelink_push_delivery_outcomes FROM authenticated;
        REVOKE ALL ON SEQUENCE public.lifelink_push_delivery_outcomes_delivery_id_seq FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE public.lifelink_push_delivery_outcomes TO service_role;
        GRANT USAGE ON SEQUENCE public.lifelink_push_delivery_outcomes_delivery_id_seq TO service_role;
    END IF;
END;
$role_guard$;

COMMIT;
