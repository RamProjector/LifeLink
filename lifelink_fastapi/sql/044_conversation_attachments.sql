-- Private image attachments for participant-only LifeLink conversations.
-- Binary objects live in Supabase Storage; PostgreSQL stores metadata only.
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

CREATE OR REPLACE FUNCTION public.lifelink_can_delete_unregistered_attachment(target_storage_path text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $function$
    SELECT NOT EXISTS (
        SELECT 1
        FROM public.conversation_attachments a
        WHERE a.storage_path = target_storage_path
    );
$function$;

REVOKE ALL ON FUNCTION public.lifelink_can_delete_unregistered_attachment(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.lifelink_can_delete_unregistered_attachment(text) TO authenticated;

ALTER TABLE storage.objects ENABLE ROW LEVEL SECURITY;

INSERT INTO storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
VALUES (
    'lifelink-chat-attachments',
    'lifelink-chat-attachments',
    false,
    10485760,
    ARRAY['image/jpeg', 'image/png', 'image/webp']
)
ON CONFLICT (id) DO UPDATE
SET public = false,
    file_size_limit = 10485760,
    allowed_mime_types = ARRAY['image/jpeg', 'image/png', 'image/webp'];

DROP POLICY IF EXISTS lifelink_chat_attachments_select ON storage.objects;
DROP POLICY IF EXISTS lifelink_chat_attachments_insert ON storage.objects;
DROP POLICY IF EXISTS lifelink_chat_attachments_delete ON storage.objects;

DO $policies$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_policies
        WHERE schemaname = 'storage' AND tablename = 'objects'
          AND policyname = 'lifelink_chat_attachments_select'
    ) THEN
        CREATE POLICY lifelink_chat_attachments_select
            ON storage.objects FOR SELECT TO authenticated
            USING (
                bucket_id = 'lifelink-chat-attachments'
                AND array_length(storage.foldername(name), 1) = 2
                AND public.lifelink_can_access_conversation((storage.foldername(name))[1])
                AND (
                    (storage.foldername(name))[2] = auth.uid()::text
                    OR EXISTS (
                        SELECT 1
                        FROM public.conversation_attachments a
                        JOIN public.messages m ON m.attachment_id = a.id
                        WHERE a.storage_path = name
                          AND a.conversation_id = (storage.foldername(name))[1]
                          AND m.conversation_id = a.conversation_id
                    )
                )
            );
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_policies
        WHERE schemaname = 'storage' AND tablename = 'objects'
          AND policyname = 'lifelink_chat_attachments_insert'
    ) THEN
        CREATE POLICY lifelink_chat_attachments_insert
            ON storage.objects FOR INSERT TO authenticated
            WITH CHECK (
                bucket_id = 'lifelink-chat-attachments'
                AND array_length(storage.foldername(name), 1) = 2
                AND (storage.foldername(name))[2] = auth.uid()::text
                AND public.lifelink_can_access_conversation((storage.foldername(name))[1])
            );
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM pg_policies
        WHERE schemaname = 'storage' AND tablename = 'objects'
          AND policyname = 'lifelink_chat_attachments_delete'
    ) THEN
        CREATE POLICY lifelink_chat_attachments_delete
            ON storage.objects FOR DELETE TO authenticated
            USING (
                bucket_id = 'lifelink-chat-attachments'
                AND array_length(storage.foldername(name), 1) = 2
                AND (storage.foldername(name))[2] = auth.uid()::text
                AND public.lifelink_can_access_conversation((storage.foldername(name))[1])
                AND public.lifelink_can_delete_unregistered_attachment(name)
            );
    END IF;
END;
$policies$;

-- Restrictive guards also constrain any pre-existing broad Storage policies.
-- This prevents an unrelated permissive policy from exposing this private bucket.
DROP POLICY IF EXISTS lifelink_chat_attachments_select_guard ON storage.objects;
CREATE POLICY lifelink_chat_attachments_select_guard
    ON storage.objects AS RESTRICTIVE FOR SELECT
    USING (
        bucket_id <> 'lifelink-chat-attachments'
        OR (
            array_length(storage.foldername(name), 1) = 2
            AND public.lifelink_can_access_conversation((storage.foldername(name))[1])
                AND (
                    (storage.foldername(name))[2] = auth.uid()::text
                    OR EXISTS (
                        SELECT 1
                        FROM public.conversation_attachments a
                        JOIN public.messages m
                          ON m.attachment_id = a.id
                         AND m.conversation_id = a.conversation_id
                        WHERE a.storage_path = name
                          AND a.conversation_id = (storage.foldername(name))[1]
                    )
                )
        )
    );

DROP POLICY IF EXISTS lifelink_chat_attachments_insert_guard ON storage.objects;
CREATE POLICY lifelink_chat_attachments_insert_guard
    ON storage.objects AS RESTRICTIVE FOR INSERT
    WITH CHECK (
        bucket_id <> 'lifelink-chat-attachments'
        OR (
            array_length(storage.foldername(name), 1) = 2
            AND (storage.foldername(name))[2] = auth.uid()::text
            AND public.lifelink_can_access_conversation((storage.foldername(name))[1])
        )
    );

DROP POLICY IF EXISTS lifelink_chat_attachments_update_guard ON storage.objects;
CREATE POLICY lifelink_chat_attachments_update_guard
    ON storage.objects AS RESTRICTIVE FOR UPDATE
    USING (bucket_id <> 'lifelink-chat-attachments')
    WITH CHECK (bucket_id <> 'lifelink-chat-attachments');

DROP POLICY IF EXISTS lifelink_chat_attachments_delete_guard ON storage.objects;
CREATE POLICY lifelink_chat_attachments_delete_guard
    ON storage.objects AS RESTRICTIVE FOR DELETE
    USING (
        bucket_id <> 'lifelink-chat-attachments'
        OR (
            array_length(storage.foldername(name), 1) = 2
            AND (storage.foldername(name))[2] = auth.uid()::text
            AND public.lifelink_can_access_conversation((storage.foldername(name))[1])
            AND public.lifelink_can_delete_unregistered_attachment(name)
        )
    );

COMMENT ON TABLE public.conversation_attachments IS
    'Private conversation image metadata; image binaries are stored in the private Supabase Storage bucket.';

COMMIT;
