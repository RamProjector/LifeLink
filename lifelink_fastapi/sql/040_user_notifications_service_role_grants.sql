-- Limit the service_role table grants to the operations used by the inbox API.
REVOKE ALL ON TABLE public.lifelink_user_notifications FROM service_role;
GRANT SELECT, INSERT, UPDATE ON TABLE public.lifelink_user_notifications TO service_role;
