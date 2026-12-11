"""Tests for the separate donor-profile flow (opt in after account creation).

Covers:
  * create / get / update the current user's donor profile,
  * the availability toggle,
  * the verified + available gating in matching (unverified and unavailable
    profile donors are excluded; a verified + available one is included),
  * opt-out stops matching,
  * matching recipients only ever see the minimum donor details (no PII).

These run against a real PostgreSQL via pgserver, like the other end-to-end
tests, so the enum columns and the operational-donor sync are exercised for
real. Without pgserver the module is skipped.
"""

from __future__ import annotations

import asyncio
import tempfile
import uuid
from datetime import UTC, datetime, timedelta
from typing import Any
from urllib.parse import parse_qs, urlsplit

import pytest
from fastapi import Depends

pgserver = pytest.importorskip("pgserver")

import httpx
from sqlalchemy import select, text
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from app import db, db_models
from app.db import get_db_session
from app.donor_profile_repositories import SqlAlchemyDonorProfileStore
from app.donor_repositories import SqlAlchemyDonorStore
from app.main_postgres import app
from app.security import Principal, get_postgres_principal

db_models.GeographyPoint.get_col_spec = lambda self, **kw: "TEXT"  # type: ignore[method-assign]


@pytest.fixture(scope="module")
def pg_url() -> str:
    server = pgserver.get_server(tempfile.mkdtemp(prefix="lifelink-dp-pg-"))
    host = parse_qs(urlsplit(server.get_uri()).query)["host"][0]
    yield f"postgresql+asyncpg://postgres@/postgres?host={host}"
    server.cleanup()


def run_scenario(pg_url: str, scenario):
    async def main():
        engine = create_async_engine(pg_url)
        async with engine.begin() as conn:
            await conn.execute(text("DROP SCHEMA public CASCADE"))
            await conn.execute(text("CREATE SCHEMA public"))
            await conn.run_sync(db_models.Base.metadata.create_all)
            await conn.execute(text("CREATE SCHEMA IF NOT EXISTS auth"))
            await conn.execute(text("""
                CREATE TABLE IF NOT EXISTS auth.sessions (
                    id TEXT PRIMARY KEY,
                    user_id TEXT NOT NULL,
                    not_after TIMESTAMPTZ
                )
            """))
            await conn.execute(text("""
                CREATE TABLE IF NOT EXISTS lifelink_user_sessions (
                    session_id VARCHAR(128) PRIMARY KEY,
                    user_id VARCHAR(128) NOT NULL,
                    device_used VARCHAR(255) NOT NULL DEFAULT 'unknown',
                    ip_address VARCHAR(64),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    expires_at TIMESTAMPTZ,
                    revoked_at TIMESTAMPTZ,
                    revoked_by VARCHAR(128),
                    status VARCHAR(16) NOT NULL DEFAULT 'active'
                        CHECK (status IN ('active', 'revoked', 'expired'))
                )
            """))
            await conn.execute(text("""
                CREATE TABLE IF NOT EXISTS lifelink_security_subject_blocks (
                    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                    user_id UUID NOT NULL,
                    blocked_until TIMESTAMPTZ NOT NULL,
                    reason VARCHAR(500) NOT NULL,
                    created_by VARCHAR(128) NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    revoked_at TIMESTAMPTZ,
                    revoked_by VARCHAR(128),
                    CHECK (length(btrim(reason)) >= 5),
                    CHECK ((revoked_at IS NULL AND revoked_by IS NULL) OR
                           (revoked_at IS NOT NULL AND revoked_by IS NOT NULL))
                )
            """))
            await conn.execute(text("""
                CREATE UNIQUE INDEX IF NOT EXISTS ux_lifelink_security_subject_blocks_unrevoked_user
                    ON lifelink_security_subject_blocks (user_id)
                    WHERE revoked_at IS NULL
            """))
            await conn.execute(text("""
                CREATE INDEX IF NOT EXISTS ix_lifelink_security_subject_blocks_expiry
                    ON lifelink_security_subject_blocks (blocked_until)
                    WHERE revoked_at IS NULL
            """))
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        current: dict[str, Any] = {"id": "nobody", "_session_factory": sessions}

        async def session_dependency():
            async with sessions() as session:
                yield session

        app.dependency_overrides[get_db_session] = session_dependency
        async def principal_dependency(session=Depends(get_db_session)):
            user_id = current["id"]
            session_id = f"test-session-{user_id}"
            await session.execute(
                text("INSERT INTO auth.sessions (id, user_id) VALUES (:session_id, :user_id) ON CONFLICT (id) DO NOTHING"),
                {"session_id": session_id, "user_id": user_id},
            )
            await session.commit()
            return Principal(
                subject=user_id,
                email=f"{user_id}@example.com",
                session_id=session_id,
            )

        app.dependency_overrides[get_postgres_principal] = principal_dependency
        transport = httpx.ASGITransport(app=app, raise_app_exceptions=False)
        try:
            async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:

                async def run_sql(statement: str):
                    async with engine.begin() as conn:
                        await conn.execute(text(statement))

                await scenario(client, current, run_sql)
        finally:
            app.dependency_overrides.clear()
            await engine.dispose()

    asyncio.run(main())


def new_user(label: str) -> str:
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"lifelink-test:{label}:{uuid.uuid4().hex}"))


def request_payload(requester_id: str, *, hours: float = 1.0) -> dict:
    return {
        "requester_id": requester_id,
        "blood_type": "O+",
        "units": 2,
        "urgency": "urgent",
        "response_deadline": (datetime.now(UTC) + timedelta(hours=hours)).isoformat(),
        "location": {
            "facility_id": None,
            "facility_name": "Test Hospital",
            "area": "Tacloban",
            "latitude": 11.2433,
            "longitude": 125.0,
            "precision_meters": 100,
            "verified": False,
        },
        "contact_method": "in_app",
        "note": "",
        "genuine_request_confirmed": True,
        "sharing_consent_confirmed": True,
        "ai_matching_enabled": True,
        "idempotency_key": uuid.uuid4().hex,
    }


async def create_account(client, current, user_id: str) -> None:
    """A normal account first — no donor credentials required."""
    current["id"] = user_id
    response = await client.put(
        "/v1/profile",
        json={"role": "requester", "display_name": "Test User", "can_request": True, "can_donate": False},
    )
    assert response.status_code == 200, response.text


async def opt_in_donor(client, current, user_id: str, *, availability: str = "available", blood_type: str = "O+") -> dict:
    current["id"] = user_id
    response = await client.put(
        "/v1/donor-profile",
        json={
            "blood_type": blood_type,
            "latitude": 11.2440,
            "longitude": 125.0010,
            "area": "Tacloban",
            "service_radius_km": 15,
            "availability_status": availability,
            "notifications_enabled": True,
        },
    )
    assert response.status_code == 200, response.text
    # The normal app follows profile save with a dedicated GPS presence write.
    # Keeping this in the helper makes matching tests model the real client flow.
    current["id"] = user_id
    presence = await client.post(
        "/v1/donor-profile/presence",
        json={"latitude": 11.2440, "longitude": 125.0010, "precision_meters": 35},
    )
    assert presence.status_code == 200, presence.text
    return response.json()


async def submit_request(client, current, requester_id: str, **kwargs) -> dict:
    current["id"] = requester_id
    response = await client.post("/v1/emergency-requests", json=request_payload(requester_id, **kwargs))
    assert response.status_code == 201, response.text
    return response.json()


def test_presence_migration_does_not_backfill_availability_timestamps(pg_url, monkeypatch):
    monkeypatch.setenv("LIFELINK_AUTH_REQUIRED", "false")
    monkeypatch.delenv("RENDER", raising=False)
    monkeypatch.delenv("RENDER_SERVICE_ID", raising=False)

    async def scenario():
        engine = create_async_engine(pg_url)
        monkeypatch.setattr(db, "engine", engine)
        try:
            async with engine.begin() as connection:
                await connection.execute(text("DROP SCHEMA public CASCADE"))
                await connection.execute(text("CREATE SCHEMA public"))
                await connection.run_sync(db_models.Base.metadata.create_all)
                # Simulate a database from before presence freshness and provider
                # provenance were introduced. A recent availability timestamp does
                # not prove a recent GPS fix or its reported provider.
                await connection.execute(text("ALTER TABLE donors DROP COLUMN last_presence_at CASCADE"))
                await connection.execute(text("ALTER TABLE donors DROP COLUMN last_location_provider CASCADE"))
                await connection.execute(text(
                    "INSERT INTO donors (id, user_id, display_name, blood_type, latitude, longitude, "
                    "available, availability_updated_at, verified, service_radius_km, "
                    "last_location_precision_meters, estimated_response_probability, donor_note, "
                    "preferred_contact_method, profile_visible, map_visible, exact_location_sharing_enabled) "
                    "VALUES ('legacy-backfill-test', 'legacy-backfill-test', 'Legacy donor', 'O+', "
                    "11.244, 125.001, TRUE, now(), FALSE, 15, 500, 0.5, '', 'in_app', TRUE, FALSE, FALSE)"
                ))

            await db.create_all_tables()
            async with engine.begin() as connection:
                remains_unknown_after_migration = await connection.scalar(text(
                    "SELECT last_presence_at IS NULL "
                    "FROM donors WHERE id = 'legacy-backfill-test'"
                ))
                provider_column_exists = await connection.scalar(text(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.columns "
                    "WHERE table_name = 'donors' AND column_name = 'last_location_provider')"
                ))
                provider_constraint_exists = await connection.scalar(text(
                    "SELECT EXISTS (SELECT 1 FROM pg_constraint "
                    "WHERE conname = 'ck_donors_last_location_provider')"
                ))
                await connection.execute(text(
                    "UPDATE donors SET availability_updated_at = now() "
                    "WHERE id = 'legacy-backfill-test'"
                ))

            # Later startups must not reinterpret a recent availability change as a GPS fix.
            await db.create_all_tables()
            async with engine.begin() as connection:
                remains_null = await connection.scalar(text(
                    "SELECT last_presence_at IS NULL FROM donors WHERE id = 'legacy-backfill-test'"
                ))
            assert remains_unknown_after_migration is True
            assert provider_column_exists is True
            assert provider_constraint_exists is True
            assert remains_null is True
        finally:
            await engine.dispose()

    asyncio.run(scenario())


def test_account_creation_does_not_require_donor_credentials(pg_url):
    """A user can create an account and use the app without a donor profile."""

    async def scenario(client, current, run_sql):
        user = new_user("user")
        await create_account(client, current, user)

        # No donor profile exists yet.
        current["id"] = user
        missing = await client.get("/v1/donor-profile")
        assert missing.status_code == 404

        # The account can still create a request.
        created = await submit_request(client, current, user)
        assert created["request_id"]

    run_scenario(pg_url, scenario)


def test_donor_profile_create_get_and_update(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("donor")
        await create_account(client, current, user)

        created = await opt_in_donor(client, current, user)
        assert created["user_id"] == user
        assert created["blood_type"] == "O+"
        assert created["availability_status"] == "available"
        assert created["verified"] is False, "a client can never mark itself verified"
        assert created["notifications_enabled"] is True

        current["id"] = user
        fetched = await client.get("/v1/donor-profile")
        assert fetched.status_code == 200, fetched.text
        assert fetched.json()["blood_type"] == "O+"

        # Update: change blood type and turn notifications off.
        updated = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "A-",
                "latitude": 11.25,
                "longitude": 125.01,
                "area": "Palo",
                "service_radius_km": 20,
                "availability_status": "paused",
                "notifications_enabled": False,
            },
        )
        assert updated.status_code == 200, updated.text
        body = updated.json()
        assert body["blood_type"] == "A-"
        assert body["area"] == "Palo"
        assert body["availability_status"] == "paused"
        assert body["notifications_enabled"] is False
        assert body["verified"] is False

    run_scenario(pg_url, scenario)


def test_availability_toggle(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("donor")
        await create_account(client, current, user)
        await opt_in_donor(client, current, user, availability="offline")

        current["id"] = user
        toggled = await client.patch("/v1/donor-profile/availability", json={"availability_status": "available"})
        assert toggled.status_code == 200, toggled.text
        assert toggled.json()["availability_status"] == "available"

        # Repeating the same value is a no-op and must not create another
        # availability transition audit event.
        repeated = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert repeated.status_code == 200, repeated.text
        async with current["_session_factory"]() as audit_session:
            audit_count = await audit_session.scalar(
                text(
                    "SELECT count(*) FROM audit_events "
                    "WHERE actor_id = :user_id AND action = 'donor_availability_changed'"
                ),
                {"user_id": user},
            )
        assert audit_count == 1

        toggled = await client.patch("/v1/donor-profile/availability", json={"availability_status": "paused"})
        assert toggled.status_code == 200, toggled.text
        assert toggled.json()["availability_status"] == "paused"

    run_scenario(pg_url, scenario)



def test_availability_mirror_failure_rolls_back_profile_preference(pg_url, monkeypatch):
    original_get_by_identity = SqlAlchemyDonorStore.get_by_identity

    async def fail_mirror(self, user_id: str):
        raise RuntimeError("synthetic operational-row mirror failure")

    async def scenario(client, current, run_sql):
        user = new_user("donor-availability-atomic")
        await create_account(client, current, user)
        await opt_in_donor(client, current, user, availability="offline")

        monkeypatch.setattr(SqlAlchemyDonorStore, "get_by_identity", fail_mirror)
        current["id"] = user
        failed = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert failed.status_code >= 500

        monkeypatch.setattr(SqlAlchemyDonorStore, "get_by_identity", original_get_by_identity)
        current["id"] = user
        profile = await client.get("/v1/donor-profile")
        assert profile.status_code == 200, profile.text
        assert profile.json()["availability_status"] == "offline"

        async with current["_session_factory"]() as session:
            donor_row = await original_get_by_identity(SqlAlchemyDonorStore(session), user)
        assert donor_row is not None
        assert donor_row.available is False

    run_scenario(pg_url, scenario)


def test_repeated_available_request_retries_failed_match_recomputation(pg_url, monkeypatch):
    calls = 0

    async def flaky_recompute(self, donor_id: str):
        nonlocal calls
        calls += 1
        if calls == 1:
            raise RuntimeError("synthetic transient match recomputation failure")

    async def scenario(client, current, run_sql):
        user = new_user("donor-recompute-retry")
        await create_account(client, current, user)
        await opt_in_donor(client, current, user, availability="offline")
        monkeypatch.setattr(SqlAlchemyDonorStore, "recompute_matches_for_donor", flaky_recompute)
        current["id"] = user

        first = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert first.status_code == 200, first.text
        assert calls == 1

        # The availability write already committed; retrying the same state
        # must retry the best-effort match recomputation after its transient failure.
        second = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert second.status_code == 200, second.text
        assert calls == 2

    run_scenario(pg_url, scenario)


def test_unverified_profile_donor_is_never_matched(pg_url):
    """The core gating rule: an unverified profile donor is excluded."""

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        # Opts in and turns availability on, but is not verified yet.
        await opt_in_donor(client, current, donor, availability="available")

        created = await submit_request(client, current, requester)
        assert created["matches"] == [], "an unverified donor must not be matched"

        # The operational donor row must not be marked available either.
        async with create_async_engine(pg_url).connect() as conn:
            row = (
                await conn.execute(
                    text("SELECT available, verified FROM donors WHERE user_id = :u"), {"u": donor}
                )
            ).one()
        assert row[0] is False, "an unverified donor must never be marked available"
        assert row[1] is False

    run_scenario(pg_url, scenario)


def test_verified_and_available_profile_donor_is_matched(pg_url):
    """Once verified and available, the profile donor is matched."""

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")

        # An admin verifies the donor (server-controlled), then the donor
        # re-asserts availability so the operational row picks up the change.
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        toggled = await client.patch("/v1/donor-profile/availability", json={"availability_status": "available"})
        assert toggled.status_code == 200, toggled.text
        assert toggled.json()["verified"] is True

        created = await submit_request(client, current, requester)
        assert [m["donor_id"] for m in created["matches"]] == [donor]

        # The donor sees the request in their inbox.
        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [created["request_id"]]

    run_scenario(pg_url, scenario)


def test_matched_donor_can_view_shared_request_location_and_access_is_audited(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester, stranger = (
            new_user("request-location-donor"),
            new_user("request-location-requester"),
            new_user("request-location-stranger"),
        )
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        enabled = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert enabled.status_code == 200, enabled.text

        created = await submit_request(client, current, requester)
        request_id = created["request_id"]
        location_path = f"/v1/donors/{donor}/requests/{request_id}/location"

        current["id"] = donor
        visible = await client.get(location_path)
        assert visible.status_code == 200, visible.text
        body = visible.json()
        assert body == {
            "request_id": request_id,
            "latitude": 11.2433,
            "longitude": 125.0,
            "precision_meters": 100,
            "source": "unknown",
        }

        # Consent is re-checked for every read, not trusted only from creation.
        await run_sql(
            f"UPDATE emergency_requests SET sharing_consent_confirmed = FALSE WHERE id = '{request_id}'"
        )
        consent_revoked = await client.get(location_path)
        assert consent_revoked.status_code == 403
        await run_sql(
            f"UPDATE emergency_requests SET sharing_consent_confirmed = TRUE WHERE id = '{request_id}'"
        )

        # A different account cannot impersonate the matched donor.
        current["id"] = stranger
        denied = await client.get(location_path)
        assert denied.status_code == 403

        # Requesters cannot call the donor-only location route either.
        current["id"] = requester
        requester_denied = await client.get(location_path)
        assert requester_denied.status_code == 403

        async with current["_session_factory"]() as session:
            events = list((await session.scalars(
                select(db_models.AuditEvent).where(
                    db_models.AuditEvent.action == "donor_request_location_viewed",
                    db_models.AuditEvent.request_id == request_id,
                    db_models.AuditEvent.actor_id == donor,
                )
            )).all())
        assert len(events) == 1
        assert events[0].event_metadata == {"precision_meters": 100}
        assert "latitude" not in events[0].event_metadata
        assert "longitude" not in events[0].event_metadata

        # Once the request is cancelled it disappears from the eligible inbox,
        # so its location is no longer disclosed.
        current["id"] = requester
        cancelled = await client.post(f"/v1/emergency-requests/{request_id}/cancel")
        assert cancelled.status_code == 200, cancelled.text
        current["id"] = donor
        closed_request = await client.get(location_path)
        assert closed_request.status_code == 403

    run_scenario(pg_url, scenario)




def test_donor_request_map_returns_one_verified_facility_pin_per_eligible_request(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester, requester_two, stranger = (
            new_user("request-map-donor"),
            new_user("request-map-requester"),
            new_user("request-map-requester-two"),
            new_user("request-map-stranger"),
        )
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        enabled = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert enabled.status_code == 200, enabled.text

        created = await submit_request(client, current, requester)
        second_created = await submit_request(client, current, requester_two)
        request_id = created["request_id"]
        second_request_id = second_created["request_id"]
        facility_id = "verified-facility-map-test"
        await run_sql(
            "INSERT INTO facilities (id, name, area, latitude, longitude, verified) "
            f"VALUES ('{facility_id}', 'Verified Test Hospital', 'Tacloban', 11.2500, 125.0100, TRUE)"
        )
        await run_sql(
            "UPDATE emergency_requests "
            f"SET facility_id = '{facility_id}' WHERE id IN ('{request_id}', '{second_request_id}')"
        )

        current["id"] = donor
        pins = await client.get(f"/v1/donors/{donor}/request-map")
        assert pins.status_code == 200, pins.text
        assert len(pins.json()) == 2
        assert {pin["request_id"] for pin in pins.json()} == {request_id, second_request_id}
        assert all(pin["blood_type"] == "O+" for pin in pins.json())
        assert all(pin["facility_name"] == "Verified Test Hospital" for pin in pins.json())
        assert all(pin["latitude"] == 11.25 for pin in pins.json())
        assert all(pin["longitude"] == 125.01 for pin in pins.json())
        assert all(pin["source"] == "verified_facility" for pin in pins.json())
        assert all(pin["latitude"] != 11.2433 for pin in pins.json())
        assert all(pin["longitude"] != 125.0 for pin in pins.json())

        current["id"] = stranger
        denied = await client.get(f"/v1/donors/{donor}/request-map")
        assert denied.status_code == 403

        await run_sql(f"UPDATE facilities SET verified = FALSE WHERE id = '{facility_id}'")
        current["id"] = donor
        hidden = await client.get(f"/v1/donors/{donor}/request-map")
        assert hidden.status_code == 200
        assert hidden.json() == []

    run_scenario(pg_url, scenario)




def test_verified_but_unavailable_profile_donor_is_excluded(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")

        # Verified, but the donor pauses availability.
        current["id"] = donor
        await client.patch("/v1/donor-profile/availability", json={"availability_status": "paused"})

        created = await submit_request(client, current, requester)
        assert created["matches"] == [], "a verified but unavailable donor must not be matched"

    run_scenario(pg_url, scenario)


def test_blood_type_mismatch_is_excluded(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        # Requester needs O+; an AB- donor is not compatible.
        await opt_in_donor(client, current, donor, availability="available", blood_type="AB-")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        await client.patch("/v1/donor-profile/availability", json={"availability_status": "available"})

        created = await submit_request(client, current, requester)
        assert created["matches"] == [], "an incompatible blood type must not be matched"

    run_scenario(pg_url, scenario)


def test_opt_out_stops_matching(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        await client.patch("/v1/donor-profile/availability", json={"availability_status": "available"})

        created = await submit_request(client, current, requester)
        assert [m["donor_id"] for m in created["matches"]] == [donor]

        # Opt out.
        current["id"] = donor
        removed = await client.delete("/v1/donor-profile")
        assert removed.status_code == 204, removed.text
        assert (await client.get("/v1/donor-profile")).status_code == 404

        # Close the first request before creating another for this requester.
        current["id"] = requester
        closed = await client.post(f"/v1/emergency-requests/{created['request_id']}/cancel")
        assert closed.status_code == 200, closed.text

        # A new request no longer matches the opted-out donor.
        created = await submit_request(client, current, requester)
        assert created["matches"] == []

    run_scenario(pg_url, scenario)


def test_matching_recipient_sees_only_minimum_donor_details(pg_url):
    """PII privacy: a match exposes no coordinates, contact details, or email."""

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        await client.patch("/v1/donor-profile/availability", json={"availability_status": "available"})

        created = await submit_request(client, current, requester)
        assert len(created["matches"]) == 1
        match = created["matches"][0]
        # Minimum necessary details only.
        assert set(match.keys()) <= {
            "donor_id",
            "display_name",
            "blood_type",
            "distance_km",
            "estimated_travel_minutes",
            "score",
            "explanation",
        }
        for forbidden in ("latitude", "longitude", "email", "phone", "contact_email", "fcm_token"):
            assert forbidden not in match, f"match must not expose {forbidden}"

    run_scenario(pg_url, scenario)


def test_donor_profile_requires_authentication(pg_url):
    async def scenario(client, current, run_sql):
        current["id"] = "development-user"
        response = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "O+",
                "latitude": 11.24,
                "longitude": 125.0,
                "service_radius_km": 15,
                "availability_status": "available",
            },
        )
        assert response.status_code == 401

    run_scenario(pg_url, scenario)


def test_unknown_blood_type_is_rejected(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("donor")
        await create_account(client, current, user)
        current["id"] = user
        response = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "UNKNOWN",
                "latitude": 11.24,
                "longitude": 125.0,
                "service_radius_km": 15,
                "availability_status": "available",
            },
        )
        assert response.status_code == 400

    run_scenario(pg_url, scenario)


def test_saved_donor_profile_remains_matchable_without_recent_gps_presence(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        current["id"] = donor
        created = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "O+",
                "latitude": 11.2440,
                "longitude": 125.0010,
                "area": "Tacloban",
                "service_radius_km": 15,
                "availability_status": "available",
                "notifications_enabled": True,
            },
        )
        assert created.status_code == 200, created.text
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        enabled = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert enabled.status_code == 200, enabled.text

        # Saved profile/service-area coordinates support discovery; missing GPS
        # freshness must not silently change the donor's explicit availability.
        created_request = await submit_request(client, current, requester)
        assert any(match["donor_id"] == donor for match in created_request["matches"])

    run_scenario(pg_url, scenario)


def test_stale_donor_presence_does_not_remove_explicit_availability(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        changed = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert changed.status_code == 200, changed.text

        # A stale GPS snapshot affects location freshness only, not willingness.
        await run_sql(
            f"UPDATE donors SET last_presence_at = now() - interval '2 days' "
            f"WHERE user_id = '{donor}'"
        )
        created = await submit_request(client, current, requester)
        assert any(match["donor_id"] == donor for match in created["matches"])

    run_scenario(pg_url, scenario)


def test_deprecated_presence_sweeper_never_changes_availability(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("presence-stays-available")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        enabled = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert enabled.status_code == 200, enabled.text
        await run_sql(
            f"UPDATE donors SET last_presence_at = now() - interval '2 days' "
            f"WHERE user_id = '{donor}'"
        )
        async with current["_session_factory"]() as session:
            expired_count = await SqlAlchemyDonorProfileStore(session).expire_stale_presence()
            donor_row = await session.scalar(
                select(db_models.Donor).where(db_models.Donor.user_id == donor)
            )
        assert expired_count == 0
        assert donor_row is not None and donor_row.available is True

    run_scenario(pg_url, scenario)


def test_manual_pin_is_persisted_without_recording_device_presence(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("manual-pin-provenance")
        await create_account(client, current, donor)
        current["id"] = donor
        response = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "O+",
                "latitude": 11.2440,
                "longitude": 125.0010,
                "location_source": "manual_pin",
                "area": "Tacloban",
                "service_radius_km": 15,
                "availability_status": "offline",
            },
        )
        assert response.status_code == 200, response.text
        assert response.json()["location_source"] == "manual_pin"
        async with current["_session_factory"]() as session:
            profile = await session.get(db_models.DonorProfile, donor)
            operational = await session.scalar(
                select(db_models.Donor).where(db_models.Donor.user_id == donor)
            )
            presence_events = list((await session.scalars(
                select(db_models.AuditEvent).where(
                    db_models.AuditEvent.actor_id == donor,
                    db_models.AuditEvent.action == "donor_presence_recorded",
                )
            )).all())
        assert profile is not None and profile.location_source == "manual_pin"
        assert operational is not None and operational.location_source == "manual_pin"
        assert operational.last_presence_at is None
        assert operational.last_location_provider is None
        assert operational.last_location_precision_meters == 10_000
        assert presence_events == []

        observed = await client.post(
            "/v1/donor-profile/presence",
            json={
                "latitude": 11.2501,
                "longitude": 125.0102,
                "precision_meters": 35,
                "provider": "fused",
            },
        )
        assert observed.status_code == 200, observed.text
        assert observed.json()["location_source"] == "device"
        async with current["_session_factory"]() as session:
            profile = await session.get(db_models.DonorProfile, donor)
            operational = await session.scalar(
                select(db_models.Donor).where(db_models.Donor.user_id == donor)
            )
        assert profile is not None and profile.location_source == "device"
        assert operational is not None and operational.location_source == "device"
        assert operational.last_presence_at is not None

        # Editing back to a manual pin updates the operational coordinates,
        # while explicitly clearing the previous device-freshness metadata.
        manual_update = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "O+",
                "latitude": 11.2600,
                "longitude": 125.0200,
                "location_source": "manual_pin",
                "area": "Tacloban",
                "service_radius_km": 15,
                "availability_status": "offline",
            },
        )
        assert manual_update.status_code == 200, manual_update.text
        async with current["_session_factory"]() as session:
            operational = await session.scalar(
                select(db_models.Donor).where(db_models.Donor.user_id == donor)
            )
        assert operational is not None
        assert float(operational.latitude) == pytest.approx(11.2600)
        assert float(operational.longitude) == pytest.approx(125.0200)
        assert operational.location_source == "manual_pin"
        assert operational.last_presence_at is None
        assert operational.last_location_provider is None

    run_scenario(pg_url, scenario)


def test_donor_presence_updates_location_and_server_freshness(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("donor")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        await run_sql(f"UPDATE donor_profiles SET verified = TRUE WHERE user_id = '{donor}'")
        current["id"] = donor
        enabled = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert enabled.status_code == 200, enabled.text

        response = await client.post(
            "/v1/donor-profile/presence",
            json={
                "latitude": 11.2501,
                "longitude": 125.0102,
                "precision_meters": 35,
                "provider": "fused",
            },
        )
        assert response.status_code == 200, response.text
        assert response.json()["latitude"] == pytest.approx(11.2501)
        assert response.json()["longitude"] == pytest.approx(125.0102)
        async with current["_session_factory"]() as session:
            reported_provider = await session.scalar(
                select(db_models.Donor.last_location_provider).where(db_models.Donor.user_id == donor)
            )
            presence_events = list((await session.scalars(
                select(db_models.AuditEvent).where(
                    db_models.AuditEvent.actor_id == donor,
                    db_models.AuditEvent.action == "donor_presence_recorded",
                )
            )).all())
        assert reported_provider == "fused"
        assert len(presence_events) == 2  # opt-in helper heartbeat plus this update
        assert presence_events[-1].event_metadata == {
            "provider": "fused",
            "precision_bucket": "medium",
        }
        assert "latitude" not in presence_events[-1].event_metadata
        assert "longitude" not in presence_events[-1].event_metadata
        assert "precision_meters" not in presence_events[-1].event_metadata

        invalid_provider = await client.post(
            "/v1/donor-profile/presence",
            json={
                "latitude": 11.2501,
                "longitude": 125.0102,
                "precision_meters": 35,
                "provider": "arbitrary-device-identifier",
            },
        )
        assert invalid_provider.status_code == 422

        # Prove a fresh, verified, explicitly available donor is matchable first.
        current["id"] = new_user("requester")
        fresh = await submit_request(client, current, new_user("requester"))
        assert [match["donor_id"] for match in fresh["matches"]] == [donor]

        # GPS freshness is descriptive only; the donor remains matchable while
        # their explicit availability and independent eligibility are unchanged.
        await run_sql(
            f"UPDATE donors SET last_presence_at = now() - interval '2 days' "
            f"WHERE id = '{donor}'"
        )
        stale = await submit_request(client, current, new_user("requester"))
        assert [match["donor_id"] for match in stale["matches"]] == [donor]

    run_scenario(pg_url, scenario)

def test_donor_presence_audit_failure_rolls_back_location_update(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("donor-presence-rollback")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        async with current["_session_factory"]() as session:
            before = await session.scalar(
                select(db_models.Donor).where(db_models.Donor.user_id == donor)
            )
            assert before is not None
            old_latitude = before.latitude
            old_longitude = before.longitude
            old_presence_at = before.last_presence_at
            old_provider = before.last_location_provider
            old_event_id = await session.scalar(
                select(db_models.AuditEvent.id).where(
                    db_models.AuditEvent.actor_id == donor,
                    db_models.AuditEvent.action == "donor_presence_recorded",
                )
            )
        await run_sql(
            "CREATE OR REPLACE FUNCTION reject_donor_presence_audit() RETURNS trigger "
            "LANGUAGE plpgsql AS $$ BEGIN "
            "IF NEW.action = 'donor_presence_recorded' THEN "
            "RAISE EXCEPTION 'forced donor presence audit failure'; "
            "END IF; RETURN NEW; END $$"
        )
        await run_sql(
            "CREATE TRIGGER reject_donor_presence_audit_trigger "
            "BEFORE INSERT ON audit_events FOR EACH ROW "
            "EXECUTE FUNCTION reject_donor_presence_audit()"
        )

        current["id"] = donor
        failed = await client.post(
            "/v1/donor-profile/presence",
            json={
                "latitude": 11.2501,
                "longitude": 125.0102,
                "precision_meters": 35,
                "provider": "gps",
            },
        )
        assert failed.status_code == 503, failed.text
        async with current["_session_factory"]() as session:
            after = await session.scalar(
                select(db_models.Donor).where(db_models.Donor.user_id == donor)
            )
            event_count = await session.scalar(
                select(db_models.AuditEvent.id).where(
                    db_models.AuditEvent.actor_id == donor,
                    db_models.AuditEvent.action == "donor_presence_recorded",
                )
            )
        assert after is not None
        assert after.latitude == old_latitude
        assert after.longitude == old_longitude
        assert after.last_presence_at == old_presence_at
        assert after.last_location_provider == old_provider
        assert event_count == old_event_id

    run_scenario(pg_url, scenario)

def test_legacy_donor_profile_create_and_update_are_audited_without_values(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("legacy-profile-audit")
        await create_account(client, current, donor)
        payload = {
            "donor_id": donor,
            "display_name": "Private Donor Name",
            "blood_type": "O+",
            "latitude": 11.2440,
            "longitude": 125.0010,
            "service_radius_km": 15,
            "donor_note": "Private donor note",
            "preferred_contact_method": "in_app",
            "pause_reason": None,
            "profile_visible": True,
        }
        current["id"] = donor
        created = await client.put(f"/v1/donors/{donor}", json=payload)
        assert created.status_code == 200, created.text
        async with current["_session_factory"]() as session:
            created_event = await session.scalar(
                select(db_models.AuditEvent).where(
                    db_models.AuditEvent.actor_id == donor,
                    db_models.AuditEvent.action == "donor_profile_created",
                )
            )
        assert created_event is not None
        assert created_event.donor_id == donor
        assert set(created_event.event_metadata["changed_fields"]) == {
            "blood_type",
            "can_donate",
            "display_name",
            "donor_note",
            "pause_reason",
            "preferred_contact_method",
            "profile_visible",
            "service_radius_km",
        }
        assert "Private Donor Name" not in str(created_event.event_metadata)
        assert "Private donor note" not in str(created_event.event_metadata)

        payload["display_name"] = "Updated Private Name"
        current["id"] = donor
        updated = await client.put(f"/v1/donors/{donor}", json=payload)
        assert updated.status_code == 200, updated.text
        async with current["_session_factory"]() as session:
            updated_event = await session.scalar(
                select(db_models.AuditEvent).where(
                    db_models.AuditEvent.actor_id == donor,
                    db_models.AuditEvent.action == "donor_profile_updated",
                )
            )
        assert updated_event is not None
        assert updated_event.event_metadata == {"changed_fields": ["display_name"]}
        assert "Updated Private Name" not in str(updated_event.event_metadata)

    run_scenario(pg_url, scenario)


def test_legacy_donor_profile_audit_failure_rolls_back_profile_write(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("legacy-profile-rollback")
        await create_account(client, current, donor)
        await run_sql(
            "CREATE OR REPLACE FUNCTION reject_legacy_donor_profile_audit() RETURNS trigger "
            "LANGUAGE plpgsql AS 'BEGIN "
            "IF NEW.action IN (''donor_profile_created'', ''donor_profile_updated'') THEN "
            "RAISE EXCEPTION ''forced legacy donor profile audit failure''; "
            "END IF; RETURN NEW; END;'"
        )
        await run_sql(
            "CREATE TRIGGER reject_legacy_donor_profile_audit_trigger "
            "BEFORE INSERT ON audit_events FOR EACH ROW "
            "EXECUTE FUNCTION reject_legacy_donor_profile_audit()"
        )
        current["id"] = donor
        response = await client.put(
            f"/v1/donors/{donor}",
            json={
                "donor_id": donor,
                "display_name": "Rollback Donor",
                "blood_type": "O+",
                "latitude": 11.2440,
                "longitude": 125.0010,
                "service_radius_km": 15,
                "donor_note": "",
                "preferred_contact_method": "in_app",
                "pause_reason": None,
                "profile_visible": True,
            },
        )
        assert response.status_code == 503, response.text
        async with current["_session_factory"]() as session:
            donor_row = await session.scalar(
                select(db_models.Donor).where(db_models.Donor.user_id == donor)
            )
            profile = await session.get(db_models.LifeLinkProfile, donor)
        assert donor_row is None
        assert profile is not None and profile.can_donate is False

    run_scenario(pg_url, scenario)


def test_legacy_donor_presence_is_audited_without_location_data(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("legacy-presence")
        await create_account(client, current, donor)
        await opt_in_donor(client, current, donor, availability="available")
        current["id"] = donor
        response = await client.post(
            f"/v1/donors/{donor}/presence",
            json={
                "latitude": 11.2510,
                "longitude": 125.0110,
                "precision_meters": 250,
                "provider": "network",
            },
        )
        assert response.status_code == 200, response.text
        async with current["_session_factory"]() as session:
            events = list((await session.scalars(
                select(db_models.AuditEvent)
                .where(
                    db_models.AuditEvent.actor_id == donor,
                    db_models.AuditEvent.action == "donor_presence_recorded",
                )
                .order_by(db_models.AuditEvent.created_at)
            )).all())
        assert len(events) == 2
        assert events[-1].donor_id == donor
        assert events[-1].event_metadata == {
            "provider": "network",
            "precision_bucket": "low",
        }
        assert "latitude" not in events[-1].event_metadata
        assert "longitude" not in events[-1].event_metadata

    run_scenario(pg_url, scenario)

