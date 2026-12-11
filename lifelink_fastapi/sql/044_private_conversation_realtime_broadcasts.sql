BEGIN;

-- Keep conversation authorization helpers outside PostgREST-exposed schemas.
CREATE SCHEMA IF NOT EXISTS lifelink_private;
ALTER SCHEMA lifelink_private OWNER TO postgres;
REVOKE ALL ON SCHEMA lifelink_private FROM PUBLIC, anon;
GRANT USAGE ON SCHEMA lifelink_private TO authenticated;

DO $realtime_guard$
BEGIN
    IF to_regprocedure('realtime.send(jsonb,text,text,boolean)') IS NULL THEN
        RAISE EXCEPTION 'Supabase Realtime is required before applying migration 044';
    END IF;
    IF to_regclass('realtime.messages') IS NULL THEN
        RAISE EXCEPTION 'Supabase Realtime messages table is unavailable';
    END IF;
END;
$realtime_guard$;

CREATE OR REPLACE FUNCTION lifelink_private.can_receive_conversation_broadcast(p_topic text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $function$
    SELECT COALESCE(
        p_topic IS NOT NULL
        AND left(p_topic, 13) = 'conversation:'
        AND EXISTS (
            SELECT 1
            FROM public.conversations AS conversation
            LEFT JOIN public.donors AS donor
                ON donor.id = conversation.donor_id
            WHERE conversation.id = split_part(p_topic, ':', 2)
              AND (
                  conversation.requester_id = (SELECT auth.uid())::text
                  OR donor.user_id = (SELECT auth.uid())::text
              )
              AND NOT EXISTS (
                  SELECT 1
                  FROM public.conversation_blocks AS block
                  WHERE block.conversation_id = conversation.id
                    AND (
                        block.blocker_id = (SELECT auth.uid())::text
                        OR block.blocked_id = (SELECT auth.uid())::text
                    )
              )
        ),
        false
    );
$function$;

ALTER FUNCTION lifelink_private.can_receive_conversation_broadcast(text) OWNER TO postgres;
REVOKE ALL ON FUNCTION lifelink_private.can_receive_conversation_broadcast(text)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION lifelink_private.can_receive_conversation_broadcast(text)
    TO authenticated;

CREATE OR REPLACE FUNCTION lifelink_private.can_receive_conversation_access_event(p_topic text)
RETURNS boolean
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = ''
AS $function$
    SELECT COALESCE(
        p_topic IS NOT NULL
        AND left(p_topic, 20) = 'conversation-access:'
        AND EXISTS (
            SELECT 1
            FROM public.conversations AS conversation
            LEFT JOIN public.donors AS donor
                ON donor.id = conversation.donor_id
            WHERE conversation.id = split_part(p_topic, ':', 2)
              AND (
                  conversation.requester_id = (SELECT auth.uid())::text
                  OR donor.user_id = (SELECT auth.uid())::text
              )
        ),
        false
    );
$function$;

ALTER FUNCTION lifelink_private.can_receive_conversation_access_event(text) OWNER TO postgres;
REVOKE ALL ON FUNCTION lifelink_private.can_receive_conversation_access_event(text)
    FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION lifelink_private.can_receive_conversation_access_event(text)
    TO authenticated;


CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_message_created()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
    -- Never broadcast message bodies or contact details. Clients refetch through
    -- the participant-authorized FastAPI endpoint using the message ID only.
    PERFORM realtime.send(
        jsonb_build_object(
            'conversation_id', NEW.conversation_id,
            'message_id', NEW.id,
            'sender_id', NEW.sender_id,
            'created_at', NEW.created_at
        ),
        'message_created',
        'conversation:' || NEW.conversation_id,
        true
    );
    RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_read_state()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
    PERFORM realtime.send(
        jsonb_build_object(
            'conversation_id', NEW.conversation_id,
            'user_id', NEW.user_id,
            'last_read_message_id', NEW.last_read_message_id,
            'last_read_at', NEW.last_read_at
        ),
        'read_state_changed',
        'conversation:' || NEW.conversation_id,
        true
    );
    RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_typing_state()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
DECLARE
    target_conversation_id text;
    target_user_id text;
    target_expires_at timestamptz;
    target_is_typing boolean;
BEGIN
    IF TG_OP = 'DELETE' THEN
        target_conversation_id := OLD.conversation_id;
        target_user_id := OLD.user_id;
        target_expires_at := OLD.expires_at;
        target_is_typing := false;
    ELSE
        target_conversation_id := NEW.conversation_id;
        target_user_id := NEW.user_id;
        target_expires_at := NEW.expires_at;
        target_is_typing := NEW.expires_at > now();
    END IF;

    PERFORM realtime.send(
        jsonb_build_object(
            'conversation_id', target_conversation_id,
            'user_id', target_user_id,
            'is_typing', target_is_typing,
            'expires_at', target_expires_at
        ),
        'typing_changed',
        'conversation:' || target_conversation_id,
        true
    );

    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_access_revoked()
RETURNS trigger
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = ''
AS $function$
BEGIN
    PERFORM realtime.send(
        jsonb_build_object('conversation_id', NEW.conversation_id),
        'conversation_access_revoked',
        'conversation-access:' || NEW.conversation_id,
        true
    );
    RETURN NEW;
END;
$function$;

ALTER FUNCTION lifelink_private.broadcast_conversation_message_created() OWNER TO postgres;
ALTER FUNCTION lifelink_private.broadcast_conversation_read_state() OWNER TO postgres;
ALTER FUNCTION lifelink_private.broadcast_conversation_typing_state() OWNER TO postgres;
ALTER FUNCTION lifelink_private.broadcast_conversation_access_revoked() OWNER TO postgres;

REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_message_created() FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_read_state() FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_typing_state() FROM PUBLIC, anon, authenticated;
REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_access_revoked() FROM PUBLIC, anon, authenticated;

ALTER TABLE realtime.messages ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lifelink_conversation_participant_broadcast_read ON realtime.messages;
CREATE POLICY lifelink_conversation_participant_broadcast_read
ON realtime.messages
FOR SELECT
TO authenticated
USING (
    extension = 'broadcast'
    AND private IS TRUE
    AND (
        (
            event IN ('message_created', 'read_state_changed', 'typing_changed')
            AND lifelink_private.can_receive_conversation_broadcast(realtime.topic())
        )
        OR (
            event = 'conversation_access_revoked'
            AND lifelink_private.can_receive_conversation_access_event(realtime.topic())
        )
    )
);

DROP TRIGGER IF EXISTS trg_lifelink_conversation_message_broadcast ON public.messages;
CREATE TRIGGER trg_lifelink_conversation_message_broadcast
AFTER INSERT ON public.messages
FOR EACH ROW
EXECUTE FUNCTION lifelink_private.broadcast_conversation_message_created();

DROP TRIGGER IF EXISTS trg_lifelink_conversation_read_state_broadcast ON public.conversation_read_states;
CREATE TRIGGER trg_lifelink_conversation_read_state_broadcast
AFTER INSERT OR UPDATE ON public.conversation_read_states
FOR EACH ROW
EXECUTE FUNCTION lifelink_private.broadcast_conversation_read_state();

DROP TRIGGER IF EXISTS trg_lifelink_conversation_typing_state_broadcast ON public.conversation_typing_states;
CREATE TRIGGER trg_lifelink_conversation_typing_state_broadcast
AFTER INSERT OR UPDATE OR DELETE ON public.conversation_typing_states
FOR EACH ROW
EXECUTE FUNCTION lifelink_private.broadcast_conversation_typing_state();

DROP TRIGGER IF EXISTS trg_lifelink_conversation_access_revoked_broadcast ON public.conversation_blocks;
CREATE TRIGGER trg_lifelink_conversation_access_revoked_broadcast
AFTER INSERT ON public.conversation_blocks
FOR EACH ROW
EXECUTE FUNCTION lifelink_private.broadcast_conversation_access_revoked();

COMMENT ON POLICY lifelink_conversation_participant_broadcast_read ON realtime.messages IS
    'LifeLink private conversation broadcasts are readable only by active requester/donor participants who are not blocked.';

COMMIT;
