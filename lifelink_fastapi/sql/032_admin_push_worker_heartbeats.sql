-- Durable per-process administrator Web Push worker liveness.
-- Multiple API instances retain independent rows; stale processes remain visible
-- for diagnosis but are never treated as healthy after their heartbeat expires.
BEGIN;

CREATE TABLE IF NOT EXISTS public.lifelink_admin_push_worker_heartbeats (
    worker_id UUID PRIMARY KEY,
    state VARCHAR(16) NOT NULL CHECK (state IN ('running', 'healthy', 'degraded')),
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_success_at TIMESTAMPTZ,
    consecutive_failures INTEGER NOT NULL DEFAULT 0 CHECK (consecutive_failures >= 0),
    last_error_code VARCHAR(64),
    last_delivered_count INTEGER NOT NULL DEFAULT 0 CHECK (last_delivered_count >= 0),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS ix_lifelink_admin_push_worker_heartbeat
    ON public.lifelink_admin_push_worker_heartbeats (last_heartbeat_at DESC);

ALTER TABLE public.lifelink_admin_push_worker_heartbeats ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.lifelink_admin_push_worker_heartbeats FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.lifelink_admin_push_worker_heartbeats FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.lifelink_admin_push_worker_heartbeats FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE public.lifelink_admin_push_worker_heartbeats TO service_role;
    END IF;
END;
$role_guard$;

COMMIT;
