-- Reconcile the shared rate-limit counter with the BigInteger ORM and SQL contract.
--
-- Migration 009 created window_start as BIGINT, but the live table was found
-- with an INTEGER column and without the cleanup index. Preserve all counter
-- rows while widening the type; this is safe for existing integer values.
-- A short lock timeout avoids holding up API traffic during a busy period.

SET LOCAL lock_timeout = '5s';

DO $migration$
DECLARE
    current_type text;
BEGIN
    IF to_regclass('public.rate_limit_counters') IS NULL THEN
        RAISE EXCEPTION
            'rate_limit_counters is missing; reconcile migration 009 before applying migration 035';
    END IF;

    SELECT data_type
      INTO current_type
      FROM information_schema.columns
     WHERE table_schema = 'public'
       AND table_name = 'rate_limit_counters'
       AND column_name = 'window_start';

    IF current_type = 'integer' THEN
        ALTER TABLE public.rate_limit_counters
            ALTER COLUMN window_start TYPE BIGINT
            USING window_start::BIGINT;
    ELSIF current_type IS DISTINCT FROM 'bigint' THEN
        RAISE EXCEPTION
            'Unexpected rate_limit_counters.window_start type: %',
            COALESCE(current_type, '<missing>');
    END IF;
END
$migration$;

CREATE INDEX IF NOT EXISTS ix_rate_limit_counters_window_start
    ON public.rate_limit_counters (window_start);
