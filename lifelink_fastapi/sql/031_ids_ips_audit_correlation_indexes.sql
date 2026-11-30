-- Targeted indexes for IDS/IPS rolling-window correlation.
-- These indexes cover the restricted denied-event queries used by IDS-03..IDS-11.
-- Apply through the normal reviewed migration process; no runtime DDL is performed.
BEGIN;

DO $index_guard$
DECLARE
    existing_index RECORD;
BEGIN
    FOR existing_index IN
        SELECT idx.relname AS index_name, i.indisvalid, i.indisready
        FROM pg_index i
        JOIN pg_class idx ON idx.oid = i.indexrelid
        JOIN pg_class tbl ON tbl.oid = i.indrelid
        JOIN pg_namespace n ON n.oid = tbl.relnamespace
        WHERE n.nspname = 'public'
          AND idx.relname IN (
              'ix_audit_events_denied_peer_time',
              'ix_audit_events_denied_actor_action_time'
          )
    LOOP
        IF NOT existing_index.indisvalid OR NOT existing_index.indisready THEN
            RAISE EXCEPTION
                'Existing IDS/IPS index % is invalid or not ready; reconcile it explicitly before migration 031',
                existing_index.index_name;
        END IF;
    END LOOP;
END;
$index_guard$;

CREATE INDEX IF NOT EXISTS ix_audit_events_denied_peer_time
    ON public.audit_events (ip_address, "timestamp" DESC)
    INCLUDE (actor_id, action)
    WHERE outcome = 'denied' AND ip_address IS NOT NULL;

CREATE INDEX IF NOT EXISTS ix_audit_events_denied_actor_action_time
    ON public.audit_events (actor_id, action, "timestamp" DESC)
    WHERE outcome = 'denied' AND actor_id IS NOT NULL;

COMMIT;
