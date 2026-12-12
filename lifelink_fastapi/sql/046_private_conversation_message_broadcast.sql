-- Publish private, identifier-only hints when a canonical FastAPI chat message
-- commits. The message body and attachment metadata remain available only through
-- the participant-authorized FastAPI history endpoint.
BEGIN;

CREATE SCHEMA IF NOT EXISTS lifelink_private;
REVOKE ALL ON SCHEMA lifelink_private FROM PUBLIC, anon, authenticated, service_role;

CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_message_created()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
    PERFORM realtime.send(
        pg_catalog.jsonb_build_object(
            'conversation_id', NEW.conversation_id,
            'message_id', NEW.id
        ),
        'message_created',
        'conversation:' || NEW.conversation_id,
        true
    );
    RETURN NEW;
END;
$function$;

ALTER FUNCTION lifelink_private.broadcast_conversation_message_created() OWNER TO postgres;
REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_message_created()
    FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS trg_lifelink_private_message_broadcast ON public.messages;
CREATE TRIGGER trg_lifelink_private_message_broadcast
    AFTER INSERT ON public.messages
    FOR EACH ROW
    EXECUTE FUNCTION lifelink_private.broadcast_conversation_message_created();

ALTER TABLE realtime.messages ENABLE ROW LEVEL SECURITY;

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
        AND public.lifelink_can_access_conversation(
            NULLIF(substring(topic FROM '^conversation:(.+)
    );

COMMENT ON FUNCTION lifelink_private.broadcast_conversation_message_created() IS
    'Broadcasts only conversation_id and message_id to a private participant-authorized channel after a message insert.';

COMMIT;
), '')
        )
    );

COMMENT ON FUNCTION lifelink_private.broadcast_conversation_message_created() IS
    'Broadcasts only conversation_id and message_id to a private participant-authorized channel after a message insert.';

COMMIT;
