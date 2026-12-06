-- Durable, privacy-safe Web Push delivery for web-only LifeLink administrators.
-- Subscription material is encrypted by the API before it reaches this table.
BEGIN;
SET LOCAL search_path = public, pg_temp;

CREATE TABLE IF NOT EXISTS lifelink_admin_push_subscriptions (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id VARCHAR(128) NOT NULL,
    endpoint_hash CHAR(64) NOT NULL UNIQUE,
    encrypted_subscription TEXT NOT NULL,
    encryption_key_version SMALLINT NOT NULL DEFAULT 1 CHECK (encryption_key_version = 1),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS ix_lifelink_admin_push_subscriptions_user_active
    ON lifelink_admin_push_subscriptions (user_id, last_seen_at DESC)
    WHERE revoked_at IS NULL;

CREATE TABLE IF NOT EXISTS lifelink_admin_notification_deliveries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    source_type VARCHAR(32) NOT NULL CHECK (source_type IN ('security_alert', 'role_policy')),
    source_id VARCHAR(64) NOT NULL,
    subscription_id UUID NOT NULL REFERENCES lifelink_admin_push_subscriptions(id) ON DELETE CASCADE,
    payload JSONB NOT NULL DEFAULT '{}'::jsonb,
    status VARCHAR(16) NOT NULL DEFAULT 'queued'
        CHECK (status IN ('queued', 'sending', 'sent', 'failed')),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    sent_at TIMESTAMPTZ,
    last_error_code VARCHAR(64),
    UNIQUE (source_type, source_id, subscription_id)
);
CREATE INDEX IF NOT EXISTS ix_lifelink_admin_notification_delivery_due
    ON lifelink_admin_notification_deliveries (status, next_attempt_at, created_at);

ALTER TABLE lifelink_admin_push_subscriptions ENABLE ROW LEVEL SECURITY;
ALTER TABLE lifelink_admin_notification_deliveries ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE lifelink_admin_push_subscriptions FROM PUBLIC;
REVOKE ALL ON TABLE lifelink_admin_notification_deliveries FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE lifelink_admin_push_subscriptions FROM anon;
        REVOKE ALL ON TABLE lifelink_admin_notification_deliveries FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE lifelink_admin_push_subscriptions FROM authenticated;
        REVOKE ALL ON TABLE lifelink_admin_notification_deliveries FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE public.lifelink_admin_push_subscriptions, public.lifelink_admin_notification_deliveries TO service_role;
    END IF;
END;
$role_guard$;

CREATE OR REPLACE FUNCTION lifelink_enqueue_admin_push_delivery()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $function$
DECLARE
    event_source VARCHAR(32);
BEGIN
    event_source := TG_ARGV[0];
    INSERT INTO lifelink_admin_notification_deliveries
        (source_type, source_id, subscription_id, payload)
    SELECT
        event_source,
        NEW.id::text,
        subscription.id,
        jsonb_build_object(
            'title', 'LifeLink security event',
            'body', 'A new security event requires review in the Admin Console.',
            'url', '/',
            -- A stable per-source tag replaces duplicate deliveries of the same
            -- event without collapsing distinct alerts into one notification.
            'tag', 'lifelink-security-event:' || event_source || ':' || NEW.id::text,
            'sourceType', event_source,
            'sourceId', NEW.id::text
        )
    FROM lifelink_admin_push_subscriptions AS subscription
    WHERE subscription.revoked_at IS NULL
    ON CONFLICT (source_type, source_id, subscription_id) DO NOTHING;
    RETURN NEW;
END;
$function$;

REVOKE ALL ON FUNCTION lifelink_enqueue_admin_push_delivery() FROM PUBLIC;
DO $function_role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON FUNCTION lifelink_enqueue_admin_push_delivery() FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON FUNCTION lifelink_enqueue_admin_push_delivery() FROM authenticated;
    END IF;
END;
$function_role_guard$;

DROP TRIGGER IF EXISTS trg_lifelink_alert_admin_push ON lifelink_security_alerts;
CREATE TRIGGER trg_lifelink_alert_admin_push
AFTER INSERT ON lifelink_security_alerts
FOR EACH ROW EXECUTE FUNCTION lifelink_enqueue_admin_push_delivery('security_alert');

DROP TRIGGER IF EXISTS trg_lifelink_role_finding_admin_push ON lifelink_role_security_findings;
CREATE TRIGGER trg_lifelink_role_finding_admin_push
AFTER INSERT ON lifelink_role_security_findings
FOR EACH ROW EXECUTE FUNCTION lifelink_enqueue_admin_push_delivery('role_policy');

COMMIT;
