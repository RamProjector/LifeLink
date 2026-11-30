-- Application-level temporary access blocks for incident containment.
-- This does not disable or mutate the underlying Supabase Auth account.
BEGIN;

CREATE TABLE IF NOT EXISTS lifelink_security_subject_blocks (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id VARCHAR(128) NOT NULL,
    blocked_until TIMESTAMPTZ NOT NULL,
    reason VARCHAR(500) NOT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at TIMESTAMPTZ,
    revoked_by VARCHAR(128),
    CHECK (length(btrim(reason)) >= 5),
    CHECK ((revoked_at IS NULL AND revoked_by IS NULL) OR
           (revoked_at IS NOT NULL AND revoked_by IS NOT NULL))
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_lifelink_security_subject_blocks_unrevoked_user
    ON lifelink_security_subject_blocks (user_id)
    WHERE revoked_at IS NULL;
CREATE INDEX IF NOT EXISTS ix_lifelink_security_subject_blocks_expiry
    ON lifelink_security_subject_blocks (blocked_until)
    WHERE revoked_at IS NULL;

ALTER TABLE lifelink_security_subject_blocks ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE lifelink_security_subject_blocks FROM PUBLIC;
DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE lifelink_security_subject_blocks FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE lifelink_security_subject_blocks FROM authenticated;
    END IF;
END;
$role_guard$;

-- The trusted API runtime uses the service role; client roles remain denied.
GRANT SELECT, INSERT, UPDATE ON TABLE lifelink_security_subject_blocks TO service_role;

COMMENT ON TABLE lifelink_security_subject_blocks IS
    'Temporary application-level access restrictions enforced by the authenticated API; not a Supabase Auth ban.';

COMMIT;
