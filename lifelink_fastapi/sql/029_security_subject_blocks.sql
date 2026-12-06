-- Application-level temporary access blocks for incident containment.
-- This does not disable or mutate the underlying Supabase Auth account.
BEGIN;

CREATE TABLE IF NOT EXISTS public.lifelink_security_subject_blocks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id UUID NOT NULL,
    blocked_until TIMESTAMPTZ NOT NULL,
    reason VARCHAR(500) NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at TIMESTAMPTZ,
    revoked_by VARCHAR(128),
    CONSTRAINT ck_lifelink_security_subject_block_reason
        CHECK (length(btrim(reason)) >= 5),
    CONSTRAINT ck_lifelink_security_subject_block_revocation_pair
        CHECK ((revoked_at IS NULL AND revoked_by IS NULL) OR
               (revoked_at IS NOT NULL AND revoked_by IS NOT NULL))
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_lifelink_security_subject_blocks_unrevoked_user
    ON public.lifelink_security_subject_blocks (user_id)
    WHERE revoked_at IS NULL;
CREATE INDEX IF NOT EXISTS ix_lifelink_security_subject_blocks_expiry
    ON public.lifelink_security_subject_blocks (blocked_until)
    WHERE revoked_at IS NULL;

ALTER TABLE public.lifelink_security_subject_blocks ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.lifelink_security_subject_blocks FROM PUBLIC;
DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.lifelink_security_subject_blocks FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.lifelink_security_subject_blocks FROM authenticated;
    END IF;
END;
$role_guard$;

-- The hosted Supabase service_role is granted runtime access. Local disposable
-- PostgreSQL setups may not define that provider-managed role.
DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE public.lifelink_security_subject_blocks TO service_role;
    END IF;
END;
$role_guard$;

COMMENT ON TABLE public.lifelink_security_subject_blocks IS
    'Temporary application-level access restrictions enforced by the authenticated API; not a Supabase Auth ban.';

COMMIT;
