-- Durable account-scoped in-app notification inbox.
-- FastAPI writes events; authenticated API callers never write notification rows directly.
BEGIN;

CREATE TABLE IF NOT EXISTS public.lifelink_user_notifications (
    id VARCHAR(224) PRIMARY KEY,
    recipient_user_id TEXT NOT NULL,
    event_type VARCHAR(48) NOT NULL CHECK (
        event_type IN ('contact_request', 'donor_response', 'location_share', 'message', 'contact_share')
    ),
    event_key VARCHAR(160) NOT NULL,
    request_id VARCHAR(128),
    conversation_id VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    read_at TIMESTAMPTZ,
    CONSTRAINT uq_lifelink_user_notifications_recipient_event
        UNIQUE (recipient_user_id, event_type, event_key),
    CONSTRAINT ck_lifelink_user_notifications_id_nonempty CHECK (length(id) > 0),
    CONSTRAINT ck_lifelink_user_notifications_read_after_create
        CHECK (read_at IS NULL OR read_at >= created_at)
);

CREATE INDEX IF NOT EXISTS ix_lifelink_user_notifications_recipient_recent
    ON public.lifelink_user_notifications (recipient_user_id, created_at DESC, id DESC);

ALTER TABLE public.lifelink_user_notifications ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.lifelink_user_notifications FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.lifelink_user_notifications FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.lifelink_user_notifications FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE public.lifelink_user_notifications TO service_role;
    END IF;
END;
$role_guard$;

COMMENT ON TABLE public.lifelink_user_notifications IS
    'Private, durable LifeLink notification inbox. Writes and reads are mediated by the authenticated FastAPI backend.';

COMMIT;
