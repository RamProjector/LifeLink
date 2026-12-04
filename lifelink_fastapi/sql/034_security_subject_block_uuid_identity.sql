-- Normalize the temporary account restriction identity key to the Supabase Auth UUID type.
-- Migration 029 originally used varchar; all API paths and Auth identities use UUID.
-- Reject unexpected legacy identifiers instead of silently discarding or rewriting rows.
BEGIN;

DO $identity_type$
DECLARE
    current_type text;
BEGIN
    SELECT data_type INTO current_type
    FROM information_schema.columns
    WHERE table_schema = 'public'
      AND table_name = 'lifelink_security_subject_blocks'
      AND column_name = 'user_id';

    IF current_type IS NULL THEN
        RAISE EXCEPTION 'lifelink_security_subject_blocks.user_id is missing; reconcile migration 029 first';
    END IF;

    IF current_type = 'uuid' THEN
        RETURN;
    END IF;

    IF current_type <> 'character varying' THEN
        RAISE EXCEPTION 'lifelink_security_subject_blocks.user_id has unexpected type %', current_type;
    END IF;

    IF EXISTS (
        SELECT 1
        FROM public.lifelink_security_subject_blocks
        WHERE user_id !~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
    ) THEN
        RAISE EXCEPTION 'lifelink_security_subject_blocks contains non-UUID user identifiers; reconcile rows before migration 034';
    END IF;
END;
$identity_type$;

ALTER TABLE public.lifelink_security_subject_blocks
    ALTER COLUMN user_id TYPE UUID USING user_id::uuid;

COMMIT;
