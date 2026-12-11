-- Add leased, bounded retry scheduling for transient mobile FCM failures.
-- The ledger remains free of device tokens, message bodies and provider payloads.
BEGIN;

ALTER TABLE public.lifelink_push_delivery_outcomes
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ,
    ADD COLUMN IF NOT EXISTS claimed_until TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS ix_lifelink_push_delivery_outcomes_due
    ON public.lifelink_push_delivery_outcomes (next_attempt_at, delivery_id)
    WHERE state = 'transient_failure' AND next_attempt_at IS NOT NULL;

COMMENT ON COLUMN public.lifelink_push_delivery_outcomes.next_attempt_at IS
    'Next eligible retry time for transient FCM failures; NULL means no retry is scheduled.';
COMMENT ON COLUMN public.lifelink_push_delivery_outcomes.claimed_until IS
    'Short worker lease preventing concurrent API instances from retrying the same delivery.';

COMMIT;
