-- Targeted indexes for IDS/IPS rolling-window correlation.
-- These indexes cover the restricted denied-event queries used by IDS-03..IDS-11.
-- Apply through the normal reviewed migration process; no runtime DDL is performed.
BEGIN;

DO $index_guard$
DECLARE
    expected RECORD;
    actual RECORD;
BEGIN
    FOR expected IN
        SELECT *
        FROM (VALUES
            ('ix_audit_events_denied_peer_time',
             ARRAY['ip_address', 'timestamp']::text[],
             ARRAY['actor_id', 'action']::text[],
             ARRAY[0, 3]::smallint[],
             'outcome=''denied''andip_addressisnotnull'),
            ('ix_audit_events_denied_actor_action_time',
             ARRAY['actor_id', 'action', 'timestamp']::text[],
             ARRAY[]::text[],
             ARRAY[0, 0, 3]::smallint[],
             'outcome=''denied''andactor_idisnotnull')
        ) AS definitions(index_name, key_columns, include_columns, key_sort_options, predicate)
    LOOP
        SELECT
            tbl.oid AS table_oid,
            i.indisvalid,
            i.indisready,
            am.amname AS access_method,
            i.indisunique,
            ARRAY(
                SELECT a.attname::text
                FROM unnest(i.indkey::smallint[]) WITH ORDINALITY AS key_column(attnum, ordinal)
                JOIN pg_attribute a
                  ON a.attrelid = tbl.oid AND a.attnum = key_column.attnum
                WHERE key_column.ordinal <= i.indnkeyatts
                ORDER BY key_column.ordinal
            ) AS key_columns,
            ARRAY(
                SELECT i.indoption[key_column.ordinal - 1]::smallint
                FROM unnest(i.indkey::smallint[]) WITH ORDINALITY AS key_column(attnum, ordinal)
                WHERE key_column.ordinal <= i.indnkeyatts
                ORDER BY key_column.ordinal
            ) AS key_sort_options,
            ARRAY(
                SELECT a.attname::text
                FROM unnest(i.indkey::smallint[]) WITH ORDINALITY AS key_column(attnum, ordinal)
                JOIN pg_attribute a
                  ON a.attrelid = tbl.oid AND a.attnum = key_column.attnum
                WHERE key_column.ordinal > i.indnkeyatts
                ORDER BY key_column.ordinal
            ) AS include_columns,
            regexp_replace(
                regexp_replace(
                    lower(pg_get_expr(i.indpred, i.indrelid)),
                    '::text', '', 'g'
                ),
                '[()[:space:]]', '', 'g'
            ) AS predicate
        INTO actual
        FROM pg_class idx
        JOIN pg_index i ON i.indexrelid = idx.oid
        JOIN pg_am am ON am.oid = idx.relam
        JOIN pg_class tbl ON tbl.oid = i.indrelid
        JOIN pg_namespace n ON n.oid = tbl.relnamespace
        WHERE n.nspname = 'public' AND idx.relname = expected.index_name;

        IF FOUND AND (
            actual.table_oid <> 'public.audit_events'::regclass::oid
            OR NOT actual.indisvalid OR NOT actual.indisready
            OR actual.access_method IS DISTINCT FROM 'btree'
            OR actual.indisunique IS DISTINCT FROM FALSE
            OR actual.key_columns IS DISTINCT FROM expected.key_columns
            OR actual.key_sort_options IS DISTINCT FROM expected.key_sort_options
            OR actual.include_columns IS DISTINCT FROM expected.include_columns
            OR actual.predicate IS DISTINCT FROM expected.predicate
        ) THEN
            RAISE EXCEPTION
                'Existing IDS/IPS index % has an unexpected table, access method, uniqueness, key order, sort direction, INCLUDE, or predicate definition; reconcile it explicitly before migration 031',
                expected.index_name;
        END IF;
    END LOOP;
END;
$index_guard$;

CREATE INDEX IF NOT EXISTS ix_audit_events_denied_peer_time
    ON public.audit_events (ip_address, "timestamp" DESC)
    INCLUDE (actor_id, action)
    WHERE outcome = 'denied' AND ip_address IS NOT NULL;

CREATE INDEX IF NOT EXISTS ix_audit_events_denied_actor_action_time
    ON public.audit_events (actor_id, action, "timestamp" DESC)
    WHERE outcome = 'denied' AND actor_id IS NOT NULL;

COMMIT;
