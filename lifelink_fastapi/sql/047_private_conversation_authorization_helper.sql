-- Keep conversation participant authorization out of the exposed PostgREST schema.
-- The Edge Function performs its check with its server-only admin client; this
-- helper exists only for the private Realtime RLS policy.
BEGIN;

CREATE SCHEMA IF NOT EXISTS lifelink_private;
REVOKE ALL ON SCHEMA lifelink_private FROM PUBLIC, anon, authenticated, service_role;

CREATE OR REPLACE FUNCTION lifelink_private.can_access_conversation(target_conversation_id text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $function$
    SELECT EXISTS (
        SELECT 1
        FROM public.conversations AS conversation
        WHERE conversation.id = target_conversation_id
          AND (
              conversation.requester_id = auth.uid()::text
              OR EXISTS (
                  SELECT 1
                  FROM public.donors AS donor
                  WHERE donor.id = conversation.donor_id
                    AND COALESCE(donor.user_id, donor.id) = auth.uid()::text
              )
          )
    );
$function$;

ALTER FUNCTION lifelink_private.can_access_conversation(text) OWNER TO postgres;
REVOKE ALL ON FUNCTION lifelink_private.can_access_conversation(text)
    FROM PUBLIC, anon, authenticated, service_role;
GRANT USAGE ON SCHEMA lifelink_private TO authenticated;
GRANT EXECUTE ON FUNCTION lifelink_private.can_access_conversation(text) TO authenticated;

DROP POLICY IF EXISTS lifelink_participants_receive_private_conversation_message_hints
    ON realtime.messages;
CREATE POLICY lifelink_participants_receive_private_conversation_message_hints
    ON realtime.messages
    FOR SELECT
    TO authenticated
    USING (
        extension = 'broadcast'
        AND private IS TRUE
        AND topic = realtime.topic()
        AND topic LIKE 'conversation:%'
        AND lifelink_private.can_access_conversation(
            NULLIF(substring(topic FROM '^conversation:(.+)$'), '')
        )
    );

-- Dropping the old function removes its PUBLIC and authenticated EXECUTE grants.
DROP FUNCTION IF EXISTS public.lifelink_can_access_conversation(text);

COMMENT ON FUNCTION lifelink_private.can_access_conversation(text) IS
    'Private Realtime RLS helper. Not exposed through PostgREST; checks the JWT participant against the conversation.';

COMMIT;
