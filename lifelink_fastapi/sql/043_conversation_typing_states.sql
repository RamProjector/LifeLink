-- Ephemeral participant typing presence. Expired leases are ignored and cleaned
-- opportunistically by the authenticated FastAPI service.
BEGIN;

CREATE TABLE IF NOT EXISTS public.conversation_typing_states (
    id VARCHAR(128) PRIMARY KEY,
    conversation_id VARCHAR(128) NOT NULL
        REFERENCES public.conversations(id) ON DELETE CASCADE,
    user_id VARCHAR(128) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_conversation_typing_states_conversation_user
        UNIQUE (conversation_id, user_id)
);

CREATE INDEX IF NOT EXISTS ix_conversation_typing_states_expires_at
    ON public.conversation_typing_states (expires_at);

ALTER TABLE public.conversation_typing_states ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public.conversation_typing_states FROM PUBLIC;

DO $role_guard$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        REVOKE ALL ON TABLE public.conversation_typing_states FROM anon;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        REVOKE ALL ON TABLE public.conversation_typing_states FROM authenticated;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'service_role') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.conversation_typing_states TO service_role;
    END IF;
END;
$role_guard$;

COMMENT ON TABLE public.conversation_typing_states IS
    'Short-lived LifeLink conversation typing leases; stale leases expire automatically.';

COMMIT;
