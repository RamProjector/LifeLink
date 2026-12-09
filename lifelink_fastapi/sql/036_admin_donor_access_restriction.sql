-- Persist administrator donor restrictions independently of audit-log queries.
-- On first installation, recover the latest explicit administrator capability
-- decision where the historical audit envelope identifies the target account.
-- Ordinary donor opt-out is not inferred from can_donate=false; only admin.user.update
-- events are used. Once installed, later replays never overwrite the persisted flag.
BEGIN;
SET LOCAL search_path = public, pg_temp;

DO $migration$
DECLARE
    restriction_column_exists BOOLEAN;
    restriction_type TEXT;
    restriction_nullable TEXT;
    restriction_default TEXT;
    audit_column_count INTEGER;
    unmapped_admin_event_count INTEGER;
BEGIN
    IF to_regclass('public.lifelink_profiles') IS NULL THEN
        RAISE EXCEPTION 'lifelink_profiles must exist before migration 036';
    END IF;
    IF to_regclass('public.audit_events') IS NULL THEN
        RAISE EXCEPTION 'audit_events must exist before migration 036';
    END IF;

    SELECT count(*)
    INTO audit_column_count
    FROM information_schema.columns
    WHERE table_schema = 'public'
      AND table_name = 'audit_events'
      AND column_name IN ('action', 'target_type', 'target_id', 'metadata', 'timestamp');
    IF audit_column_count <> 5 THEN
        RAISE EXCEPTION 'audit_events is missing the target/action/metadata columns required by migration 036';
    END IF;

    SELECT EXISTS (
        SELECT 1
        FROM information_schema.columns
        WHERE table_schema = 'public'
          AND table_name = 'lifelink_profiles'
          AND column_name = 'donor_access_restricted'
    )
    INTO restriction_column_exists;

    IF NOT restriction_column_exists THEN
        SELECT count(*)
        INTO unmapped_admin_event_count
        FROM public.audit_events
        WHERE action = 'admin.user.update'
          AND metadata->'after'->>'can_donate' IN ('true', 'false')
          AND (target_type IS DISTINCT FROM 'user' OR target_id IS NULL);
        IF unmapped_admin_event_count > 0 THEN
            RAISE EXCEPTION
                'cannot safely map % historical admin.user.update donor-capability events to profile accounts; reconcile audit targets before migration 036',
                unmapped_admin_event_count;
        END IF;

        ALTER TABLE public.lifelink_profiles
            ADD COLUMN donor_access_restricted BOOLEAN NOT NULL DEFAULT FALSE;

        WITH latest_admin_capability AS (
            SELECT DISTINCT ON (target_id)
                target_id,
                metadata->'after'->>'can_donate' AS can_donate
            FROM public.audit_events
            WHERE action = 'admin.user.update'
              AND target_type = 'user'
              AND target_id IS NOT NULL
              AND metadata->'after'->>'can_donate' IN ('true', 'false')
            ORDER BY target_id, "timestamp" DESC NULLS LAST, id DESC
        )
        UPDATE public.lifelink_profiles AS profile
        SET donor_access_restricted = (latest.can_donate = 'false')
        FROM latest_admin_capability AS latest
        WHERE profile.user_id = latest.target_id;
    END IF;

    SELECT data_type, is_nullable, column_default
    INTO restriction_type, restriction_nullable, restriction_default
    FROM information_schema.columns
    WHERE table_schema = 'public'
      AND table_name = 'lifelink_profiles'
      AND column_name = 'donor_access_restricted';

    IF restriction_type IS DISTINCT FROM 'boolean'
       OR restriction_nullable IS DISTINCT FROM 'NO'
       OR restriction_default IS NULL
       OR lower(regexp_replace(restriction_default, '[() ]', '', 'g')) NOT IN ('false', 'false::boolean') THEN
        RAISE EXCEPTION
            'lifelink_profiles.donor_access_restricted must be BOOLEAN NOT NULL DEFAULT FALSE';
    END IF;
END;
$migration$;

COMMENT ON COLUMN public.lifelink_profiles.donor_access_restricted IS
    'Administrator-managed restriction; initialized from the latest explicit admin.user.update decision when available.';

COMMIT;
