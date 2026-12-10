-- Mark newly-created Auth users as requiring a verified phone.
-- Existing accounts are intentionally untouched so this additive rollout does not
-- lock legacy users out before they can complete their profile.
CREATE OR REPLACE FUNCTION public.lifelink_mark_phone_verification_required()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $$
BEGIN
    NEW.raw_app_meta_data :=
        COALESCE(NEW.raw_app_meta_data, '{}'::jsonb)
        || jsonb_build_object('lifelink_phone_verification_required', true);
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.lifelink_mark_phone_verification_required() FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS lifelink_require_phone_verification_on_signup ON auth.users;
CREATE TRIGGER lifelink_require_phone_verification_on_signup
BEFORE INSERT ON auth.users
FOR EACH ROW
EXECUTE FUNCTION public.lifelink_mark_phone_verification_required();

COMMENT ON FUNCTION public.lifelink_mark_phone_verification_required() IS
    'Sets a server-managed app_metadata flag so new LifeLink accounts must verify a phone before using application APIs.';
