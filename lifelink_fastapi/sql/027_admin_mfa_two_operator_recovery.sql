-- Two-person approval ledger for administrator MFA recovery.
-- A recovery target cannot approve its own recovery; approvals are distinct Auth users,
-- expire after 24 hours, and are consumed by the target's AAL2 re-enrollment receipt.
BEGIN;
SET LOCAL search_path = public, pg_temp;

CREATE TABLE IF NOT EXISTS lifelink_admin_mfa_recovery_approvals (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    ticket_reference VARCHAR(64) NOT NULL
        CHECK (ticket_reference ~ '^[A-Za-z0-9][A-Za-z0-9._-]{2,63}$'),
    target_user_id UUID NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
    operator_user_id UUID NOT NULL REFERENCES auth.users(id) ON DELETE RESTRICT,
    approved_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    CONSTRAINT ck_lifelink_recovery_operator_not_target
        CHECK (operator_user_id <> target_user_id),
    CONSTRAINT ck_lifelink_recovery_expiry
        CHECK (expires_at > approved_at),
    CONSTRAINT uq_lifelink_recovery_operator_ticket
        UNIQUE (ticket_reference, target_user_id, operator_user_id)
);

ALTER TABLE lifelink_admin_mfa_recovery_approvals ENABLE ROW LEVEL SECURITY;

CREATE INDEX IF NOT EXISTS ix_lifelink_recovery_active_approvals
    ON public.lifelink_admin_mfa_recovery_approvals
       (ticket_reference, target_user_id, expires_at)
    WHERE consumed_at IS NULL;

COMMENT ON TABLE public.lifelink_admin_mfa_recovery_approvals IS
    'Two distinct allowlisted AAL2 operators approve administrator MFA recovery; approvals expire and are consumed once.';

REVOKE ALL ON TABLE public.lifelink_admin_mfa_recovery_approvals FROM PUBLIC;
DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.lifelink_admin_mfa_recovery_approvals FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.lifelink_admin_mfa_recovery_approvals FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE public.lifelink_admin_mfa_recovery_approvals TO service_role;
    END IF;
END;
$role_guard$;

COMMIT;
