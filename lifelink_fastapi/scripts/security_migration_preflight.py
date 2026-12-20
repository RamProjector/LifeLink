#!/usr/bin/env python3
"""Read-only preflight for LifeLink security migrations 021-034 and 042-048.

Usage (from lifelink_fastapi):
    LIFELINK_DATABASE_URL='postgresql+asyncpg://...' python scripts/security_migration_preflight.py

The command opens a read-only transaction, inspects catalog metadata and selected
RBAC counts, and prints JSON. It never applies migrations or prints the DSN.
"""
from __future__ import annotations

import asyncio
import json
import os
import sys
from typing import Any
from urllib.parse import parse_qsl, quote, unquote, urlencode, urlsplit, urlunsplit

from sqlalchemy import text
from sqlalchemy.ext.asyncio import create_async_engine

CATALOG_SQL = text("""
SELECT
  COALESCE((SELECT array_agg(table_name::text ORDER BY table_name)
    FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE'), ARRAY[]::text[]) AS tables,
  COALESCE((SELECT array_agg(table_name || '.' || column_name ORDER BY table_name, column_name)
    FROM information_schema.columns WHERE table_schema = 'public'), ARRAY[]::text[]) AS columns,
  COALESCE((SELECT array_agg(table_name || '.' || column_name || '.' || data_type
      ORDER BY table_name, column_name)
    FROM information_schema.columns WHERE table_schema = 'public'), ARRAY[]::text[]) AS column_types,
  COALESCE((SELECT count(*)::bigint FROM (
      SELECT log_id FROM public.audit_events
      WHERE log_id IS NOT NULL GROUP BY log_id HAVING count(*) > 1
    ) duplicate_ids), 0) AS audit_duplicate_log_ids,
  COALESCE((SELECT count(*)::bigint FROM public.audit_events
    WHERE actions IS NOT NULL AND actions NOT IN ('ADD', 'EDIT', 'DELETE', 'OTHER')),
    0) AS audit_invalid_actions,
  COALESCE((SELECT count(*)::bigint FROM public.audit_events
    WHERE outcome IS NOT NULL AND outcome NOT IN ('success', 'denied', 'failed', 'error')),
    0) AS audit_invalid_outcomes,
  COALESCE((SELECT array_agg(indexname::text ORDER BY indexname)
    FROM pg_indexes WHERE schemaname = 'public'), ARRAY[]::text[]) AS indexes,
  COALESCE((SELECT array_agg(idx.relname::text ORDER BY idx.relname)
    FROM pg_index i
    JOIN pg_class idx ON idx.oid = i.indexrelid
    JOIN pg_class tbl ON tbl.oid = i.indrelid
    JOIN pg_namespace n ON n.oid = tbl.relnamespace
    WHERE n.nspname = 'public' AND i.indisvalid AND i.indisready),
    ARRAY[]::text[]) AS valid_ready_indexes,
  COALESCE((SELECT array_agg(c.relname::text ORDER BY c.relname)
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relrowsecurity), ARRAY[]::text[]) AS rls_tables,
  COALESCE((SELECT c.relrowsecurity
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'storage' AND c.relname = 'objects' AND c.relkind = 'r'), false) AS storage_objects_rls,
  COALESCE((SELECT array_agg(policyname::text ORDER BY policyname) FROM pg_policies
    WHERE schemaname = 'storage' AND tablename = 'objects'
      AND policyname IN (
        'lifelink_chat_attachments_select',
        'lifelink_chat_attachments_insert',
        'lifelink_chat_attachments_delete',
        'lifelink_chat_attachments_select_guard',
        'lifelink_chat_attachments_insert_guard',
        'lifelink_chat_attachments_update_guard',
        'lifelink_chat_attachments_delete_guard'
      )), ARRAY[]::text[]) AS chat_storage_policies,
  COALESCE((SELECT array_agg(c.relname::text ORDER BY c.relname)
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND c.relkind = 'S'), ARRAY[]::text[]) AS sequences,
  COALESCE((SELECT array_agg(c.relname || '.' || acl.privilege_type
      ORDER BY c.relname, acl.privilege_type)
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    CROSS JOIN LATERAL aclexplode(COALESCE(c.relacl, acldefault('r', c.relowner))) acl
    LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
    WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
      AND (acl.grantee = 0 OR grantee.rolname IN ('anon', 'authenticated'))
      AND c.relname = 'lifelink_admin_push_worker_heartbeats'),
    ARRAY[]::text[]) AS client_worker_table_privileges,
  COALESCE((SELECT array_agg(c.relname || '.' || acl.privilege_type
      ORDER BY c.relname, acl.privilege_type)
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
    CROSS JOIN LATERAL aclexplode(COALESCE(c.relacl, acldefault('r', c.relowner))) acl
    LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
    WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
      AND (acl.grantee = 0 OR grantee.rolname IN ('anon', 'authenticated'))
      AND c.relname = 'lifelink_push_delivery_outcomes'),
    ARRAY[]::text[]) AS client_delivery_table_privileges,
  COALESCE((SELECT array_agg(t.tgname::text ORDER BY t.tgname)
    FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid
    JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE n.nspname = 'public' AND NOT t.tgisinternal AND t.tgenabled IN ('O','A')), ARRAY[]::text[]) AS triggers,
  COALESCE((SELECT array_agg(
      CASE WHEN n.nspname = 'public' THEN p.proname::text
           ELSE n.nspname || '.' || p.proname END
      ORDER BY n.nspname, p.proname)
    FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
    WHERE n.nspname = 'public'
       OR (n.nspname = 'lifelink_private' AND p.proname = 'can_access_conversation')),
    ARRAY[]::text[]) AS functions,
  COALESCE((SELECT array_agg(
      schemaname || '.' || tablename || '.' || policyname
      ORDER BY schemaname, tablename, policyname)
    FROM pg_policies
    WHERE schemaname = 'realtime'
      AND tablename = 'messages'
      -- PostgreSQL stores at most 63 identifier bytes; this is the truncated catalog name.
      AND policyname = 'lifelink_participants_receive_private_conversation_message_hint'),
    ARRAY[]::text[]) AS policies,
  COALESCE((SELECT array_agg(conname::text ORDER BY conname)
    FROM pg_constraint WHERE connamespace = 'public'::regnamespace), ARRAY[]::text[]) AS constraints,
  COALESCE((SELECT array_agg(rolname::text ORDER BY rolname) FROM pg_roles), ARRAY[]::text[]) AS roles,
  COALESCE((SELECT array_agg(
      (CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END)
      || '.' || c.relname || '.' || acl.privilege_type
      ORDER BY COALESCE(grantee.rolname, 'PUBLIC'), c.relname, acl.privilege_type)
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    CROSS JOIN LATERAL aclexplode(COALESCE(c.relacl, acldefault('r', c.relowner))) acl
    LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
    WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
      AND (acl.grantee = 0 OR grantee.rolname IN ('anon', 'authenticated'))
      AND c.relname IN (
        'lifelink_user_sessions', 'lifelink_security_alerts',
        'lifelink_roles', 'lifelink_permissions',
        'lifelink_user_roles', 'lifelink_role_permissions',
        'conversation_read_states', 'conversation_typing_states', 'conversation_attachments'
      )
      AND acl.privilege_type IN ('SELECT', 'INSERT', 'UPDATE', 'DELETE', 'TRUNCATE', 'REFERENCES', 'TRIGGER')
    ), ARRAY[]::text[]) AS client_table_privileges,
  COALESCE((SELECT array_agg(
      (CASE WHEN acl.grantee = 0 THEN 'PUBLIC' ELSE grantee.rolname END)
      || '.' || c.relname || '.' || acl.privilege_type
      ORDER BY grantee.rolname, c.relname, acl.privilege_type)
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    CROSS JOIN LATERAL aclexplode(
      COALESCE(c.relacl, acldefault('s', c.relowner))
    ) AS acl
    LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
    WHERE n.nspname = 'public' AND c.relkind = 'S'
      AND c.relname = 'lifelink_push_delivery_outcomes_delivery_id_seq'
      AND (acl.grantee = 0 OR grantee.rolname IN ('anon', 'authenticated'))
      AND acl.privilege_type IN ('USAGE', 'SELECT', 'UPDATE')
    ), ARRAY[]::text[]) AS client_sequence_privileges,
  COALESCE((SELECT array_agg(c.relname || '.' || acl.privilege_type
      ORDER BY c.relname, acl.privilege_type)
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    CROSS JOIN LATERAL aclexplode(COALESCE(c.relacl, acldefault('r', c.relowner))) acl
    JOIN pg_roles grantee ON grantee.oid = acl.grantee
    WHERE n.nspname = 'public' AND c.relkind IN ('r', 'p')
      AND grantee.rolname = 'service_role'
      AND c.relname IN (
        'lifelink_role_security_findings',
        'lifelink_security_scanner_runs',
        'lifelink_admin_push_subscriptions',
        'lifelink_admin_notification_deliveries',
        'lifelink_admin_push_worker_heartbeats',
        'lifelink_push_delivery_outcomes',
        'conversation_read_states', 'conversation_typing_states', 'conversation_attachments'
      )
    ), ARRAY[]::text[]) AS service_role_push_table_privileges,
  COALESCE((SELECT array_agg(c.relname || '.' || acl.privilege_type
      ORDER BY c.relname, acl.privilege_type)
    FROM pg_class c
    JOIN pg_namespace n ON n.oid = c.relnamespace
    CROSS JOIN LATERAL aclexplode(
      COALESCE(c.relacl, acldefault('s', c.relowner))
    ) AS acl
    LEFT JOIN pg_roles grantee ON grantee.oid = acl.grantee
    WHERE n.nspname = 'public' AND c.relkind = 'S'
      AND c.relname = 'lifelink_push_delivery_outcomes_delivery_id_seq'
      AND grantee.rolname = 'service_role'
      AND acl.privilege_type = 'USAGE'
    ), ARRAY[]::text[]) AS service_role_push_sequence_privileges
""")

RBAC_SQL = text("""
SELECT
  (SELECT count(*) FROM public.lifelink_user_roles ur
   JOIN public.lifelink_roles r ON r.id = ur.role_id
   WHERE r.role_key NOT IN ('requester', 'donor', 'admin')) AS legacy_role_assignments,
  (SELECT count(*) FROM public.lifelink_roles
   WHERE role_key IN ('requester', 'donor', 'admin')) AS target_roles_present,
  (SELECT count(*) FROM public.lifelink_roles) AS total_roles,
  (SELECT count(*) FROM public.lifelink_permissions
   WHERE permission_key = 'security.mfa.recovery.approve') AS recovery_permission_present,
  (SELECT count(*) FROM public.lifelink_role_permissions rp
   JOIN public.lifelink_roles r ON r.id = rp.role_id
   JOIN public.lifelink_permissions p ON p.id = rp.permission_id
   WHERE r.role_key = 'admin'
     AND p.permission_key = 'security.mfa.recovery.approve') AS recovery_permission_mapped,
  current_user AS inspected_role,
  (SELECT rolbypassrls FROM pg_roles WHERE rolname = current_user) AS role_bypasses_rls,
  row_security_active('public.lifelink_user_roles'::regclass) AS rls_filters_user_roles,
  row_security_active('public.lifelink_roles'::regclass) AS rls_filters_roles,
  row_security_active('public.lifelink_permissions'::regclass) AS rls_filters_permissions,
  row_security_active('public.lifelink_role_permissions'::regclass) AS rls_filters_role_permissions,
  has_table_privilege(current_user, 'public.lifelink_user_roles', 'SELECT') AS can_read_user_roles,
  has_table_privilege(current_user, 'public.lifelink_roles', 'SELECT') AS can_read_roles,
  has_table_privilege(current_user, 'public.lifelink_permissions', 'SELECT') AS can_read_permissions,
  has_table_privilege(current_user, 'public.lifelink_role_permissions', 'SELECT') AS can_read_role_permissions
""")

ROLE_CATALOG_SQL = text("""
SELECT r.role_key, r.display_name,
       COALESCE(
         array_agg(p.permission_key ORDER BY p.permission_key)
           FILTER (WHERE p.permission_key IS NOT NULL),
         ARRAY[]::text[]
       ) AS permission_keys
FROM public.lifelink_roles r
LEFT JOIN public.lifelink_role_permissions rp ON rp.role_id = r.id
LEFT JOIN public.lifelink_permissions p ON p.id = rp.permission_id
GROUP BY r.role_key, r.display_name
ORDER BY r.role_key
""")

PERMISSION_REGISTRY_SQL = text("""
SELECT permission_key
FROM public.lifelink_permissions
ORDER BY permission_key
""")

ROLE_ASSIGNMENT_COUNTS_SQL = text("""
SELECT r.role_key, count(ur.role_id)::integer AS assignment_count
FROM public.lifelink_roles r
LEFT JOIN public.lifelink_user_roles ur ON ur.role_id = r.id
GROUP BY r.role_key
ORDER BY r.role_key
""")

REQUIREMENTS: dict[str, tuple[str, ...]] = {
    "021": ("table:lifelink_role_security_findings",
            "column:lifelink_role_security_findings.id",
            "column:lifelink_role_security_findings.rule_id",
            "column:lifelink_role_security_findings.role_key",
            "column:lifelink_role_security_findings.severity",
            "column:lifelink_role_security_findings.status",
            "column:lifelink_role_security_findings.summary",
            "column:lifelink_role_security_findings.evidence",
            "column:lifelink_role_security_findings.occurrences",
            "column:lifelink_role_security_findings.created_at",
            "column:lifelink_role_security_findings.last_seen_at",
            "column:lifelink_role_security_findings.resolved_at",
            "column:lifelink_role_security_findings.correlation_id",
            "index:ux_lifelink_role_security_findings_open_rule_role",
            "index:ix_lifelink_role_security_findings_status_created",
            "rls:lifelink_role_security_findings",
            "service_role_table:lifelink_role_security_findings.SELECT",
            "service_role_table:lifelink_role_security_findings.INSERT",
            "service_role_table:lifelink_role_security_findings.UPDATE"),
    "022": ("table:lifelink_security_scanner_runs",
            "column:lifelink_security_scanner_runs.scanner_key",
            "column:lifelink_security_scanner_runs.status",
            "column:lifelink_security_scanner_runs.last_started_at",
            "column:lifelink_security_scanner_runs.last_finished_at",
            "column:lifelink_security_scanner_runs.last_succeeded_at",
            "column:lifelink_security_scanner_runs.last_failed_at",
            "column:lifelink_security_scanner_runs.last_findings",
            "column:lifelink_security_scanner_runs.last_duration_ms",
            "column:lifelink_security_scanner_runs.consecutive_failures",
            "column:lifelink_security_scanner_runs.last_error_code",
            "column:lifelink_security_scanner_runs.updated_at",
            "index:ix_lifelink_security_scanner_runs_status",
            "rls:lifelink_security_scanner_runs",
            "service_role_table:lifelink_security_scanner_runs.SELECT",
            "service_role_table:lifelink_security_scanner_runs.INSERT",
            "service_role_table:lifelink_security_scanner_runs.UPDATE"),
    "023": ("index:ix_lifelink_user_roles_assigned_by",),
    "024": ("role_registry:requester,donor,admin", "legacy_assignments:zero"),
    "025": ("table:lifelink_admin_push_subscriptions",
            "column:lifelink_admin_push_subscriptions.id",
            "column:lifelink_admin_push_subscriptions.user_id",
            "column:lifelink_admin_push_subscriptions.endpoint_hash",
            "column:lifelink_admin_push_subscriptions.encrypted_subscription",
            "column:lifelink_admin_push_subscriptions.encryption_key_version",
            "column:lifelink_admin_push_subscriptions.created_at",
            "column:lifelink_admin_push_subscriptions.last_seen_at",
            "column:lifelink_admin_push_subscriptions.revoked_at",
            "table:lifelink_admin_notification_deliveries",
            "column:lifelink_admin_notification_deliveries.id",
            "column:lifelink_admin_notification_deliveries.source_type",
            "column:lifelink_admin_notification_deliveries.source_id",
            "column:lifelink_admin_notification_deliveries.subscription_id",
            "column:lifelink_admin_notification_deliveries.payload",
            "column:lifelink_admin_notification_deliveries.status",
            "column:lifelink_admin_notification_deliveries.attempt_count",
            "column:lifelink_admin_notification_deliveries.next_attempt_at",
            "column:lifelink_admin_notification_deliveries.created_at",
            "column:lifelink_admin_notification_deliveries.updated_at",
            "column:lifelink_admin_notification_deliveries.sent_at",
            "column:lifelink_admin_notification_deliveries.last_error_code",
            "index:ix_lifelink_admin_push_subscriptions_user_active",
            "index:ix_lifelink_admin_notification_delivery_due",
            "constraint:lifelink_admin_push_subscriptions_endpoint_hash_key",
            "constraint:lifelink_admin_push_subscriptions_encryption_key_version_check",
            "constraint:lifelink_admin_notification_deliveries_source_type_check",
            "constraint:lifelink_admin_notification_deliveries_status_check",
            "constraint:lifelink_admin_notification_deliveries_attempt_count_check",
            "constraint:lifelink_admin_notification_deliveries_source_type_source_id_subscription_id_key",
            "trigger:trg_lifelink_alert_admin_push",
            "trigger:trg_lifelink_role_finding_admin_push",
            "function:lifelink_enqueue_admin_push_delivery",
            "rls:lifelink_admin_push_subscriptions",
            "rls:lifelink_admin_notification_deliveries",
            "service_role_table:lifelink_admin_push_subscriptions.SELECT",
            "service_role_table:lifelink_admin_push_subscriptions.INSERT",
            "service_role_table:lifelink_admin_push_subscriptions.UPDATE",
            "service_role_table:lifelink_admin_notification_deliveries.SELECT",
            "service_role_table:lifelink_admin_notification_deliveries.INSERT",
            "service_role_table:lifelink_admin_notification_deliveries.UPDATE"),
    "026": ("column:audit_events.log_id", "column:audit_events.actions",
            "column:audit_events.description", "column:audit_events.session_id",
            "column:audit_events.ip_address", "column:audit_events.timestamp",
            "column:audit_events.device_used", "column:audit_events.outcome",
            "column:audit_events.target_type", "column:audit_events.target_id",
            "column:audit_events.correlation_id", "index:ux_audit_events_log_id",
            "valid_index:ux_audit_events_log_id", "audit_data_guard:clean",
            "index:ix_audit_events_actions_timestamp",
            "index:ix_audit_events_session_id", "index:ix_audit_events_correlation_id",
            "constraint:ck_audit_events_actions", "constraint:ck_audit_events_outcome",
            "trigger:trg_lifelink_normalize_audit_event",
            "function:lifelink_normalize_audit_event", "rls:audit_events"),
    "027": ("table:lifelink_admin_mfa_recovery_approvals",
            "column:lifelink_admin_mfa_recovery_approvals.id",
            "column:lifelink_admin_mfa_recovery_approvals.ticket_reference",
            "column:lifelink_admin_mfa_recovery_approvals.target_user_id",
            "column:lifelink_admin_mfa_recovery_approvals.operator_user_id",
            "column:lifelink_admin_mfa_recovery_approvals.approved_at",
            "column:lifelink_admin_mfa_recovery_approvals.expires_at",
            "column:lifelink_admin_mfa_recovery_approvals.consumed_at",
            "index:ix_lifelink_recovery_active_approvals",
            "constraint:ck_lifelink_recovery_operator_not_target",
            "constraint:ck_lifelink_recovery_expiry",
            "constraint:uq_lifelink_recovery_operator_ticket",
            "constraint:lifelink_admin_mfa_recovery_approvals_ticket_reference_check",
            "constraint:lifelink_admin_mfa_recovery_approvals_target_user_id_fkey",
            "constraint:lifelink_admin_mfa_recovery_approvals_operator_user_id_fkey",
            "rls:lifelink_admin_mfa_recovery_approvals"),
    "028": ("permission:security.mfa.recovery.approve",),
    "029": ("table:lifelink_security_subject_blocks",
            "column:lifelink_security_subject_blocks.id",
            "column:lifelink_security_subject_blocks.user_id",
            "column:lifelink_security_subject_blocks.blocked_until",
            "column:lifelink_security_subject_blocks.reason",
            "column:lifelink_security_subject_blocks.created_by",
            "column:lifelink_security_subject_blocks.created_at",
            "column:lifelink_security_subject_blocks.revoked_at",
            "column:lifelink_security_subject_blocks.revoked_by",
            "index:ux_lifelink_security_subject_blocks_unrevoked_user",
            "index:ix_lifelink_security_subject_blocks_expiry",
            "constraint:ck_lifelink_security_subject_block_reason",
            "constraint:ck_lifelink_security_subject_block_revocation_pair",
            "rls:lifelink_security_subject_blocks"),
    "030": ("rls:lifelink_user_sessions",
            "rls:lifelink_security_alerts",
            "client_grants:zero"),
    "031": ("index:ix_audit_events_denied_peer_time",
            "index:ix_audit_events_denied_actor_action_time",
            "valid_index:ix_audit_events_denied_peer_time",
            "valid_index:ix_audit_events_denied_actor_action_time"),
    "032": ("table:lifelink_admin_push_worker_heartbeats",
            "column:lifelink_admin_push_worker_heartbeats.worker_id",
            "column:lifelink_admin_push_worker_heartbeats.state",
            "column:lifelink_admin_push_worker_heartbeats.started_at",
            "column:lifelink_admin_push_worker_heartbeats.last_heartbeat_at",
            "column:lifelink_admin_push_worker_heartbeats.last_success_at",
            "column:lifelink_admin_push_worker_heartbeats.consecutive_failures",
            "column:lifelink_admin_push_worker_heartbeats.last_error_code",
            "column:lifelink_admin_push_worker_heartbeats.last_delivered_count",
            "column:lifelink_admin_push_worker_heartbeats.updated_at",
            "client_worker_grants:zero",
            "index:ix_lifelink_admin_push_worker_heartbeat",
            "rls:lifelink_admin_push_worker_heartbeats",
            "service_role_table:lifelink_admin_push_worker_heartbeats.SELECT",
            "service_role_table:lifelink_admin_push_worker_heartbeats.INSERT",
            "service_role_table:lifelink_admin_push_worker_heartbeats.UPDATE"),
    "033": ("table:lifelink_push_delivery_outcomes",
            "column:lifelink_push_delivery_outcomes.delivery_id",
            "column:lifelink_push_delivery_outcomes.event_type",
            "column:lifelink_push_delivery_outcomes.event_key",
            "column:lifelink_push_delivery_outcomes.recipient_user_id",
            "column:lifelink_push_delivery_outcomes.state",
            "column:lifelink_push_delivery_outcomes.http_status",
            "column:lifelink_push_delivery_outcomes.error_code",
            "column:lifelink_push_delivery_outcomes.attempt_count",
            "column:lifelink_push_delivery_outcomes.first_attempt_at",
            "column:lifelink_push_delivery_outcomes.last_attempt_at",
            "column:lifelink_push_delivery_outcomes.last_success_at",
            "column:lifelink_push_delivery_outcomes.updated_at",
            "client_delivery_grants:zero",
            "index:ix_lifelink_push_delivery_outcomes_recent",
            "index:ix_lifelink_push_delivery_outcomes_retry",
            "constraint:uq_lifelink_push_delivery_event_recipient",
            "constraint:lifelink_push_delivery_outcomes_event_type_check",
            "constraint:lifelink_push_delivery_outcomes_state_check",
            "constraint:lifelink_push_delivery_outcomes_http_status_check",
            "constraint:lifelink_push_delivery_outcomes_attempt_count_check",
            "rls:lifelink_push_delivery_outcomes",
            "client_sequence_grants:zero",
            "service_role_table:lifelink_push_delivery_outcomes.SELECT",
            "service_role_table:lifelink_push_delivery_outcomes.INSERT",
            "service_role_table:lifelink_push_delivery_outcomes.UPDATE",
            "service_role_sequence:lifelink_push_delivery_outcomes_delivery_id_seq.USAGE"),
    "034": ("column_type:lifelink_security_subject_blocks.user_id.uuid",),
    "042": (
        "table:conversation_read_states",
        "column:conversation_read_states.id",
        "column:conversation_read_states.conversation_id",
        "column:conversation_read_states.user_id",
        "column:conversation_read_states.last_read_message_id",
        "column:conversation_read_states.last_read_at",
        "column:conversation_read_states.updated_at",
        "index:ix_conversation_read_states_user_conversation",
        "constraint:uq_conversation_read_states_conversation_user",
        "rls:conversation_read_states",
        "client_grants:zero",
        "service_role_table:conversation_read_states.SELECT",
        "service_role_table:conversation_read_states.INSERT",
        "service_role_table:conversation_read_states.UPDATE",
    ),
    "043": (
        "table:conversation_typing_states",
        "column:conversation_typing_states.id",
        "column:conversation_typing_states.conversation_id",
        "column:conversation_typing_states.user_id",
        "column:conversation_typing_states.expires_at",
        "column:conversation_typing_states.updated_at",
        "index:ix_conversation_typing_states_expires_at",
        "constraint:uq_conversation_typing_states_conversation_user",
        "rls:conversation_typing_states",
        "client_grants:zero",
        "service_role_table:conversation_typing_states.SELECT",
        "service_role_table:conversation_typing_states.INSERT",
        "service_role_table:conversation_typing_states.UPDATE",
        "service_role_table:conversation_typing_states.DELETE",
    ),
    "045": (
        "column:lifelink_push_delivery_outcomes.next_attempt_at",
        "column:lifelink_push_delivery_outcomes.claimed_until",
        "index:ix_lifelink_push_delivery_outcomes_due",
        "valid_index:ix_lifelink_push_delivery_outcomes_due",
        "rls:lifelink_push_delivery_outcomes",
        "client_delivery_grants:zero",
        "service_role_table:lifelink_push_delivery_outcomes.SELECT",
        "service_role_table:lifelink_push_delivery_outcomes.INSERT",
        "service_role_table:lifelink_push_delivery_outcomes.UPDATE",
    ),
    "044": (
        "table:conversation_attachments",
        "column:conversation_attachments.id",
        "column:conversation_attachments.conversation_id",
        "column:conversation_attachments.uploader_id",
        "column:conversation_attachments.storage_path",
        "column:conversation_attachments.file_name",
        "column:conversation_attachments.mime_type",
        "column:conversation_attachments.size_bytes",
        "column:conversation_attachments.sha256",
        "column:conversation_attachments.created_at",
        "column:messages.attachment_id",
        "index:ix_conversation_attachments_conversation_created",
        "index:uq_messages_attachment_id",
        # PostgreSQL's generated names for the three CHECK constraints in migration 044.
        "constraint:conversation_attachments_size_bytes_check",
        "constraint:conversation_attachments_mime_type_check",
        "constraint:conversation_attachments_sha256_check",
        "rls:conversation_attachments",
        "storage_objects_rls:enabled",
        "attachment_client_grants:zero",
        "service_role_table:conversation_attachments.SELECT",
        "service_role_table:conversation_attachments.INSERT",
        "service_role_table:conversation_attachments.UPDATE",
        "service_role_table:conversation_attachments.DELETE",
    ),
    "047": (
        "function:lifelink_private.can_access_conversation",
        "policy:realtime.messages.lifelink_participants_receive_private_conversation_message_hint",
    ),
    "048": (
        "index:ix_lifelink_admin_mfa_recovery_approvals_operator_user_id",
        "valid_index:ix_lifelink_admin_mfa_recovery_approvals_operator_user_id",
        "index:ix_lifelink_admin_mfa_recovery_approvals_target_user_id",
        "valid_index:ix_lifelink_admin_mfa_recovery_approvals_target_user_id",
        "index:ix_lifelink_admin_notification_deliveries_subscription_id",
        "valid_index:ix_lifelink_admin_notification_deliveries_subscription_id",
    ),
}


def classify(snapshot: dict[str, Any]) -> dict[str, Any]:
    tables = set(snapshot["tables"])
    columns = set(snapshot["columns"])
    indexes = set(snapshot["indexes"])
    valid_ready_indexes = set(snapshot.get("valid_ready_indexes", []))
    column_types = set(snapshot.get("column_types", []))
    triggers = set(snapshot["triggers"])
    functions = set(snapshot["functions"])
    policies = set(snapshot["policies"])
    constraints = set(snapshot["constraints"])
    rls = set(snapshot["rls_tables"])
    found_storage_objects_rls = snapshot.get("storage_objects_rls", False)
    private_chat_buckets = set(snapshot.get("private_chat_buckets", []))
    chat_storage_policies = set(snapshot.get("chat_storage_policies", []))
    client_table_privileges = set(snapshot.get("client_table_privileges", []))
    client_sequence_privileges = set(snapshot.get("client_sequence_privileges", []))
    service_role_push_table_privileges = set(snapshot.get("service_role_push_table_privileges", []))
    service_role_push_sequence_privileges = set(snapshot.get("service_role_push_sequence_privileges", []))
    rbac = snapshot["rbac"]
    found = {
        **{f"table:{name}": name in tables for name in tables},
        **{f"column:{name}": name in columns for name in columns},
        **{f"column_type:{name}": name in column_types for name in column_types},
        **{f"index:{name}": name in indexes for name in indexes},
        **{f"valid_index:{name}": name in valid_ready_indexes for name in indexes},
        **{f"trigger:{name}": name in triggers for name in triggers},
        **{f"function:{name}": name in functions for name in functions},
        **{f"policy:{name}": name in policies for name in policies},
        **{f"constraint:{name}": name in constraints for name in constraints},
        **{f"rls:{name}": name in rls for name in rls},
    }
    found["storage_objects_rls:enabled"] = found_storage_objects_rls is True
    found["private_chat_bucket:present"] = "lifelink-chat-attachments" in private_chat_buckets
    found.update({f"chat_storage_policy:{name}": name in chat_storage_policies for name in (
        "lifelink_chat_attachments_select",
        "lifelink_chat_attachments_insert",
        "lifelink_chat_attachments_delete",
        "lifelink_chat_attachments_select_guard",
        "lifelink_chat_attachments_insert_guard",
        "lifelink_chat_attachments_update_guard",
        "lifelink_chat_attachments_delete_guard",
    )})
    found["audit_data_guard:clean"] = (
        snapshot.get("audit_duplicate_log_ids", 0) == 0
        and snapshot.get("audit_invalid_actions", 0) == 0
        and snapshot.get("audit_invalid_outcomes", 0) == 0
    )
    found["role_registry:requester,donor,admin"] = (
        rbac["target_roles_present"] == 3 and rbac["total_roles"] == 3
    )
    found["legacy_assignments:zero"] = rbac["legacy_role_assignments"] == 0
    found["client_grants:zero"] = (
        {"lifelink_user_sessions", "lifelink_security_alerts", "lifelink_roles",
         "lifelink_permissions", "lifelink_user_roles", "lifelink_role_permissions"}.issubset(tables)
        and not client_table_privileges
    )
    found["attachment_client_grants:zero"] = not any(
        ".conversation_attachments." in f".{item}."
        for item in client_table_privileges
    )
    found["client_sequence_grants:zero"] = (
        "lifelink_push_delivery_outcomes_delivery_id_seq" in set(snapshot.get("sequences", []))
        and not client_sequence_privileges
    )
    found["client_worker_grants:zero"] = (
        "lifelink_admin_push_worker_heartbeats" in tables
        and not snapshot.get("client_worker_table_privileges", [])
    )
    found["client_delivery_grants:zero"] = (
        "lifelink_push_delivery_outcomes" in tables
        and not snapshot.get("client_delivery_table_privileges", [])
    )
    found.update({
        f"service_role_table:{item}": item in service_role_push_table_privileges
        for item in service_role_push_table_privileges
    })
    found.update({
        f"service_role_sequence:{item}": item in service_role_push_sequence_privileges
        for item in service_role_push_sequence_privileges
    })
    found["permission:security.mfa.recovery.approve"] = rbac["recovery_permission_present"] == 1
    found["permission_mapped:security.mfa.recovery.approve"] = rbac["recovery_permission_mapped"] == 1

    results: dict[str, Any] = {}
    for migration, requirements in REQUIREMENTS.items():
        missing = [item for item in requirements if not found.get(item, False)]
        if migration == "024" and rbac["legacy_role_assignments"] > 0:
            status = "BLOCKED_LEGACY_ASSIGNMENTS"
        elif migration == "026" and not found["audit_data_guard:clean"]:
            status = "BLOCKED_AUDIT_DATA_CONFLICTS"
        elif not missing:
            status = "PRESENT"
        elif len(missing) == len(requirements):
            status = "MISSING"
        else:
            status = "PARTIAL"
        results[migration] = {"status": status, "missing": missing}

    if rbac["recovery_permission_present"] == 1 and rbac["recovery_permission_mapped"] != 1:
        results["028"]["missing"].append("permission_mapped:security.mfa.recovery.approve")
        results["028"]["status"] = "PARTIAL"
    elif rbac["recovery_permission_present"] == 1 and rbac["recovery_permission_mapped"] == 1:
        results["028"]["status"] = "PRESENT"

    return {
        "migrations": results,
        "rbac": rbac,
        "rbac_catalog": {
            "roles": snapshot.get("role_catalog", []),
            "permission_keys": snapshot.get("permission_registry", []),
            "assignment_counts": snapshot.get("assignment_counts", []),
            "user_identifiers_returned": False,
        },
        "safety": {
            "read_only": True,
            "migrations_applied": False,
            "migration_024_requires_explicit_data_mapping_review": True,
            "ledger_not_used_as_proof_of_schema_state": True,
        },
    }


def safe_error_code(exc: Exception) -> str | None:
    """Retain a driver/OS diagnostic code without exposing DSNs or raw messages."""
    sqlstate = getattr(exc, "sqlstate", None) or getattr(exc, "pgcode", None)
    if isinstance(sqlstate, str) and len(sqlstate) == 5 and sqlstate.isalnum():
        return sqlstate.upper()
    error_number = getattr(exc, "errno", None)
    if isinstance(error_number, int) and 0 < error_number <= 65535:
        return f"OS:{error_number}"
    return None


def normalize_database_url(database_url: str) -> str:
    parts = urlsplit(database_url)
    if parts.scheme not in {"postgres", "postgresql", "postgresql+asyncpg"}:
        raise ValueError("DATABASE_URL must be a PostgreSQL URL")
    scheme = "postgresql+asyncpg"
    username = quote(unquote(parts.username or ""), safe="")
    password = quote(unquote(parts.password or ""), safe="") if parts.password is not None else None
    auth = username + (":" + password if password is not None else "") + "@" if parts.username else ""
    host = parts.hostname or ""
    if ":" in host and not host.startswith("["):
        host = f"[{host}]"
    netloc = auth + host + (f":{parts.port}" if parts.port else "")
    query = dict(parse_qsl(parts.query, keep_blank_values=True))
    sslmode = query.pop("sslmode", None)
    if sslmode is not None:
        query["ssl"] = sslmode
    return urlunsplit((scheme, netloc, parts.path, urlencode(query), parts.fragment))


async def inspect(database_url: str) -> dict[str, Any]:
    database_url = normalize_database_url(database_url)
    engine = create_async_engine(database_url, pool_pre_ping=True)
    try:
        async with engine.connect() as connection, connection.begin():
            await connection.exec_driver_sql("SET TRANSACTION READ ONLY")
            catalog_result = await connection.execute(CATALOG_SQL)
            catalog = dict(catalog_result.mappings().one())
            has_storage_buckets = await connection.scalar(
                text("SELECT to_regclass('storage.buckets') IS NOT NULL")
            )
            if has_storage_buckets:
                bucket_result = await connection.execute(text(
                    "SELECT id::text FROM storage.buckets "
                    "WHERE id = 'lifelink-chat-attachments' AND public = false "
                    "AND file_size_limit = 10485760 "
                    "AND allowed_mime_types = ARRAY['image/jpeg', 'image/png', 'image/webp']"
                ))
                catalog["private_chat_buckets"] = [row[0] for row in bucket_result.all()]
            else:
                catalog["private_chat_buckets"] = []
            required_tables = {"lifelink_user_roles", "lifelink_roles", "lifelink_permissions",
                               "lifelink_role_permissions"}
            missing = sorted(required_tables - set(catalog["tables"]))
            if missing:
                raise RuntimeError("RBAC base schema is missing required tables: " + ", ".join(missing))
            rbac_result = await connection.execute(RBAC_SQL)
            catalog["rbac"] = dict(rbac_result.mappings().one())
            rbac = catalog["rbac"]
            if not all(rbac[key] for key in (
                "can_read_user_roles", "can_read_roles", "can_read_permissions", "can_read_role_permissions"
            )) or any(rbac[key] for key in (
                "rls_filters_user_roles", "rls_filters_roles",
                "rls_filters_permissions", "rls_filters_role_permissions"
            )):
                raise RuntimeError(
                    "The current database role cannot inspect the complete RBAC registry; "
                    "grant read access and use a role that is not filtered by RBAC RLS."
                )
            roles_result = await connection.execute(ROLE_CATALOG_SQL)
            catalog["role_catalog"] = [
                dict(row) for row in roles_result.mappings().all()
            ]
            permissions_result = await connection.execute(PERMISSION_REGISTRY_SQL)
            catalog["permission_registry"] = [
                row["permission_key"]
                for row in permissions_result.mappings().all()
            ]
            assignments_result = await connection.execute(ROLE_ASSIGNMENT_COUNTS_SQL)
            catalog["assignment_counts"] = [
                dict(row) for row in assignments_result.mappings().all()
            ]
            return classify(catalog)
    finally:
        await engine.dispose()


async def main() -> int:
    url = os.getenv("LIFELINK_DATABASE_URL") or os.getenv("DATABASE_URL")
    if not url:
        print("Set DATABASE_URL or LIFELINK_DATABASE_URL; the value is never printed.", file=sys.stderr)
        return 2
    try:
        report = await inspect(url)
    except Exception as exc:
        # Driver exception text may contain SQL, bound parameters, hostnames, or
        # connection metadata. Keep diagnostics useful without echoing that data.
        print(
            json.dumps(
                {
                    "error": "preflight_failed",
                    "error_type": type(exc).__name__,
                    "error_code": safe_error_code(exc),
                    "message": "catalog preflight failed; exception details withheld",
                },
                sort_keys=True,
            ),
            file=sys.stderr,
        )
        return 1
    print(json.dumps(report, indent=2, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
