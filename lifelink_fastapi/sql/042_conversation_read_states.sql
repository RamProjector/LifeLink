-- Per-participant monotonic read cursors for private LifeLink conversations.
-- The FastAPI service mediates all reads and writes; mobile clients never access
-- this table directly through the Supabase Data API.
BEGIN;

CREATE TABLE IF NOT EXISTS public.conversation_read_states (
    id VARCHAR(128) PRIMARY KEY,
    conversation_id VARCHAR(128) NOT NULL
        REFERENCES public.conversations(id) ON DELETE CASCADE,
    user_id VARCHAR(128) NOT NULL,
    last_read_message_id VARCHAR(128) NOT NULL,
    last_read_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_conversation_read_states_conversation_user
        UNIQUE (conversation_id, user_id)
);

CREATE INDEX IF NOT EXISTS ix_conversation_read_states_user_conversation
    ON public.conversation_read_states (user_id, conversation_id);

ALTER TABLE public.conversation_read_states ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.conversation_read_states FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.conversation_read_states FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.conversation_read_states FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE ON TABLE public.conversation_read_states TO service_role;
    END IF;
END;
$role_guard$;

COMMENT ON TABLE public.conversation_read_states IS
    'Private per-participant read cursors for LifeLink conversations; accessed only through the authenticated FastAPI backend.';

COMMIT;
