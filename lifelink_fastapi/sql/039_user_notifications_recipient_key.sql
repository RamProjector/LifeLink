-- Notification IDs are stable per event, but one event can notify many accounts.
-- Make the recipient part of the primary key so each account gets its own row.
BEGIN;
ALTER TABLE public.lifelink_user_notifications
    DROP CONSTRAINT IF EXISTS lifelink_user_notifications_pkey;
ALTER TABLE public.lifelink_user_notifications
    ADD CONSTRAINT lifelink_user_notifications_pkey
    PRIMARY KEY (recipient_user_id, id);
COMMIT;
