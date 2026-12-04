-- Close the direct PostgREST access gap for sensitive IDS/IPS state.
-- FastAPI remains the only application interface for these server-managed tables.
BEGIN;

ALTER TABLE public.lifelink_user_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.lifelink_security_alerts ENABLE ROW LEVEL SECURITY;

REVOKE ALL ON TABLE public.lifelink_user_sessions FROM PUBLIC;
REVOKE ALL ON TABLE public.lifelink_security_alerts FROM PUBLIC;
REVOKE ALL ON TABLE public.lifelink_roles FROM PUBLIC;
REVOKE ALL ON TABLE public.lifelink_permissions FROM PUBLIC;
REVOKE ALL ON TABLE public.lifelink_user_roles FROM PUBLIC;
REVOKE ALL ON TABLE public.lifelink_role_permissions FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.lifelink_user_sessions FROM anon;
        REVOKE ALL ON TABLE public.lifelink_security_alerts FROM anon;
        REVOKE ALL ON TABLE public.lifelink_roles FROM anon;
        REVOKE ALL ON TABLE public.lifelink_permissions FROM anon;
        REVOKE ALL ON TABLE public.lifelink_user_roles FROM anon;
        REVOKE ALL ON TABLE public.lifelink_role_permissions FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.lifelink_user_sessions FROM authenticated;
        REVOKE ALL ON TABLE public.lifelink_security_alerts FROM authenticated;
        REVOKE ALL ON TABLE public.lifelink_roles FROM authenticated;
        REVOKE ALL ON TABLE public.lifelink_permissions FROM authenticated;
        REVOKE ALL ON TABLE public.lifelink_user_roles FROM authenticated;
        REVOKE ALL ON TABLE public.lifelink_role_permissions FROM authenticated;
    END IF;
END;
$role_guard$;

COMMIT;
