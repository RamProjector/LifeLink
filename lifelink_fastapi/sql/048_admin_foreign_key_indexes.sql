-- Cover the three uncovered foreign keys used by admin MFA recovery
-- and notification-delivery cleanup/join paths.
-- Existing same-named indexes are validated before IF NOT EXISTS can accept them.
BEGIN;

DO $index_guard$
DECLARE
    expected RECORD;
    actual RECORD;
BEGIN
    FOR expected IN
        SELECT *
        FROM (VALUES
            ('ix_lifelink_admin_mfa_recovery_approvals_operator_user_id',
             'lifelink_admin_mfa_recovery_approvals', 'operator_user_id'),
            ('ix_lifelink_admin_mfa_recovery_approvals_target_user_id',
             'lifelink_admin_mfa_recovery_approvals', 'target_user_id'),
            ('ix_lifelink_admin_notification_deliveries_subscription_id',
             'lifelink_admin_notification_deliveries', 'subscription_id')
        ) AS definitions(index_name, table_name, column_name)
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
            i.indnkeyatts,
            i.indnatts,
            i.indpred IS NULL AS has_no_predicate
        INTO actual
        FROM pg_class idx
        JOIN pg_index i ON i.indexrelid = idx.oid
        JOIN pg_am am ON am.oid = idx.relam
        JOIN pg_class tbl ON tbl.oid = i.indrelid
        JOIN pg_namespace n ON n.oid = tbl.relnamespace
        WHERE n.nspname = 'public' AND idx.relname = expected.index_name;

        IF FOUND AND (
            actual.table_oid <> format('public.%I', expected.table_name)::regclass::oid
            OR NOT actual.indisvalid OR NOT actual.indisready
            OR actual.access_method IS DISTINCT FROM 'btree'
            OR actual.indisunique IS DISTINCT FROM FALSE
            OR actual.key_columns IS DISTINCT FROM ARRAY[expected.column_name]::text[]
            OR actual.indnkeyatts <> 1
            OR actual.indnatts <> 1
            OR NOT actual.has_no_predicate
        ) THEN
            RAISE EXCEPTION
                'Existing foreign-key index % has an unexpected table, access method, uniqueness, key, or predicate; reconcile it explicitly before migration 048',
                expected.index_name;
        END IF;
    END LOOP;
END;
$index_guard$;

CREATE INDEX IF NOT EXISTS ix_lifelink_admin_mfa_recovery_approvals_operator_user_id
    ON public.lifelink_admin_mfa_recovery_approvals (operator_user_id);
CREATE INDEX IF NOT EXISTS ix_lifelink_admin_mfa_recovery_approvals_target_user_id
    ON public.lifelink_admin_mfa_recovery_approvals (target_user_id);
CREATE INDEX IF NOT EXISTS ix_lifelink_admin_notification_deliveries_subscription_id
    ON public.lifelink_admin_notification_deliveries (subscription_id);

COMMIT;
