-- Keep administrator restrictions distinct from voluntary donor enrollment.
-- Existing accounts are unrestricted by default; this migration does not change
-- their current can_donate values or donor profile records.
BEGIN;

ALTER TABLE public.lifelink_profiles
    ADD COLUMN IF NOT EXISTS donor_access_restricted BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN public.lifelink_profiles.donor_access_restricted IS
    'Administrator-managed restriction; donor self-enrollment cannot override it.';

COMMIT;
