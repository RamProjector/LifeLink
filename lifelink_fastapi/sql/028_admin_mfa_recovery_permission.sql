-- Add a dedicated permission for the two-operator administrator MFA recovery write.
-- Keep this separate from alert management and role visibility permissions.
BEGIN;

INSERT INTO public.lifelink_permissions (permission_key, description)
VALUES (
    'security.mfa.recovery.approve',
    'Approve another administrator MFA recovery under the two-operator workflow'
)
ON CONFLICT (permission_key) DO NOTHING;

INSERT INTO public.lifelink_role_permissions (role_id, permission_id)
SELECT role_row.id, permission_row.id
FROM public.lifelink_roles AS role_row
JOIN public.lifelink_permissions AS permission_row
  ON permission_row.permission_key = 'security.mfa.recovery.approve'
WHERE role_row.role_key = 'admin'
ON CONFLICT DO NOTHING;

COMMIT;
