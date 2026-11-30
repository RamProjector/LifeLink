-- Targeted indexes for IDS/IPS rolling-window correlation.
-- These indexes cover the restricted denied-event queries used by IDS-03..IDS-11.
-- Apply through the normal reviewed migration process; no runtime DDL is performed.
BEGIN;

CREATE INDEX IF NOT EXISTS ix_audit_events_denied_peer_time
    ON public.audit_events (ip_address, "timestamp" DESC)
    INCLUDE (actor_id, action)
    WHERE outcome = 'denied' AND ip_address IS NOT NULL;

CREATE INDEX IF NOT EXISTS ix_audit_events_denied_actor_action_time
    ON public.audit_events (actor_id, action, "timestamp" DESC)
    WHERE outcome = 'denied' AND actor_id IS NOT NULL;

COMMIT;
