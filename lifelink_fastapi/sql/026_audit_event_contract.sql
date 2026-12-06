-- Canonical IDS/IPS audit envelope for existing LifeLink audit events.
-- Backfills historical rows without copying raw User-Agent or untrusted forwarded-IP data.
BEGIN;
SET LOCAL search_path = public, pg_temp;

DO $dependency$
BEGIN
    IF to_regclass('public.audit_events') IS NULL THEN
        RAISE EXCEPTION 'audit_events must exist before migration 026';
    END IF;
END;
$dependency$;

ALTER TABLE public.audit_events
    ADD COLUMN IF NOT EXISTS log_id UUID,
    ADD COLUMN IF NOT EXISTS actions VARCHAR(16),
    ADD COLUMN IF NOT EXISTS description TEXT,
    ADD COLUMN IF NOT EXISTS session_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS ip_address VARCHAR(64),
    ADD COLUMN IF NOT EXISTS "timestamp" TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS device_used VARCHAR(255),
    ADD COLUMN IF NOT EXISTS outcome VARCHAR(16),
    ADD COLUMN IF NOT EXISTS target_type VARCHAR(64),
    ADD COLUMN IF NOT EXISTS target_id VARCHAR(128),
    ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(80);

UPDATE public.audit_events
SET
    log_id = COALESCE(log_id, gen_random_uuid()),
    actions = CASE
        -- Migration 017 populated legacy rows with the placeholder OTHER.
        -- Reclassify that placeholder from the original action.
        WHEN actions IS NULL OR actions = 'OTHER' THEN CASE
            WHEN regexp_split_to_array(lower(action), '[^a-z]+') && ARRAY[
                'view','viewed','read','listed','retrieved','fetched','opened'
            ]::text[] THEN 'OTHER'
            WHEN regexp_split_to_array(lower(action), '[^a-z]+') && ARRAY[
                'edit','edited','update','updated','patch','patched','change','changed','toggle','toggled',
                'cancel','cancelled','expire','expired','fulfill','fulfilled','respond','response','presence',
                'availability','broadcast','suspend','suspended','unsuspend','unsuspended',
                'acknowledge','acknowledged','resolve','resolved'
            ]::text[] THEN 'EDIT'
            WHEN regexp_split_to_array(lower(action), '[^a-z]+') && ARRAY[
                'delete','deleted','remove','removed','revoke','revoked','unsave','unsaved'
            ]::text[] THEN 'DELETE'
            WHEN regexp_split_to_array(lower(action), '[^a-z]+') && ARRAY[
                'add','added','create','created','insert','inserted','request','requested','share','shared',
                'send','sent','save','saved','block','blocked','report','reported','assign','assigned',
                'enroll','enrolled','enrollment'
            ]::text[] THEN 'ADD'
            ELSE 'OTHER'
        END
        ELSE actions
    END,
    description = COALESCE(NULLIF(description, ''), left(replace(replace(action, '.', ' '), '_', ' '), 500)),
    session_id = COALESCE(session_id, NULLIF(metadata->>'session_id', '')),
    "timestamp" = COALESCE("timestamp", created_at),
    -- Historical User-Agent strings are deliberately not copied into this field.
    device_used = COALESCE(NULLIF(device_used, ''), 'unknown'),
    outcome = COALESCE(NULLIF(outcome, ''), CASE
        WHEN lower(action) LIKE '%denied%' THEN 'denied'
        WHEN lower(action) LIKE '%failed%' OR lower(action) LIKE '%error%' OR lower(action) LIKE '%rejected%' THEN 'failed'
        ELSE 'success'
    END),
    target_type = COALESCE(target_type, CASE
        WHEN request_id IS NOT NULL THEN 'request'
        WHEN donor_id IS NOT NULL THEN 'donor'
        ELSE NULL
    END),
    target_id = COALESCE(target_id, request_id, donor_id),
    correlation_id = COALESCE(correlation_id, NULLIF(metadata->>'correlation_id', ''));

ALTER TABLE public.audit_events
    ALTER COLUMN log_id SET DEFAULT gen_random_uuid(),
    ALTER COLUMN log_id SET NOT NULL,
    ALTER COLUMN actions SET DEFAULT 'OTHER',
    ALTER COLUMN actions SET NOT NULL,
    ALTER COLUMN description SET DEFAULT '',
    ALTER COLUMN description SET NOT NULL,
    ALTER COLUMN "timestamp" SET DEFAULT now(),
    ALTER COLUMN "timestamp" SET NOT NULL,
    ALTER COLUMN device_used SET DEFAULT 'unknown',
    ALTER COLUMN device_used SET NOT NULL,
    ALTER COLUMN outcome SET DEFAULT 'success',
    ALTER COLUMN outcome SET NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS ux_audit_events_log_id
    ON public.audit_events (log_id);
CREATE INDEX IF NOT EXISTS ix_audit_events_actions_timestamp
    ON public.audit_events (actions, "timestamp" DESC);
CREATE INDEX IF NOT EXISTS ix_audit_events_session_id
    ON public.audit_events (session_id)
    WHERE session_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS ix_audit_events_correlation_id
    ON public.audit_events (correlation_id)
    WHERE correlation_id IS NOT NULL;

DO $constraints$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_audit_events_actions'
          AND conrelid = 'public.audit_events'::regclass
    ) THEN
        ALTER TABLE public.audit_events
            ADD CONSTRAINT ck_audit_events_actions
            CHECK (actions IN ('ADD', 'EDIT', 'DELETE', 'OTHER'));
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'ck_audit_events_outcome'
          AND conrelid = 'public.audit_events'::regclass
    ) THEN
        ALTER TABLE public.audit_events
            ADD CONSTRAINT ck_audit_events_outcome
            CHECK (outcome IN ('success', 'denied', 'failed', 'error'));
    END IF;
END;
$constraints$;

ALTER TABLE public.audit_events ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.audit_events FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.audit_events FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.audit_events FROM authenticated;
    END IF;
END;
$role_guard$;

CREATE OR REPLACE FUNCTION public.lifelink_normalize_audit_event()
RETURNS trigger
LANGUAGE plpgsql
SET search_path = public, pg_temp
AS $function$
DECLARE
    tokens text[];
BEGIN
    NEW.log_id := COALESCE(NEW.log_id, gen_random_uuid());
    NEW.created_at := COALESCE(NEW.created_at, now());
    NEW."timestamp" := COALESCE(NEW."timestamp", NEW.created_at, now());
    NEW.description := COALESCE(
        NULLIF(NEW.description, ''),
        left(replace(replace(NEW.action, '.', ' '), '_', ' '), 500)
    );
    NEW.device_used := COALESCE(NULLIF(NEW.device_used, ''), 'unknown');
    tokens := regexp_split_to_array(lower(COALESCE(NEW.action, '')), '[^a-z]+');
    IF NEW.outcome IS NULL OR NEW.outcome IN ('', 'success') THEN
        IF tokens && ARRAY['denied'] THEN
            NEW.outcome := 'denied';
        ELSIF tokens && ARRAY['failed','failure','error','rejected'] THEN
            NEW.outcome := 'failed';
        ELSE
            NEW.outcome := 'success';
        END IF;
    END IF;
    NEW.target_type := COALESCE(
        NEW.target_type,
        CASE WHEN NEW.request_id IS NOT NULL THEN 'request'
             WHEN NEW.donor_id IS NOT NULL THEN 'donor'
             ELSE NULL END
    );
    NEW.target_id := COALESCE(NEW.target_id, NEW.request_id, NEW.donor_id);
    IF NEW.actions IS NULL OR NEW.actions = 'OTHER' THEN
        IF tokens && ARRAY['view','viewed','read','listed','retrieved','fetched','opened'] THEN
            NEW.actions := 'OTHER';
        ELSIF tokens && ARRAY[
            'edit','edited','update','updated','patch','patched','change','changed','toggle','toggled',
            'cancel','cancelled','expire','expired','fulfill','fulfilled','respond','response','presence',
            'availability','broadcast','suspend','suspended','unsuspend','unsuspended',
            'acknowledge','acknowledged','resolve','resolved'
        ] THEN
            NEW.actions := 'EDIT';
        ELSIF tokens && ARRAY['delete','deleted','remove','removed','revoke','revoked','unsave','unsaved'] THEN
            NEW.actions := 'DELETE';
        ELSIF tokens && ARRAY[
            'add','added','create','created','insert','inserted','request','requested','share','shared',
            'send','sent','save','saved','block','blocked','report','reported','assign','assigned',
            'enroll','enrolled','enrollment'
        ] THEN
            NEW.actions := 'ADD';
        ELSE
            NEW.actions := 'OTHER';
        END IF;
    END IF;
    RETURN NEW;
END;
$function$;

DROP TRIGGER IF EXISTS trg_lifelink_normalize_audit_event ON public.audit_events;
CREATE TRIGGER trg_lifelink_normalize_audit_event
BEFORE INSERT ON public.audit_events
FOR EACH ROW
EXECUTE FUNCTION public.lifelink_normalize_audit_event();

COMMIT;
