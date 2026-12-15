"""Unit tests for the read-only migration drift classifier."""
from __future__ import annotations

from scripts.security_migration_preflight import REQUIREMENTS, classify


def snapshot(*, legacy_assignments: int = 0, missing: set[str] | None = None):
    missing = missing or set()
    requirements = {
        item
        for items in REQUIREMENTS.values()
        for item in items
        if not item.startswith(("role_registry:", "legacy_assignments:", "permission:"))
    }
    requirements.update({
        "permission:security.mfa.recovery.approve",
        "permission_mapped:security.mfa.recovery.approve",
    })
    present = requirements - missing
    return {
        "tables": sorted(
            {
                "lifelink_user_roles", "lifelink_roles", "lifelink_permissions",
                "lifelink_role_permissions", "lifelink_user_sessions", "lifelink_security_alerts",
            }
            | {item.split(":", 1)[1] for item in present if item.startswith("table:")}
        ),
        "column_types": [
            item.split(":", 1)[1] for item in present if item.startswith("column_type:")
        ],
        "columns": [item.split(":", 1)[1] for item in present if item.startswith("column:")],
        "indexes": [item.split(":", 1)[1] for item in present if item.startswith("index:")],
        "valid_ready_indexes": [
            item.split(":", 1)[1]
            for item in present
            if item.startswith("valid_index:")
        ],
        "triggers": [item.split(":", 1)[1] for item in present if item.startswith("trigger:")],
        "functions": [item.split(":", 1)[1] for item in present if item.startswith("function:")],
        "policies": [item.split(":", 1)[1] for item in present if item.startswith("policy:")],
        "constraints": [item.split(":", 1)[1] for item in present if item.startswith("constraint:")],
        "rls_tables": [item.split(":", 1)[1] for item in present if item.startswith("rls:")],
        "storage_objects_rls": "storage_objects_rls:enabled" in present,
        "private_chat_buckets": ["lifelink-chat-attachments"] if "private_chat_bucket:present" in present else [],
        "chat_storage_policies": [
            item.split(":", 1)[1] for item in present if item.startswith("chat_storage_policy:")
        ],
        "client_table_privileges": [
            item for item in present if item.startswith("client_grant:")
        ] + (
            ["authenticated.conversation_attachments.SELECT"]
            if "attachment_client_grants:zero" not in present else []
        ),
        "client_sequence_privileges": [],
        "sequences": [
            "lifelink_push_delivery_outcomes_delivery_id_seq"
        ] if "client_sequence_grants:zero" in present else [],
        "client_worker_table_privileges": [],
        "client_delivery_table_privileges": [],
        "service_role_push_table_privileges": [
            item.split(":", 1)[1]
            for item in present
            if item.startswith("service_role_table:")
        ],
        "service_role_push_sequence_privileges": [
            item.split(":", 1)[1]
            for item in present
            if item.startswith("service_role_sequence:")
        ],
        "audit_duplicate_log_ids": 0,
        "audit_invalid_actions": 0,
        "audit_invalid_outcomes": 0,
        "rbac": {
            "legacy_role_assignments": legacy_assignments,
            "target_roles_present": 3,
            "total_roles": 3,
            "recovery_permission_present": int(
                "permission:security.mfa.recovery.approve" in present
            ),
            "recovery_permission_mapped": int(
                "permission_mapped:security.mfa.recovery.approve" in present
            ),
            "inspected_role": "service_role",
            "role_bypasses_rls": True,
            "rls_filters_user_roles": False,
            "rls_filters_roles": False,
            "rls_filters_permissions": False,
            "rls_filters_role_permissions": False,
            "can_read_user_roles": True,
            "can_read_roles": True,
            "can_read_permissions": True,
            "can_read_role_permissions": True,
        },
    }


def test_role_catalog_preview_exposes_permissions_and_aggregate_assignments_only():
    data = snapshot()
    data["role_catalog"] = [
        {
            "role_key": "admin",
            "display_name": "Administrator",
            "permission_keys": ["audit.read", "dashboard.read"],
        }
    ]
    data["permission_registry"] = ["audit.read", "dashboard.read"]
    data["assignment_counts"] = [{"role_key": "admin", "assignment_count": 0}]

    report = classify(data)

    assert report["rbac_catalog"]["roles"] == data["role_catalog"]
    assert report["rbac_catalog"]["permission_keys"] == data["permission_registry"]
    assert report["rbac_catalog"]["assignment_counts"] == data["assignment_counts"]
    assert report["rbac_catalog"]["user_identifiers_returned"] is False


def test_complete_catalog_is_reported_present_without_claiming_migrations_applied():
    report = classify(snapshot())

    missing = {
        migration: item["missing"]
        for migration, item in report["migrations"].items()
        if item["status"] != "PRESENT"
    }
    assert not missing, f"Unexpected migration fixture gaps: {missing!r}"
    assert report["safety"]["read_only"] is True
    assert report["safety"]["migrations_applied"] is False
    assert report["safety"]["ledger_not_used_as_proof_of_schema_state"] is True


def test_partial_migration_is_distinguished_from_missing_migration():
    report = classify(snapshot(missing={"index:ix_lifelink_security_scanner_runs_status"}))

    assert report["migrations"]["022"]["status"] == "PARTIAL"
    assert report["migrations"]["022"]["missing"] == [
        "index:ix_lifelink_security_scanner_runs_status"
    ]


def test_031_detects_present_but_invalid_or_unready_indexes():
    report = classify(snapshot(missing={
        "valid_index:ix_audit_events_denied_peer_time"
    }))

    assert report["migrations"]["031"]["status"] == "PARTIAL"
    assert report["migrations"]["031"]["missing"] == [
        "valid_index:ix_audit_events_denied_peer_time"
    ]


def test_030_detects_direct_client_table_grants():
    data = snapshot()
    data["client_table_privileges"] = [
        "PUBLIC.lifelink_security_alerts.SELECT",
        "authenticated.lifelink_user_sessions.UPDATE",
    ]

    report = classify(data)

    assert report["migrations"]["030"]["status"] == "PARTIAL"
    assert report["migrations"]["030"]["missing"] == ["client_grants:zero"]

def test_030_zero_grant_guard_requires_all_six_tables_to_exist():
    data = snapshot()
    data["tables"].remove("lifelink_roles")

    report = classify(data)

    assert report["migrations"]["030"]["status"] == "PARTIAL"
    assert "client_grants:zero" in report["migrations"]["030"]["missing"]


def test_032_and_033_detect_direct_client_table_grants():
    data = snapshot()
    data["client_worker_table_privileges"] = ["anon.lifelink_admin_push_worker_heartbeats.SELECT"]
    data["client_delivery_table_privileges"] = ["authenticated.lifelink_push_delivery_outcomes.INSERT"]

    report = classify(data)

    assert "client_worker_grants:zero" in report["migrations"]["032"]["missing"]
    assert "client_delivery_grants:zero" in report["migrations"]["033"]["missing"]


def test_033_detects_direct_client_sequence_grants():
    data = snapshot()
    data["client_sequence_privileges"] = [
        "anon.lifelink_push_delivery_outcomes_delivery_id_seq.USAGE",
    ]

    report = classify(data)

    assert report["migrations"]["033"]["status"] == "PARTIAL"
    assert report["migrations"]["033"]["missing"] == ["client_sequence_grants:zero"]

def test_032_requires_backend_worker_heartbeat_table_grants():
    report = classify(snapshot(missing={
        "service_role_table:lifelink_admin_push_worker_heartbeats.UPDATE"
    }))

    assert report["migrations"]["032"]["status"] == "PARTIAL"
    assert report["migrations"]["032"]["missing"] == [
        "service_role_table:lifelink_admin_push_worker_heartbeats.UPDATE"
    ]


def test_043_requires_expiring_private_conversation_typing_leases():
    report = classify(snapshot(missing={
        "table:conversation_typing_states",
        "rls:conversation_typing_states",
        "service_role_table:conversation_typing_states.DELETE",
    }))

    assert report["migrations"]["043"]["status"] == "PARTIAL"
    assert report["migrations"]["043"]["missing"] == [
        "table:conversation_typing_states",
        "rls:conversation_typing_states",
        "service_role_table:conversation_typing_states.DELETE",
    ]


def test_042_requires_private_conversation_read_cursor_table_and_grants():
    report = classify(snapshot(missing={
        "table:conversation_read_states",
        "rls:conversation_read_states",
        "service_role_table:conversation_read_states.UPDATE",
    }))

    assert report["migrations"]["042"]["status"] == "PARTIAL"
    assert report["migrations"]["042"]["missing"] == [
        "table:conversation_read_states",
        "rls:conversation_read_states",
        "service_role_table:conversation_read_states.UPDATE",
    ]


def test_033_requires_backend_delivery_table_and_sequence_grants():
    report = classify(snapshot(missing={
        "service_role_table:lifelink_push_delivery_outcomes.INSERT",
        "service_role_sequence:lifelink_push_delivery_outcomes_delivery_id_seq.USAGE",
    }))

    assert report["migrations"]["033"]["status"] == "PARTIAL"
    assert report["migrations"]["033"]["missing"] == [
        "service_role_table:lifelink_push_delivery_outcomes.INSERT",
        "service_role_sequence:lifelink_push_delivery_outcomes_delivery_id_seq.USAGE",
    ]


def test_024_is_blocked_when_legacy_roles_have_assignments():
    report = classify(snapshot(legacy_assignments=2))

    assert report["migrations"]["024"]["status"] == "BLOCKED_LEGACY_ASSIGNMENTS"
    assert "legacy_assignments:zero" in report["migrations"]["024"]["missing"]


def test_028_detects_permission_without_admin_mapping():
    report = classify(snapshot(missing={"permission_mapped:security.mfa.recovery.approve"}))

    assert report["migrations"]["028"]["status"] == "PARTIAL"
    assert report["migrations"]["028"]["missing"] == [
        "permission_mapped:security.mfa.recovery.approve"
    ]


def test_024_flags_unassigned_extra_role_definitions_for_review():
    data = snapshot()
    data["rbac"]["total_roles"] = 4

    report = classify(data)

    assert report["migrations"]["024"]["status"] == "PARTIAL"
    assert "role_registry:requester,donor,admin" in report["migrations"]["024"]["missing"]


def test_preflight_rejects_non_postgresql_urls_without_connecting():
    import asyncio

    import pytest

    from scripts.security_migration_preflight import inspect

    with pytest.raises(ValueError, match="PostgreSQL URL"):
        asyncio.run(inspect("sqlite:///not-a-real-database.db"))

def test_preflight_failure_output_withholds_raw_exception_details(monkeypatch, capsys):
    import asyncio
    import json

    from scripts import security_migration_preflight as preflight

    async def fail(_database_url):
        raise RuntimeError("postgres://private-user:private-password@db.internal:5432/app SELECT secret_value")

    monkeypatch.setenv("DATABASE_URL", "postgresql://placeholder.invalid/app")
    monkeypatch.setattr(preflight, "inspect", fail)

    assert asyncio.run(preflight.main()) == 1
    captured = capsys.readouterr()
    report = json.loads(captured.err)

    assert report == {
        "error": "preflight_failed",
        "error_type": "RuntimeError",
        "error_code": None,
        "message": "catalog preflight failed; exception details withheld",
    }
    assert "private-password" not in captured.err
    assert "db.internal" not in captured.err
    assert "secret_value" not in captured.err
    assert captured.out == ""


def test_preflight_normalizes_reserved_password_characters_and_sslmode():
    from scripts.security_migration_preflight import normalize_database_url

    normalized = normalize_database_url(
        "postgresql://backup-user:p%40ss%23word@db.example.test:5432/lifelink?sslmode=require"
    )

    assert normalized.startswith("postgresql+asyncpg://backup-user:p%40ss%23word@")
    assert "ssl=require" in normalized
    assert "sslmode=" not in normalized


def test_preflight_prefers_lifelink_database_url(monkeypatch, capsys):
    import asyncio
    import json

    from scripts import security_migration_preflight as preflight

    observed = []

    async def inspect(database_url):
        observed.append(database_url)
        return {"safety": {"read_only": True}}

    monkeypatch.setenv("LIFELINK_DATABASE_URL", "postgresql://preferred.invalid/lifelink")
    monkeypatch.setenv("DATABASE_URL", "postgresql://fallback.invalid/lifelink")
    monkeypatch.setattr(preflight, "inspect", inspect)

    assert asyncio.run(preflight.main()) == 0
    assert observed == ["postgresql://preferred.invalid/lifelink"]
    assert json.loads(capsys.readouterr().out)["safety"]["read_only"] is True


def test_preflight_failure_preserves_only_a_safe_database_sqlstate(monkeypatch, capsys):
    import asyncio
    import json

    from scripts import security_migration_preflight as preflight

    class DriverConnectionError(Exception):
        sqlstate = "08001"

    async def fail(_database_url):
        raise DriverConnectionError(
            "could not connect to postgresql://private:secret@db.internal/app"
        )

    monkeypatch.setenv("LIFELINK_DATABASE_URL", "postgresql://placeholder.invalid/app")
    monkeypatch.delenv("DATABASE_URL", raising=False)
    monkeypatch.setattr(preflight, "inspect", fail)

    assert asyncio.run(preflight.main()) == 1
    report = json.loads(capsys.readouterr().err)
    assert report["error_code"] == "08001"
    assert "db.internal" not in json.dumps(report)
    assert "secret" not in json.dumps(report)

def test_027_detects_a_partially_created_recovery_approval_table():
    report = classify(snapshot(missing={
        "column:lifelink_admin_mfa_recovery_approvals.operator_user_id"
    }))

    assert report["migrations"]["027"]["status"] == "PARTIAL"
    assert report["migrations"]["027"]["missing"] == [
        "column:lifelink_admin_mfa_recovery_approvals.operator_user_id"
    ]

def test_preflight_detects_missing_integrity_constraints_in_delivery_tables():
    report = classify(snapshot(missing={
        "constraint:lifelink_admin_notification_deliveries_status_check",
        "constraint:uq_lifelink_push_delivery_event_recipient",
    }))

    assert report["migrations"]["025"]["status"] == "PARTIAL"
    assert "constraint:lifelink_admin_notification_deliveries_status_check" in report["migrations"]["025"]["missing"]
    assert report["migrations"]["033"]["status"] == "PARTIAL"
    assert "constraint:uq_lifelink_push_delivery_event_recipient" in report["migrations"]["033"]["missing"]


def test_preflight_detects_missing_backend_runtime_grants():
    report = classify(snapshot(missing={
        "service_role_table:lifelink_security_scanner_runs.UPDATE",
        "service_role_table:lifelink_admin_notification_deliveries.INSERT",
    }))

    assert report["migrations"]["022"]["status"] == "PARTIAL"
    assert "service_role_table:lifelink_security_scanner_runs.UPDATE" in report["migrations"]["022"]["missing"]
    assert report["migrations"]["025"]["status"] == "PARTIAL"
    assert "service_role_table:lifelink_admin_notification_deliveries.INSERT" in report["migrations"]["025"]["missing"]


def test_preflight_detects_missing_subject_block_integrity_constraints():
    report = classify(snapshot(missing={
        "constraint:ck_lifelink_security_subject_block_reason",
        "constraint:ck_lifelink_security_subject_block_revocation_pair",
    }))

    assert report["migrations"]["029"]["status"] == "PARTIAL"
    assert report["migrations"]["029"]["missing"] == [
        "constraint:ck_lifelink_security_subject_block_reason",
        "constraint:ck_lifelink_security_subject_block_revocation_pair",
    ]


def test_026_blocks_duplicate_audit_ids_and_invalid_legacy_contract_values():
    duplicate_data = snapshot()
    duplicate_data["audit_duplicate_log_ids"] = 2
    duplicate_report = classify(duplicate_data)
    assert duplicate_report["migrations"]["026"]["status"] == "BLOCKED_AUDIT_DATA_CONFLICTS"
    assert "audit_data_guard:clean" in duplicate_report["migrations"]["026"]["missing"]

    invalid_data = snapshot()
    invalid_data["audit_invalid_actions"] = 1
    invalid_data["audit_invalid_outcomes"] = 1
    invalid_report = classify(invalid_data)
    assert invalid_report["migrations"]["026"]["status"] == "BLOCKED_AUDIT_DATA_CONFLICTS"
    assert "audit_data_guard:clean" in invalid_report["migrations"]["026"]["missing"]


def test_044_requires_the_schema_objects_created_by_the_attachment_migration():
    report = classify(snapshot(missing={
        "table:conversation_attachments",
        "column:messages.attachment_id",
        "rls:conversation_attachments",
        "storage_objects_rls:enabled",
        "constraint:conversation_attachments_size_bytes_check",
        "service_role_table:conversation_attachments.INSERT",
    }))

    assert report["migrations"]["044"]["status"] == "PARTIAL"
    missing = report["migrations"]["044"]["missing"]
    assert "table:conversation_attachments" in missing
    assert "column:messages.attachment_id" in missing
    assert "constraint:conversation_attachments_size_bytes_check" in missing
    assert "storage_objects_rls:enabled" in missing
    assert "service_role_table:conversation_attachments.INSERT" in missing


def test_047_requires_a_private_realtime_authorization_helper_and_policy():
    missing_helper = classify(snapshot(missing={"function:lifelink_private.can_access_conversation"}))
    assert missing_helper["migrations"]["047"]["status"] == "PARTIAL"
    assert "function:lifelink_private.can_access_conversation" in missing_helper["migrations"]["047"]["missing"]

    missing_policy = classify(snapshot(missing={
        "policy:realtime.messages.lifelink_participants_receive_private_conversation_message_hint"
    }))
    assert missing_policy["migrations"]["047"]["status"] == "PARTIAL"
    assert "policy:realtime.messages.lifelink_participants_receive_private_conversation_message_hint" in (
        missing_policy["migrations"]["047"]["missing"]
    )


def test_044_does_not_require_storage_bucket_or_policies_owned_by_the_edge_function():
    report = classify(snapshot())

    # Migration 044 deliberately leaves Supabase Storage configuration to the
    # authenticated Edge Function, which creates/validates the private bucket.
    assert report["migrations"]["044"]["status"] == "PRESENT"
    assert report["migrations"]["044"]["missing"] == []


def test_044_flags_client_access_to_private_attachment_metadata():
    data = snapshot()
    data["client_table_privileges"] = ["authenticated.conversation_attachments.SELECT"]

    report = classify(data)

    assert report["migrations"]["044"]["status"] == "PARTIAL"
    assert "attachment_client_grants:zero" in report["migrations"]["044"]["missing"]


def test_044_ignores_client_grants_on_unrelated_tables():
    data = snapshot()
    data["client_table_privileges"] = ["authenticated.profiles.SELECT"]

    report = classify(data)

    assert report["migrations"]["044"]["status"] == "PRESENT"
    assert report["migrations"]["044"]["missing"] == []


def test_045_requires_durable_retry_schedule_index_and_privilege_contract():
    missing = {
        "column:lifelink_push_delivery_outcomes.next_attempt_at",
        "column:lifelink_push_delivery_outcomes.claimed_until",
        "index:ix_lifelink_push_delivery_outcomes_due",
        "valid_index:ix_lifelink_push_delivery_outcomes_due",
        "service_role_table:lifelink_push_delivery_outcomes.UPDATE",
    }
    data = snapshot(missing=missing)
    data["client_delivery_table_privileges"] = [
        "anon.lifelink_push_delivery_outcomes.SELECT"
    ]

    report = classify(data)

    assert report["migrations"]["045"]["status"] == "PARTIAL"
    assert report["migrations"]["045"]["missing"] == [
        "column:lifelink_push_delivery_outcomes.next_attempt_at",
        "column:lifelink_push_delivery_outcomes.claimed_until",
        "index:ix_lifelink_push_delivery_outcomes_due",
        "valid_index:ix_lifelink_push_delivery_outcomes_due",
        "client_delivery_grants:zero",
        "service_role_table:lifelink_push_delivery_outcomes.UPDATE",
    ]

