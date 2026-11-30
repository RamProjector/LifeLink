from __future__ import annotations

import asyncio

import pytest

from scripts.security_schema_fingerprint import (
    QUERIES,
    _json_safe,
    inspect,
    stable_fingerprint,
)


def test_fingerprint_is_stable_for_equivalent_mapping_order():
    first = {
        "identity": {"database": "lifelink", "role": "postgres"},
        "catalog": {"tables": [{"name": "audit_events"}], "indexes": []},
    }
    second = {
        "catalog": {"indexes": [], "tables": [{"name": "audit_events"}]},
        "identity": {"role": "postgres", "database": "lifelink"},
    }
    assert stable_fingerprint(first) == stable_fingerprint(second)


def test_json_safe_decodes_nested_postgresql_name_values():
    value = {"policy_roles": [b"authenticated", b"service_role"]}
    assert _json_safe(value) == {
        "policy_roles": ["authenticated", "service_role"]
    }


def test_fingerprint_changes_when_catalog_metadata_changes():
    before = {"catalog": {"policies": [{"name": "admin_read", "using_hash": "a"}]}}
    after = {"catalog": {"policies": [{"name": "admin_read", "using_hash": "b"}]}}
    assert stable_fingerprint(before) != stable_fingerprint(after)


def test_queries_return_definition_hashes_not_raw_function_or_trigger_definitions():
    assert "md5(pg_get_functiondef" in str(QUERIES["functions"]).lower()
    assert "md5(pg_get_triggerdef" in str(QUERIES["triggers"]).lower()
    assert "definition_hash" in str(QUERIES["functions"])
    assert "definition_hash" in str(QUERIES["triggers"])


def test_policy_roles_are_serialized_as_text_for_json_output():
    assert "roles::text as roles" in str(QUERIES["policies"]).lower()


def test_privilege_queries_preserve_postgresql_acl_names():
    assert "acl.privilege_type" in str(QUERIES["sequence_grants"])
    assert "acl.privilege_type" in str(QUERIES["schema_grants"])
    assert "information_schema.table_privileges" in str(QUERIES["table_grants"])
    assert "information_schema.routine_privileges" in str(QUERIES["routine_grants"])


def test_catalog_queries_are_read_only_selects():
    for query in QUERIES.values():
        normalized = " ".join(str(query).lower().split())
        assert normalized.startswith("select")
        assert not any(
            token in normalized
            for token in (" insert ", " update ", " delete ", " alter ", " drop ")
        )


def test_inspect_rejects_non_postgresql_urls_without_connecting():
    with pytest.raises(ValueError, match="PostgreSQL URL"):
        asyncio.run(inspect("sqlite:///not-a-real-database.db"))
