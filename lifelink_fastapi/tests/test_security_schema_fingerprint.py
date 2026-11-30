from __future__ import annotations

import asyncio

import pytest

from scripts.security_schema_fingerprint import QUERIES, inspect, stable_fingerprint


def test_fingerprint_is_stable_for_equivalent_mapping_order():
    first = {"identity": {"database": "lifelink", "role": "postgres"},
             "catalog": {"tables": [{"name": "audit_events"}], "indexes": []}}
    second = {"catalog": {"indexes": [], "tables": [{"name": "audit_events"}]},
              "identity": {"role": "postgres", "database": "lifelink"}}
    assert stable_fingerprint(first) == stable_fingerprint(second)


def test_fingerprint_changes_when_catalog_metadata_changes():
    before = {"catalog": {"policies": [{"name": "admin_read", "using_hash": "a"}]}}
    after = {"catalog": {"policies": [{"name": "admin_read", "using_hash": "b"}]}}
    assert stable_fingerprint(before) != stable_fingerprint(after)


def test_queries_return_definition_hashes_not_raw_function_or_trigger_definitions():
    assert "md5(pg_get_functiondef" in str(QUERIES["functions"]).lower()
    assert "md5(pg_get_triggerdef" in str(QUERIES["triggers"]).lower()
    assert "definition_hash" in str(QUERIES["functions"])
    assert "definition_hash" in str(QUERIES["triggers"])


def test_inspect_rejects_non_postgresql_urls_without_connecting():
    with pytest.raises(ValueError, match="PostgreSQL URL"):
        asyncio.run(inspect("sqlite:///not-a-real-database.db"))
