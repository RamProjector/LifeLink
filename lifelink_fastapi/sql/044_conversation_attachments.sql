-- Conversation attachment metadata only. Storage objects remain private and are
-- accessed through the JWT-verified Edge Function that issues short-lived URLs.
-- This deliberately avoids changing ownership or policies on Storage-managed tables.
BEGIN;

CREATE TABLE IF NOT EXISTS public.conversation_attachments (
    id VARCHAR(128) PRIMARY KEY,
    conversation_id VARCHAR(128) NOT NULL
        REFERENCES public.conversations(id) ON DELETE CASCADE,
    uploader_id VARCHAR(128) NOT NULL,
    storage_path VARCHAR(512) NOT NULL UNIQUE,
    file_name VARCHAR(160) NOT NULL,
    mime_type VARCHAR(80) NOT NULL
        CHECK (mime_type IN ('image/jpeg', 'image/png', 'image/webp')),
    size_bytes INTEGER NOT NULL
        CHECK (size_bytes > 0 AND size_bytes <= 10485760),
    sha256 VARCHAR(64) NOT NULL
        CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS ix_conversation_attachments_conversation_created
    ON public.conversation_attachments (conversation_id, created_at);

ALTER TABLE public.messages
    ADD COLUMN IF NOT EXISTS attachment_id VARCHAR(128)
    REFERENCES public.conversation_attachments(id) ON DELETE SET NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_messages_attachment_id
    ON public.messages (attachment_id)
    WHERE attachment_id IS NOT NULL;

ALTER TABLE public.conversation_attachments ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.conversation_attachments FROM PUBLIC;
DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.conversation_attachments FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.conversation_attachments FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.conversation_attachments TO service_role;
    END IF;
END;
$role_guard$;

CREATE OR REPLACE FUNCTION public.lifelink_can_access_conversation(target_conversation_id text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $function$
    SELECT EXISTS (
        SELECT 1
        FROM public.conversations c
        WHERE c.id = target_conversation_id
          AND (
              c.requester_id = auth.uid()::text
              OR EXISTS (
                  SELECT 1
                  FROM public.donors d
                  WHERE d.id = c.donor_id
                    AND COALESCE(d.user_id, d.id) = auth.uid()::text
              )
          )
    );
$function$;

REVOKE ALL ON FUNCTION public.lifelink_can_access_conversation(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.lifelink_can_access_conversation(text) TO authenticated;

COMMENT ON TABLE public.conversation_attachments IS
    'Private conversation image metadata; binaries are accessed through short-lived signed Storage URLs.';

COMMIT;
