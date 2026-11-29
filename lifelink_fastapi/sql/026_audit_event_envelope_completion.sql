-- Complete the append-only IDS/IPS audit envelope. This is additive and safe
-- for databases where migrations 011/017 were partially applied already.
ALTER TABLE audit_events
    ADD COLUMN IF NOT EXISTS log_id UUID,
    ADD COLUMN IF NOT EXISTS actions VARCHAR(16) NOT NULL DEFAULT 'OTHER',
    ADD COLUMN IF NOT EXISTS description TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS session_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS ip_address VARCHAR(64),
    ADD COLUMN IF NOT EXISTS timestamp TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS device_used VARCHAR(255) NOT NULL DEFAULT 'unknown',
    ADD COLUMN IF NOT EXISTS outcome VARCHAR(16) NOT NULL DEFAULT 'success',
    ADD COLUMN IF NOT EXISTS target_type VARCHAR(64),
    ADD COLUMN IF NOT EXISTS target_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(80);

UPDATE audit_events
SET log_id = COALESCE(log_id, gen_random_uuid()),
    timestamp = COALESCE(timestamp, created_at, now()),
    description = COALESCE(NULLIF(description, ''), replace(replace(action, '.', ' '), '_', ' ')),
    device_used = COALESCE(NULLIF(device_used, ''), 'unknown'),
    actions = CASE
        WHEN regexp_split_to_array(lower(COALESCE(action, '')), '[^a-z]+')
            && ARRAY['edit','edited','update','updated','patch','patched','change','changed','toggle','toggled',
                     'cancel','cancelled','expire','expired','fulfill','fulfilled','respond','response','presence',
                     'availability','broadcast','acknowledge','acknowledged','resolve','resolved'] THEN 'EDIT'
        WHEN regexp_split_to_array(lower(COALESCE(action, '')), '[^a-z]+')
            && ARRAY['delete','deleted','remove','removed','revoke','revoked','unsave','unsaved'] THEN 'DELETE'
        WHEN regexp_split_to_array(lower(COALESCE(action, '')), '[^a-z]+')
            && ARRAY['add','added','create','created','insert','inserted','request','requested','share','shared',
                     'send','sent','save','saved','block','blocked','report','reported'] THEN 'ADD'
        ELSE 'OTHER'
    END
WHERE log_id IS NULL
   OR timestamp IS NULL
   OR description = ''
   OR device_used = 'unknown'
   OR actions = 'OTHER';

ALTER TABLE audit_events
    ALTER COLUMN log_id SET DEFAULT gen_random_uuid(),
    ALTER COLUMN log_id SET NOT NULL,
    ALTER COLUMN actions SET DEFAULT 'OTHER',
    ALTER COLUMN actions SET NOT NULL,
    ALTER COLUMN description SET DEFAULT '',
    ALTER COLUMN description SET NOT NULL,
    ALTER COLUMN timestamp SET DEFAULT now(),
    ALTER COLUMN timestamp SET NOT NULL,
    ALTER COLUMN device_used SET DEFAULT 'unknown',
    ALTER COLUMN device_used SET NOT NULL,
    ALTER COLUMN outcome SET DEFAULT 'success',
    ALTER COLUMN outcome SET NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS ux_audit_events_log_id
    ON audit_events (log_id);
CREATE INDEX IF NOT EXISTS ix_audit_events_session_timestamp
    ON audit_events (session_id, timestamp DESC);
CREATE INDEX IF NOT EXISTS ix_audit_events_actor_timestamp
    ON audit_events (actor_id, timestamp DESC);

CREATE OR REPLACE FUNCTION lifelink_normalize_audit_event()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = public, pg_temp
AS $function$
DECLARE
    tokens text[];
BEGIN
    NEW.log_id := COALESCE(NEW.log_id, gen_random_uuid());
    NEW.created_at := COALESCE(NEW.created_at, now());
    NEW.timestamp := COALESCE(NEW.timestamp, NEW.created_at, now());
    NEW.description := COALESCE(NULLIF(NEW.description, ''), replace(replace(NEW.action, '.', ' '), '_', ' '));
    NEW.device_used := COALESCE(NULLIF(NEW.device_used, ''), 'unknown');
    tokens := regexp_split_to_array(lower(COALESCE(NEW.action, '')), '[^a-z]+');
    IF NEW.actions IS NULL OR NEW.actions = 'OTHER' THEN
        IF tokens && ARRAY[
            'edit','edited','update','updated','patch','patched','change','changed','toggle','toggled',
            'cancel','cancelled','expire','expired','fulfill','fulfilled','respond','response','presence',
            'availability','broadcast','acknowledge','acknowledged','resolve','resolved'
        ] THEN
            NEW.actions := 'EDIT';
        ELSIF tokens && ARRAY['delete','deleted','remove','removed','revoke','revoked','unsave','unsaved'] THEN
            NEW.actions := 'DELETE';
        ELSIF tokens && ARRAY[
            'add','added','create','created','insert','inserted','request','requested','share','shared',
            'send','sent','save','saved','block','blocked','report','reported'
        ] THEN
            NEW.actions := 'ADD';
        ELSE
            NEW.actions := 'OTHER';
        END IF;
    END IF;
    RETURN NEW;
END;
$function$;

DROP TRIGGER IF EXISTS trg_lifelink_normalize_audit_event ON audit_events;
CREATE TRIGGER trg_lifelink_normalize_audit_event
BEFORE INSERT ON audit_events
FOR EACH ROW
EXECUTE FUNCTION lifelink_normalize_audit_event();
