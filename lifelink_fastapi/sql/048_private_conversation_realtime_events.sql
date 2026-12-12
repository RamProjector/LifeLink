-- Extend the existing private Realtime foundation from migrations 046-047.
-- Migration 046 already publishes message_created; this adds read, typing, and
-- access-revocation hints without modifying Supabase-managed table structure.
BEGIN;
DO $guard$
BEGIN
 IF to_regprocedure('realtime.send(jsonb,text,text,boolean)') IS NULL OR to_regclass('realtime.messages') IS NULL THEN
  RAISE EXCEPTION 'Supabase Realtime must be available before migration 048';
 END IF;
 IF to_regprocedure('lifelink_private.can_access_conversation(text)') IS NULL THEN
  RAISE EXCEPTION 'Migration 047 must be applied before migration 048';
 END IF;
END;
$guard$;

CREATE OR REPLACE FUNCTION lifelink_private.can_receive_conversation_broadcast(target_conversation_id text)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = ''
AS $function$
 SELECT COALESCE(
  lifelink_private.can_access_conversation(target_conversation_id)
  AND NOT EXISTS (
   SELECT 1 FROM public.conversation_blocks AS block
   WHERE block.conversation_id = target_conversation_id
    AND (block.blocker_id = (SELECT auth.uid())::text OR block.blocked_id = (SELECT auth.uid())::text)
  ), false
 );
$function$;

CREATE OR REPLACE FUNCTION lifelink_private.can_receive_conversation_access_event(target_conversation_id text)
RETURNS boolean LANGUAGE sql STABLE SECURITY DEFINER SET search_path = ''
AS $function$
 SELECT COALESCE(lifelink_private.can_access_conversation(target_conversation_id), false);
$function$;

ALTER FUNCTION lifelink_private.can_receive_conversation_broadcast(text) OWNER TO postgres;
ALTER FUNCTION lifelink_private.can_receive_conversation_access_event(text) OWNER TO postgres;
REVOKE ALL ON FUNCTION lifelink_private.can_receive_conversation_broadcast(text) FROM PUBLIC, anon, authenticated, service_role;
REVOKE ALL ON FUNCTION lifelink_private.can_receive_conversation_access_event(text) FROM PUBLIC, anon, authenticated, service_role;
GRANT EXECUTE ON FUNCTION lifelink_private.can_receive_conversation_broadcast(text) TO authenticated;
GRANT EXECUTE ON FUNCTION lifelink_private.can_receive_conversation_access_event(text) TO authenticated;

CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_read_state()
RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = ''
AS $function$
BEGIN
 PERFORM realtime.send(pg_catalog.jsonb_build_object(
  'conversation_id', NEW.conversation_id, 'user_id', NEW.user_id,
  'last_read_message_id', NEW.last_read_message_id, 'last_read_at', NEW.last_read_at
 ), 'read_state_changed', 'conversation:' || NEW.conversation_id, true);
 RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_typing_state()
RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = ''
AS $function$
DECLARE
 target_conversation_id text; target_user_id text; target_expires_at timestamptz; target_is_typing boolean;
BEGIN
 IF TG_OP = 'DELETE' THEN
  target_conversation_id := OLD.conversation_id; target_user_id := OLD.user_id;
  target_expires_at := OLD.expires_at; target_is_typing := false;
 ELSE
  target_conversation_id := NEW.conversation_id; target_user_id := NEW.user_id;
  target_expires_at := NEW.expires_at; target_is_typing := NEW.expires_at > pg_catalog.now();
 END IF;
 PERFORM realtime.send(pg_catalog.jsonb_build_object(
  'conversation_id', target_conversation_id, 'user_id', target_user_id,
  'is_typing', target_is_typing, 'expires_at', target_expires_at
 ), 'typing_changed', 'conversation:' || target_conversation_id, true);
 IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
 RETURN NEW;
END;
$function$;

CREATE OR REPLACE FUNCTION lifelink_private.broadcast_conversation_access_revoked()
RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER SET search_path = ''
AS $function$
BEGIN
 PERFORM realtime.send(pg_catalog.jsonb_build_object('conversation_id', NEW.conversation_id),
  'conversation_access_revoked', 'conversation-access:' || NEW.conversation_id, true);
 RETURN NEW;
END;
$function$;

ALTER FUNCTION lifelink_private.broadcast_conversation_read_state() OWNER TO postgres;
ALTER FUNCTION lifelink_private.broadcast_conversation_typing_state() OWNER TO postgres;
ALTER FUNCTION lifelink_private.broadcast_conversation_access_revoked() OWNER TO postgres;
REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_read_state() FROM PUBLIC, anon, authenticated, service_role;
REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_typing_state() FROM PUBLIC, anon, authenticated, service_role;
REVOKE ALL ON FUNCTION lifelink_private.broadcast_conversation_access_revoked() FROM PUBLIC, anon, authenticated, service_role;

DROP TRIGGER IF EXISTS trg_lifelink_conversation_read_state_broadcast ON public.conversation_read_states;
CREATE TRIGGER trg_lifelink_conversation_read_state_broadcast AFTER INSERT OR UPDATE ON public.conversation_read_states
FOR EACH ROW EXECUTE FUNCTION lifelink_private.broadcast_conversation_read_state();
DROP TRIGGER IF EXISTS trg_lifelink_conversation_typing_state_broadcast ON public.conversation_typing_states;
CREATE TRIGGER trg_lifelink_conversation_typing_state_broadcast AFTER INSERT OR UPDATE OR DELETE ON public.conversation_typing_states
FOR EACH ROW EXECUTE FUNCTION lifelink_private.broadcast_conversation_typing_state();
DROP TRIGGER IF EXISTS trg_lifelink_conversation_access_revoked_broadcast ON public.conversation_blocks;
CREATE TRIGGER trg_lifelink_conversation_access_revoked_broadcast AFTER INSERT ON public.conversation_blocks
FOR EACH ROW EXECUTE FUNCTION lifelink_private.broadcast_conversation_access_revoked();

-- Replace only the LifeLink policy from migration 047. Message creation remains
-- owned by migration 046, and both normal/access topics use participant checks.
DROP POLICY IF EXISTS lifelink_participants_receive_private_conversation_message_hints ON realtime.messages;
CREATE POLICY lifelink_participants_receive_private_conversation_message_hints ON realtime.messages
FOR SELECT TO authenticated USING (
 extension = 'broadcast' AND private IS TRUE AND topic = realtime.topic() AND (
  (event IN ('message_created','read_state_changed','typing_changed')
   AND topic LIKE 'conversation:%'
   AND lifelink_private.can_receive_conversation_broadcast(
    NULLIF(substring(topic FROM '^conversation:(.+)$'), '')
   ))
  OR
  (event = 'conversation_access_revoked' AND topic LIKE 'conversation-access:%'
   AND lifelink_private.can_receive_conversation_access_event(
    NULLIF(substring(topic FROM '^conversation-access:(.+)$'), '')
   ))
 )
);
COMMENT ON POLICY lifelink_participants_receive_private_conversation_message_hints ON realtime.messages IS
 'Participant-scoped private chat events; normal events stop after a block while revocation remains deliverable to both participants.';
COMMIT;
