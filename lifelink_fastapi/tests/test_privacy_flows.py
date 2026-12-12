"""End-to-end tests for the confirmed LifeLink privacy behavior.

These run against a real PostgreSQL (via ``pgserver``) so they exercise the
actual enum, timestamptz, and unique-constraint behavior the hosted database
uses. Without ``pgserver`` the module is skipped, so CI and Docker builds are
unaffected.

Covered:
* the donor map exposes approximate areas and freshness only, never exact pins;
* donor map visibility is opt-in and hiding revokes live shares;
* exact location is disclosed only to the matched requester, only while a live
  share exists, and expires when the request ends;
* conversations are scoped to the requester and donor of one request;
* contact details are hidden by default and every explicit share is audited.
"""
from __future__ import annotations

import asyncio
import tempfile
import uuid
from datetime import UTC, datetime, timedelta
from urllib.parse import parse_qs, urlsplit

import pytest
from fastapi import Depends

pgserver = pytest.importorskip("pgserver")

import httpx
from sqlalchemy import event, select, text
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from app import db_models, main_postgres
from app.db import get_db_session
from app.main_postgres import app
from app.security import Principal, get_postgres_principal

db_models.GeographyPoint.get_col_spec = lambda self, **kw: "TEXT"  # type: ignore[method-assign]


@pytest.fixture(scope="module")
def pg_url() -> str:
    server = pgserver.get_server(tempfile.mkdtemp(prefix="lifelink-privacy-pg-"))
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
            await conn.execute(text(
                "ALTER TABLE lifelink_security_subject_blocks ENABLE ROW LEVEL SECURITY"
            ))
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        current = {"id": "nobody", "sessions": sessions, "engine": engine}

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
                        result = await conn.execute(text(statement))
                        return result.fetchall() if result.returns_rows else None

                await scenario(client, current, run_sql)
        finally:
            app.dependency_overrides.clear()
            await engine.dispose()

    asyncio.run(main())


def new_user(label: str) -> str:
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"lifelink-test:{label}:{uuid.uuid4().hex}"))


def request_payload(requester_id: str, *, blood_type: str = "O+", hours: float = 1.0) -> dict:
    return {
        "requester_id": requester_id,
        "blood_type": blood_type,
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


def test_requester_location_source_is_persisted_and_idempotency_ignores_attribution(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        payload = request_payload(requester)
        payload["location"]["source"] = "manual_pin"
        current["id"] = requester

        created = await client.post("/v1/emergency-requests", json=payload)
        assert created.status_code == 201, created.text
        request_id = created.json()["request_id"]
        stored = await run_sql(
            "SELECT requester_location_source FROM emergency_requests "
            f"WHERE id = '{request_id}'"
        )
        assert stored == [("manual_pin",)]

        # Attribution is not request intent: retrying the same request with a
        # different client-reported source must return the original request.
        retry_payload = {**payload, "location": {**payload["location"], "source": "facility"}}
        retried = await client.post("/v1/emergency-requests", json=retry_payload)
        assert retried.status_code == 201, retried.text
        assert retried.json()["request_id"] == request_id
        stored_after_retry = await run_sql(
            "SELECT requester_location_source FROM emergency_requests "
            f"WHERE id = '{request_id}'"
        )
        assert stored_after_retry == [("manual_pin",)]

        # Older app versions omit the field. They are recorded honestly as
        # unknown rather than having provenance guessed from coordinates.
        legacy_payload = request_payload(new_user("legacy-requester"))
        current["id"] = legacy_payload["requester_id"]
        legacy_created = await client.post("/v1/emergency-requests", json=legacy_payload)
        assert legacy_created.status_code == 201, legacy_created.text
        legacy_id = legacy_created.json()["request_id"]
        legacy_source = await run_sql(
            "SELECT requester_location_source FROM emergency_requests "
            f"WHERE id = '{legacy_id}'"
        )
        assert legacy_source == [("unknown",)]

    run_scenario(pg_url, scenario)


def test_emergency_request_creation_is_audited_without_sensitive_payload(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("audited-requester")
        current["id"] = requester
        payload = request_payload(requester)
        payload["note"] = "private clinical context"
        created = await client.post("/v1/emergency-requests", json=payload)
        assert created.status_code == 201, created.text
        request_id = created.json()["request_id"]

        events = await run_sql(
            "SELECT actor_id, action, request_id, metadata FROM audit_events "
            f"WHERE request_id = '{request_id}' AND action = 'emergency_request_created'"
        )
        assert len(events) == 1
        assert events[0][0:3] == (requester, "emergency_request_created", request_id)
        assert events[0][3] == {
            "status": "awaiting_responses",
            "matching_mode": "weighted",
            "match_count": 0,
        }
        assert "private clinical context" not in str(events[0][3])
        assert "latitude" not in str(events[0][3])
        assert "longitude" not in str(events[0][3])
        envelope = await run_sql(
            "SELECT log_id, actions, description, session_id, ip_address, timestamp, device_used, created_at "
            "FROM audit_events "
            f"WHERE request_id = '{request_id}' AND action = 'emergency_request_created'"
        )
        assert len(envelope) == 1
        assert envelope[0][0] is not None
        assert envelope[0][1] == "ADD"
        assert envelope[0][2] == "emergency request created"
        assert envelope[0][3] == f"test-session-{requester}"
        assert envelope[0][4] is not None
        assert envelope[0][5] is not None
        assert envelope[0][5] == envelope[0][7]
        assert envelope[0][6] == "Unknown device"

        # Idempotent retries return the original request and must not add a
        # second creation event.
        retried = await client.post("/v1/emergency-requests", json=payload)
        assert retried.status_code == 201, retried.text
        assert retried.json()["request_id"] == request_id
        count = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE request_id = '{request_id}' AND action = 'emergency_request_created'"
        )
        assert count == [(1,)]

    run_scenario(pg_url, scenario)


def test_emergency_request_rolls_back_when_creation_audit_fails(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("audit-failure-requester")
        current["id"] = requester
        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_request_creation_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'emergency_request_created' THEN "
                + "RAISE EXCEPTION 'injected request audit failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_request_creation_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_request_creation_audit()"
            )
        await trigger_engine.dispose()

        failed = await client.post(
            "/v1/emergency-requests",
            json=request_payload(requester),
        )
        assert failed.status_code == 503, failed.text
        stored = await run_sql(
            "SELECT COUNT(*) FROM emergency_requests "
            f"WHERE requester_id = '{requester}'"
        )
        events = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE actor_id = '{requester}' AND action = 'emergency_request_created'"
        )
        assert stored == [(0,)]
        assert events == [(0,)]

    run_scenario(pg_url, scenario)


async def setup_donor(
    client,
    current,
    donor_id: str,
    *,
    blood_type: str = "O+",
    latitude: float = 11.2440,
    longitude: float = 125.0010,
    map_visible: bool = False,
    exact_sharing: bool = False,
) -> None:
    current["id"] = donor_id
    profile = await client.put(
        "/v1/profile",
        json={"role": "donor", "display_name": "Test Donor", "can_request": True, "can_donate": True},
    )
    assert profile.status_code == 200, profile.text
    saved = await client.put(
        f"/v1/donors/{donor_id}",
        json={
            "donor_id": donor_id,
            "display_name": "Test Donor",
            "blood_type": blood_type,
            "latitude": latitude,
            "longitude": longitude,
            "service_radius_km": 15,
            "verified": False,
        },
    )
    assert saved.status_code == 200, saved.text
    available = await client.patch(f"/v1/donors/{donor_id}/availability", json={"availability": "available"})
    assert available.status_code == 200, available.text
    visibility = await client.put(
        f"/v1/donors/{donor_id}/map-visibility",
        json={"map_visible": map_visible, "exact_location_sharing_enabled": exact_sharing},
    )
    assert visibility.status_code == 200, visibility.text
    # Profile and availability writes do not refresh GPS presence; the
    # fixture models the separate location observation sent by the Android app.
    presence = await client.post(
        f"/v1/donors/{donor_id}/presence",
        json={"latitude": latitude, "longitude": longitude, "precision_meters": 35},
    )
    assert presence.status_code == 200, presence.text


async def submit_request(client, current, requester_id: str, **kwargs) -> dict:
    current["id"] = requester_id
    response = await client.post("/v1/emergency-requests", json=request_payload(requester_id, **kwargs))
    assert response.status_code == 201, response.text
    return response.json()


def test_donor_map_shows_approximate_areas_only(pg_url):
    async def scenario(client, current, run_sql):
        opted_out, shown, second_shown = new_user("donor"), new_user("donor"), new_user("donor")
        await setup_donor(client, current, opted_out, map_visible=False)
        await setup_donor(client, current, shown, map_visible=True)
        await setup_donor(client, current, second_shown, map_visible=True)
        # An old GPS observation remains discoverable, but is explicitly stale.
        await run_sql(
            f"UPDATE donors SET last_presence_at = now() - interval '2 days' "
            f"WHERE user_id = '{opted_out}'"
        )

        current["id"] = new_user("viewer")
        response = await client.get("/v1/donor-map")
        assert response.status_code == 200, response.text
        body = response.json()
        assert body["approximate_only"] is True
        # Approximate discovery is not gated by the legacy map-visible opt-in.
        # Each available, profile-visible donor contributes an anonymous pin.
        assert len(body["entries"]) == 3
        assert any(entry["is_stale"] for entry in body["entries"])
        entry = body["entries"][0]
        # Treat the public map response as an allowlisted privacy contract:
        # adding an identity, contact, or exact-location field must fail this test.
        assert set(entry) == {
            "area_label",
            "latitude",
            "longitude",
            "radius_meters",
            "blood_type",
            "availability",
            "freshness_at",
            "freshness_age_minutes",
            "is_stale",
        }
        assert -90 <= entry["latitude"] <= 90
        assert -180 <= entry["longitude"] <= 180
        assert entry["radius_meters"] >= 1000
        # Coarsened to the shared fixed 0.01-degree lower-bound grid.
        assert entry["latitude"] == 11.24
        assert entry["longitude"] == 125.0
        assert entry["latitude"] != 11.2440
        # No donor identity is exposed.
        assert "donor_id" not in entry
        assert "display_name" not in entry
        # A freshness timestamp is always present.
        assert entry["freshness_at"] is not None
        assert entry["freshness_age_minutes"] >= 0

    run_scenario(pg_url, scenario)


def test_donor_map_requires_authentication(pg_url):
    async def scenario(client, current, run_sql):
        current["id"] = "development-user"
        response = await client.get("/v1/donor-map")
        assert response.status_code == 401

    run_scenario(pg_url, scenario)


def test_hiding_from_map_revokes_live_location_share(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester, stranger = (
            new_user("donor"), new_user("requester"), new_user("stranger")
        )
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)

        location_share_path = (
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        current["id"] = stranger
        stranger_activation = await client.post(location_share_path)
        assert stranger_activation.status_code == 403, stranger_activation.text

        current["id"] = requester
        activated = await client.post(location_share_path)
        assert activated.status_code == 200, activated.text
        visible = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert visible.json()["shared"] is True

        # Donor hides from the map: the live share must be revoked immediately.
        current["id"] = donor
        hidden = await client.put(
            f"/v1/donors/{donor}/map-visibility",
            json={"map_visible": False, "exact_location_sharing_enabled": True},
        )
        assert hidden.status_code == 200, hidden.text

        current["id"] = requester
        # A requester cannot silently reactivate a share after the donor revoked
        # it, even though the donor's account-level opt-in remains enabled.
        reactivated = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        assert reactivated.status_code == 409, reactivated.text

        after = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert after.json()["shared"] is False
        assert after.json()["latitude"] is None
        assert after.json()["longitude"] is None

        # The repository must independently enforce the account-level opt-out,
        # even if a future caller bypasses the HTTP route's pre-check.
        from app.privacy_repositories import LocationSharingDisabledError, SqlAlchemyPrivacyStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        with pytest.raises(LocationSharingDisabledError):
            async with sessions() as session:
                await SqlAlchemyPrivacyStore(session).ensure_location_share(
                    created["request_id"],
                    donor,
                    requester,
                    datetime.now(UTC) + timedelta(hours=1),                )
        await engine.dispose()

    run_scenario(pg_url, scenario)


def test_exact_location_read_is_audited_without_coordinates_and_deduplicated(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]
        share_path = f"/v1/emergency-requests/{request_id}/donors/{donor}/location-share"
        current["id"] = requester
        activated = await client.post(share_path)
        assert activated.status_code == 200, activated.text

        location_path = f"/v1/emergency-requests/{request_id}/donors/{donor}/location"
        outsider = new_user("outsider")
        current["id"] = outsider
        denied = await client.get(location_path)
        assert denied.status_code == 403, denied.text
        denied_audit = await run_sql(
            "SELECT id FROM audit_events WHERE action = 'exact_location_viewed' "
            f"AND request_id = '{request_id}' AND donor_id = '{donor}'"
        )
        assert denied_audit == []

        current["id"] = requester
        first = await client.get(location_path)
        assert first.status_code == 200, first.text
        assert first.json()["shared"] is True
        second = await client.get(location_path)
        assert second.status_code == 200, second.text
        assert second.json()["shared"] is True

        rows = await run_sql(
            "SELECT actor_id, metadata::text FROM audit_events "
            "WHERE action = 'exact_location_viewed' "
            f"AND request_id = '{request_id}' AND donor_id = '{donor}'"
        )
        assert len(rows) == 1, rows
        assert rows[0][0] == requester
        assert rows[0][1] == "{}"

    run_scenario(pg_url, scenario)


def test_exact_location_read_fails_closed_when_audit_insert_fails(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]
        current["id"] = requester
        activated = await client.post(
            f"/v1/emergency-requests/{request_id}/donors/{donor}/location-share"
        )
        assert activated.status_code == 200, activated.text

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_exact_location_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'exact_location_viewed' THEN "
                + "RAISE EXCEPTION 'injected audit write failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_exact_location_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_exact_location_audit()"
            )
        await trigger_engine.dispose()

        failed = await client.get(
            f"/v1/emergency-requests/{request_id}/donors/{donor}/location"
        )
        assert failed.status_code == 503, failed.text
        assert "latitude" not in failed.json()
        assert "longitude" not in failed.json()
        audit_rows = await run_sql(
            "SELECT id FROM audit_events WHERE action = 'exact_location_viewed' "
            f"AND request_id = '{request_id}' AND donor_id = '{donor}'"
        )
        assert audit_rows == []

    run_scenario(pg_url, scenario)


def test_location_share_activation_waits_for_request_cancellation(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        sessions = current["sessions"]
        engine = current["engine"]
        request_id = created["request_id"]
        share_path = f"/v1/emergency-requests/{request_id}/donors/{donor}/location-share"

        async with sessions() as locking_session:
            request_row = await locking_session.scalar(
                select(db_models.EmergencyRequest)
                .where(db_models.EmergencyRequest.id == request_id)
                .with_for_update()
            )
            assert request_row is not None

            lock_requested = asyncio.Event()
            loop = asyncio.get_running_loop()

            def observe_request_lock(connection, cursor, statement, parameters, context, executemany):
                if "FOR UPDATE" in statement.upper() and "EMERGENCY_REQUESTS" in statement.upper():
                    loop.call_soon_threadsafe(lock_requested.set)

            event.listen(engine.sync_engine, "before_cursor_execute", observe_request_lock)
            try:
                current["id"] = requester
                activation_task = asyncio.create_task(client.post(share_path))
                # The API's final repository write must reach its request lock
                # before cancellation commits, not just pass the route pre-check.
                await asyncio.wait_for(lock_requested.wait(), timeout=5)
                assert not activation_task.done()

                await main_postgres.SqlAlchemyRequestStore(locking_session).set_cancelled_async(request_id)
            finally:
                event.remove(engine.sync_engine, "before_cursor_execute", observe_request_lock)

        activation = await activation_task
        assert activation.status_code == 409, activation.text
        current["id"] = requester
        location = await client.get(
            f"/v1/emergency-requests/{request_id}/donors/{donor}/location"
        )
        assert location.status_code == 200, location.text
        assert location.json()["shared"] is False
        assert location.json()["latitude"] is None
        assert location.json()["longitude"] is None

    run_scenario(pg_url, scenario)


def test_location_share_activation_refreshes_locked_donor_consent(pg_url):
    """A stale ORM identity-map object must not override a newer donor opt-out."""
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)

        from app.privacy_repositories import LocationSharingDisabledError, SqlAlchemyPrivacyStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        async with sessions() as activation_session:
            # Simulate the route having loaded the donor before another request
            # commits the opt-out. The identity map now contains stale consent.
            loaded = await activation_session.get(db_models.Donor, donor)
            assert loaded is not None and loaded.map_visible is True
            assert loaded.exact_location_sharing_enabled is True

            async with sessions() as optout_session:
                changed = await optout_session.get(db_models.Donor, donor)
                assert changed is not None
                changed.map_visible = False
                await optout_session.commit()

            with pytest.raises(LocationSharingDisabledError):
                await SqlAlchemyPrivacyStore(activation_session).ensure_location_share(
                    created["request_id"],
                    donor,
                    requester,
                    datetime.now(UTC) + timedelta(hours=1),
                )
            assert loaded.map_visible is False

        async with engine.connect() as connection:
            result = await connection.execute(
                text("SELECT COUNT(*) FROM donor_location_shares WHERE request_id = :request_id"),
                {"request_id": created["request_id"]},
            )
            assert result.scalar_one() == 0
        await engine.dispose()

    run_scenario(pg_url, scenario)


def test_exact_location_requires_a_match_and_donor_opt_in(pg_url):
    async def scenario(client, current, run_sql):
        matched, unmatched = new_user("donor"), new_user("donor")
        requester = new_user("requester")
        await setup_donor(client, current, matched, blood_type="O+", map_visible=True, exact_sharing=True)
        # A+ donor is not compatible with an O+ request, so it never matches.
        await setup_donor(client, current, unmatched, blood_type="A+", map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        assert [m["donor_id"] for m in created["matches"]] == [matched]

        current["id"] = requester
        unmatched_location = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{unmatched}/location"
        )
        assert unmatched_location.json()["can_request"] is False
        matched_location = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{matched}/location"
        )
        assert matched_location.json()["can_request"] is True

        not_matched = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{unmatched}/location-share"
        )
        assert not_matched.status_code == 403

        # A matched donor that has not enabled exact sharing cannot be shared.
        no_optin = new_user("donor")
        second_requester = new_user("requester")
        await setup_donor(client, current, no_optin, blood_type="O+", exact_sharing=False)
        created2 = await submit_request(client, current, second_requester)
        assert no_optin in [m["donor_id"] for m in created2["matches"]]
        no_consent_location = await client.get(
            f"/v1/emergency-requests/{created2['request_id']}/donors/{no_optin}/location"
        )
        assert no_consent_location.json()["can_request"] is False
        blocked = await client.post(
            f"/v1/emergency-requests/{created2['request_id']}/donors/{no_optin}/location-share"
        )
        assert blocked.status_code == 409

    run_scenario(pg_url, scenario)



def test_donor_match_recompute_cannot_add_match_after_request_cancellation(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]

        # Remove the initial request-time match to reproduce the worker's
        # "newly eligible" insert path during donor-profile recomputation.
        await run_sql(
            "DELETE FROM request_matches "
            f"WHERE request_id = '{request_id}' AND donor_id = '{donor}'"
        )
        assert await run_sql(
            "SELECT COUNT(*) FROM request_matches "
            f"WHERE request_id = '{request_id}' AND donor_id = '{donor}'"
        ) == [(0,)]

        from app.donor_repositories import SqlAlchemyDonorStore

        sessions = current["sessions"]
        engine = current["engine"]
        async with sessions() as locking_session:
            locked = await locking_session.scalar(
                select(db_models.EmergencyRequest)
                .where(db_models.EmergencyRequest.id == request_id)
                .with_for_update()
            )
            assert locked is not None

            lock_requested = asyncio.Event()
            loop = asyncio.get_running_loop()

            def observe_request_lock(connection, cursor, statement, parameters, context, executemany):
                if "FOR UPDATE" in statement.upper() and "EMERGENCY_REQUESTS" in statement.upper():
                    loop.call_soon_threadsafe(lock_requested.set)

            event.listen(engine.sync_engine, "before_cursor_execute", observe_request_lock)
            try:
                async def recompute():
                    async with sessions() as recompute_session:
                        await SqlAlchemyDonorStore(recompute_session).recompute_matches_for_donor(donor)

                recompute_task = asyncio.create_task(recompute())
                # Wait until the background recompute reaches its parent-request
                # lock; the earlier unlocked eligibility snapshot is not enough.
                await asyncio.wait_for(lock_requested.wait(), timeout=5)
                assert not recompute_task.done()

                await main_postgres.SqlAlchemyRequestStore(locking_session).set_cancelled_async(
                    request_id
                )
            finally:
                event.remove(engine.sync_engine, "before_cursor_execute", observe_request_lock)

        await recompute_task
        current["id"] = requester
        restored = await client.get(f"/v1/emergency-requests/{request_id}")
        assert restored.status_code == 200, restored.text
        assert restored.json()["status"] == "cancelled"
        remaining = await run_sql(
            "SELECT COUNT(*) FROM request_matches "
            f"WHERE request_id = '{request_id}' AND donor_id = '{donor}'"
        )
        assert remaining == [(0,)]

    run_scenario(pg_url, scenario)


def test_declined_match_cannot_activate_exact_location_share(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        assert donor in [match["donor_id"] for match in created["matches"]]

        # A donor can decline before the requester selects or contacts them.
        current["id"] = donor
        declined = await client.post(
            f"/v1/donors/{donor}/requests/{created['request_id']}/response",
            json={"response": "declined"},
        )
        assert declined.status_code == 200, declined.text

        # Historical match rows must not continue to authorize exact GPS access.
        current["id"] = requester
        share_path = (
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        activation = await client.post(share_path)
        assert activation.status_code == 403, activation.text
        location = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert location.status_code == 200, location.text
        assert location.json()["shared"] is False
        assert location.json()["latitude"] is None
        assert location.json()["longitude"] is None

    run_scenario(pg_url, scenario)


def test_exact_location_is_restricted_to_the_requesting_account(pg_url):
    """A live share must not become readable by a donor or unrelated account.

    Regression coverage for object-level authorization: knowing both the
    request ID and donor ID is not sufficient to retrieve exact GPS coordinates.
    """
    async def scenario(client, current, run_sql):
        donor, requester, stranger = (
            new_user("donor"),
            new_user("requester"),
            new_user("stranger"),
        )
        await setup_donor(
            client,
            current,
            donor,
            latitude=11.2447,
            longitude=125.0023,
            map_visible=True,
            exact_sharing=True,
        )
        created = await submit_request(client, current, requester)

        current["id"] = requester
        activated = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        assert activated.status_code == 200, activated.text

        location_path = (
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )

        # A third party who knows both identifiers still cannot retrieve GPS.
        current["id"] = stranger
        stranger_response = await client.get(location_path)
        assert stranger_response.status_code == 403, stranger_response.text

        # The donor is a participant, but exact coordinates are requester-only.
        current["id"] = donor
        donor_response = await client.get(location_path)
        assert donor_response.status_code == 403, donor_response.text

        # The authorized requester receives the exact coordinates only while
        # the donor's explicit share is active.
        current["id"] = requester
        requester_response = await client.get(location_path)
        assert requester_response.status_code == 200, requester_response.text
        body = requester_response.json()
        assert body["shared"] is True
        assert body["latitude"] == 11.2447
        assert body["longitude"] == 125.0023

    run_scenario(pg_url, scenario)


def test_exact_location_read_waits_for_request_cancellation(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]
        location_path = f"/v1/emergency-requests/{request_id}/donors/{donor}/location"
        current["id"] = requester
        activated = await client.post(
            f"/v1/emergency-requests/{request_id}/donors/{donor}/location-share"
        )
        assert activated.status_code == 200, activated.text

        sessions = current["sessions"]
        engine = current["engine"]
        async with sessions() as locking_session:
            locked = await locking_session.scalar(
                select(db_models.EmergencyRequest)
                .where(db_models.EmergencyRequest.id == request_id)
                .with_for_update()
            )
            assert locked is not None

            lock_requested = asyncio.Event()
            loop = asyncio.get_running_loop()

            def observe_request_lock(connection, cursor, statement, parameters, context, executemany):
                if "FOR UPDATE" in statement.upper() and "EMERGENCY_REQUESTS" in statement.upper():
                    loop.call_soon_threadsafe(lock_requested.set)

            event.listen(engine.sync_engine, "before_cursor_execute", observe_request_lock)
            try:
                read_task = asyncio.create_task(client.get(location_path))
                await asyncio.wait_for(lock_requested.wait(), timeout=5)
                assert not read_task.done()
                await main_postgres.SqlAlchemyRequestStore(locking_session).set_cancelled_async(request_id)
            finally:
                event.remove(engine.sync_engine, "before_cursor_execute", observe_request_lock)

        read = await read_task
        assert read.status_code == 200, read.text
        assert read.json()["shared"] is False
        assert read.json()["latitude"] is None
        assert read.json()["longitude"] is None

    run_scenario(pg_url, scenario)


def test_exact_location_read_waits_for_donor_share_revocation(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]
        location_path = f"/v1/emergency-requests/{request_id}/donors/{donor}/location"
        current["id"] = requester
        activated = await client.post(
            f"/v1/emergency-requests/{request_id}/donors/{donor}/location-share"
        )
        assert activated.status_code == 200, activated.text

        sessions = current["sessions"]
        engine = current["engine"]
        async with sessions() as locking_session:
            donor_row = await locking_session.scalar(
                select(db_models.Donor)
                .where(db_models.Donor.id == donor)
                .with_for_update()
            )
            assert donor_row is not None

            lock_requested = asyncio.Event()
            loop = asyncio.get_running_loop()

            def observe_donor_lock(connection, cursor, statement, parameters, context, executemany):
                sql = statement.upper()
                if "FOR UPDATE" in sql and "FROM DONORS" in sql:
                    loop.call_soon_threadsafe(lock_requested.set)

            event.listen(engine.sync_engine, "before_cursor_execute", observe_donor_lock)
            try:
                read_task = asyncio.create_task(client.get(location_path))
                await asyncio.wait_for(lock_requested.wait(), timeout=5)
                assert not read_task.done()

                from app.privacy_repositories import SqlAlchemyPrivacyStore

                await SqlAlchemyPrivacyStore(locking_session).revoke_location_share(
                    request_id,
                    donor,
                    actor_id=donor,
                )
            finally:
                event.remove(engine.sync_engine, "before_cursor_execute", observe_donor_lock)

        read = await read_task
        assert read.status_code == 200, read.text
        assert read.json()["shared"] is False
        assert read.json()["latitude"] is None
        assert read.json()["longitude"] is None

    run_scenario(pg_url, scenario)


def test_exact_location_expires_when_request_is_cancelled(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        activated = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        assert activated.status_code == 200, activated.text
        assert (
            await client.get(f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location")
        ).json()["shared"] is True

        cancelled = await client.post(f"/v1/emergency-requests/{created['request_id']}/cancel")
        assert cancelled.status_code == 200, cancelled.text

        after = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert after.json()["shared"] is False
        assert after.json()["latitude"] is None

    run_scenario(pg_url, scenario)


def test_donor_can_revoke_exact_location_share(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        await client.post(f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share")

        current["id"] = donor
        revoked = await client.delete(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        assert revoked.status_code == 200, revoked.text
        assert revoked.json()["status"] == "revoked"

        # The consent lifecycle is auditable without recording precise GPS.
        audit_rows = await run_sql(
            "SELECT actor_id, action, request_id, donor_id, metadata "
            "FROM audit_events "
            "WHERE action IN ('location_share_activated', 'location_share_revoked') "
            "ORDER BY created_at",
        )
        assert audit_rows == [
            (requester, "location_share_activated", created["request_id"], donor, {}),
            (donor, "location_share_revoked", created["request_id"], donor, {}),
        ]

        current["id"] = requester
        after = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert after.json()["shared"] is False
        assert after.json()["can_request"] is False

        # Defense in depth: even callers that bypass the HTTP pre-check cannot
        # reactivate a revoked consent through the repository write method.
        from app.privacy_repositories import LocationShareRevokedError, SqlAlchemyPrivacyStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        with pytest.raises(LocationShareRevokedError):
            async with sessions() as session:
                await SqlAlchemyPrivacyStore(session).ensure_location_share(
                    created["request_id"],
                    donor,
                    requester,
                    datetime.now(UTC) + timedelta(hours=1),
                )
        async with engine.connect() as connection:
            status_result = await connection.execute(
                text(
                    "SELECT status FROM donor_location_shares "
                    "WHERE request_id = :request_id AND donor_id = :donor_id"
                ),
                {"request_id": created["request_id"], "donor_id": donor},
            )
            assert status_result.scalar_one() == "revoked"
        await engine.dispose()

    run_scenario(pg_url, scenario)


def test_conversation_is_scoped_to_the_two_participants(pg_url, monkeypatch):
    async def scenario(client, current, run_sql):
        donor, requester, outsider = new_user("donor"), new_user("requester"), new_user("outsider")
        await setup_donor(client, current, donor)
        current["id"] = requester
        requester_profile = await client.put(
            "/v1/profile",
            json={"role": "requester", "display_name": "Test Requester", "can_request": True, "can_donate": False},
        )
        assert requester_profile.status_code == 200, requester_profile.text
        created = await submit_request(client, current, requester)

        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        assert opened.json()["participant_name"] == "Test Donor"
        conversation_id = opened.json()["conversation_id"]
        contacts = await client.get(f"/v1/emergency-requests/{created['request_id']}/contacts")
        assert contacts.status_code == 200, contacts.text
        assert [(item["donor_id"], item["status"]) for item in contacts.json()] == [(donor, "pending")]

        # Repeated taps must reopen the same room without duplicating the
        # pending contact request or creating a second conversation.
        reopened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert reopened.status_code == 200, reopened.text
        assert reopened.json()["conversation_id"] == conversation_id
        contacts_after_retry = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/contacts"
        )
        assert contacts_after_retry.status_code == 200, contacts_after_retry.text
        assert [
            (item["donor_id"], item["status"]) for item in contacts_after_retry.json()
        ] == [(donor, "pending")]

        from app import main_postgres as postgres_api

        async def verify_test_image(_request, _payload, _conversation_id):
            return None

        monkeypatch.setattr(postgres_api, "_verify_uploaded_chat_image", verify_test_image)
        await run_sql("CREATE SCHEMA IF NOT EXISTS storage")
        await run_sql(
            "CREATE TABLE IF NOT EXISTS storage.objects ("
            "bucket_id text NOT NULL, name text NOT NULL, metadata jsonb NOT NULL DEFAULT '{}'::jsonb, "
            "UNIQUE(bucket_id, name))"
        )
        attachment_id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        storage_path = f"{conversation_id}/{requester}/{attachment_id}.jpg"
        await run_sql(
            "INSERT INTO storage.objects (bucket_id, name, metadata) VALUES "
            "('lifelink-chat-attachments', "
            f"'{storage_path}', jsonb_build_object('size', 1024, 'mimetype', 'image/jpeg')) "
            "ON CONFLICT (bucket_id, name) DO UPDATE SET metadata = EXCLUDED.metadata"
        )
        registered = await client.post(
            f"/v1/conversations/{conversation_id}/attachments",
            json={
                "attachment_id": attachment_id,
                "storage_path": storage_path,
                "file_name": "donor-photo.jpg",
                "mime_type": "image/jpeg",
                "size_bytes": 1024,
                "sha256": "c" * 64,
            },
        )
        assert registered.status_code == 201, registered.text
        assert registered.json()["storage_path"] == storage_path
        registered_retry = await client.post(
            f"/v1/conversations/{conversation_id}/attachments",
            json={
                "attachment_id": attachment_id,
                "storage_path": storage_path,
                "file_name": "donor-photo.jpg",
                "mime_type": "image/jpeg",
                "size_bytes": 1024,
                "sha256": "c" * 64,
            },
        )
        assert registered_retry.status_code == 201, registered_retry.text
        assert registered_retry.json()["attachment_id"] == attachment_id

        idempotency_key = "a" * 32
        sent = await client.post(
            f"/v1/conversations/{conversation_id}/messages",
            json={
                "body": "Hello, are you available to donate?",
                "idempotency_key": idempotency_key,
                "attachment_id": attachment_id,
            },
        )
        assert sent.status_code == 201, sent.text
        assert sent.json()["attachment"]["attachment_id"] == attachment_id
        cannot_delete_sent = await client.delete(
            f"/v1/conversations/{conversation_id}/attachments/{attachment_id}"
        )
        assert cannot_delete_sent.status_code == 409, cannot_delete_sent.text
        retried = await client.post(
            f"/v1/conversations/{conversation_id}/messages",
            json={
                "body": "Hello, are you available to donate?",
                "idempotency_key": idempotency_key,
                "attachment_id": attachment_id,
            },
        )
        assert retried.status_code == 201, retried.text
        assert retried.json()["message_id"] == sent.json()["message_id"]
        key_conflict = await client.post(
            f"/v1/conversations/{conversation_id}/messages",
            json={"body": "Different body", "idempotency_key": idempotency_key},
        )
        assert key_conflict.status_code == 400, key_conflict.text

        attachment_conflict = await client.post(
            f"/v1/conversations/{conversation_id}/messages",
            json={
                "body": "Hello, are you available to donate?",
                "idempotency_key": idempotency_key,
                "attachment_id": None,
            },
        )
        assert attachment_conflict.status_code == 400, attachment_conflict.text

        # Typing is a participant-only, expiring server lease rather than a
        # client-side guess. The other participant sees it until it is cleared
        # or its lease expires.
        requester_typing = await client.put(
            f"/v1/conversations/{conversation_id}/typing",
            json={"is_typing": True},
        )
        assert requester_typing.status_code == 200, requester_typing.text
        current["id"] = donor
        donor_typing = await client.get(f"/v1/conversations/{conversation_id}/typing")
        assert donor_typing.status_code == 200, donor_typing.text
        assert donor_typing.json()["other_typing"] is True
        current["id"] = requester
        typing_cleared = await client.put(
            f"/v1/conversations/{conversation_id}/typing",
            json={"is_typing": False},
        )
        assert typing_cleared.status_code == 200, typing_cleared.text
        current["id"] = donor
        donor_typing = await client.get(f"/v1/conversations/{conversation_id}/typing")
        assert donor_typing.status_code == 200, donor_typing.text
        assert donor_typing.json()["other_typing"] is False

        current["id"] = requester
        await client.put(
            f"/v1/conversations/{conversation_id}/typing",
            json={"is_typing": True},
        )
        await run_sql(
            "UPDATE conversation_typing_states SET expires_at = now() - interval '1 second' "
            f"WHERE conversation_id = '{conversation_id}'"
        )
        current["id"] = donor
        expired_typing = await client.get(f"/v1/conversations/{conversation_id}/typing")
        assert expired_typing.status_code == 200, expired_typing.text
        assert expired_typing.json()["other_typing"] is False

        # The donor can read and reply.
        current["id"] = donor
        donor_conversations = await client.get("/v1/conversations")
        assert donor_conversations.status_code == 200, donor_conversations.text
        assert donor_conversations.json()[0]["participant_name"] == "Test Requester"
        assert donor_conversations.json()[0]["last_message_preview"] == "Hello, are you available to donate?"
        assert donor_conversations.json()[0]["unread_count"] == 1
        donor_view = await client.get(f"/v1/conversations/{conversation_id}/messages")
        assert donor_view.status_code == 200, donor_view.text
        assert [m["body"] for m in donor_view.json()] == ["Hello, are you available to donate?"]
        assert donor_view.json()[0]["attachment"]["attachment_id"] == attachment_id
        assert donor_view.json()[0]["attachment"]["file_name"] == "donor-photo.jpg"
        donor_cannot_delete = await client.delete(
            f"/v1/conversations/{conversation_id}/attachments/{attachment_id}"
        )
        assert donor_cannot_delete.status_code == 403, donor_cannot_delete.text
        donor_attachment_reuse = await client.post(
            f"/v1/conversations/{conversation_id}/messages",
            json={"body": "Reusing the image", "attachment_id": attachment_id},
        )
        assert donor_attachment_reuse.status_code == 403, donor_attachment_reuse.text
        donor_read = await client.put(
            f"/v1/conversations/{conversation_id}/read",
            json={"through_message_id": sent.json()["message_id"]},
        )
        assert donor_read.status_code == 200, donor_read.text
        assert donor_read.json()["unread_count"] == 0
        reply = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "Yes, I can help."}
        )
        assert reply.status_code == 201, reply.text

        # A third party is rejected on both read and write.
        current["id"] = outsider
        assert (await client.get(f"/v1/conversations/{conversation_id}/messages")).status_code == 403
        assert (
            await client.post(f"/v1/conversations/{conversation_id}/messages", json={"body": "hi"})
        ).status_code == 403
        assert (
            await client.put(
                f"/v1/conversations/{conversation_id}/read",
                json={"through_message_id": sent.json()["message_id"]},
            )
        ).status_code == 403
        assert (
            await client.put(
                f"/v1/conversations/{conversation_id}/typing",
                json={"is_typing": True},
            )
        ).status_code == 403
        assert (
            await client.get(f"/v1/conversations/{conversation_id}/typing")
        ).status_code == 403
        outsider_attachment = await client.post(
            f"/v1/conversations/{conversation_id}/attachments",
            json={
                "attachment_id": "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                "storage_path": f"{conversation_id}/{outsider}/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb.jpg",
                "file_name": "outside.jpg",
                "mime_type": "image/jpeg",
                "size_bytes": 512,
                "sha256": "d" * 64,
            },
        )
        assert outsider_attachment.status_code == 403, outsider_attachment.text

        # The requester sees both messages and the donor's read receipt for
        # the original message, then advances their own cursor through the reply.
        current["id"] = requester
        full = await client.get(f"/v1/conversations/{conversation_id}/messages")
        assert [m["body"] for m in full.json()] == [
            "Hello, are you available to donate?",
            "Yes, I can help.",
        ]
        assert full.json()[0]["read_by_recipient"] is True
        assert full.json()[1]["read_by_recipient"] is False
        requester_unread = await client.get("/v1/conversations")
        assert requester_unread.status_code == 200, requester_unread.text
        assert requester_unread.json()[0]["unread_count"] == 1
        requester_read = await client.put(
            f"/v1/conversations/{conversation_id}/read",
            json={"through_message_id": reply.json()["message_id"]},
        )
        assert requester_read.status_code == 200, requester_read.text
        assert requester_read.json()["unread_count"] == 0
        # A stale device cannot move the cursor backwards.
        stale_read = await client.put(
            f"/v1/conversations/{conversation_id}/read",
            json={"through_message_id": sent.json()["message_id"]},
        )
        assert stale_read.status_code == 200, stale_read.text
        assert stale_read.json()["last_read_message_id"] == reply.json()["message_id"]
        requester_conversations = await client.get("/v1/conversations")
        assert requester_conversations.status_code == 200, requester_conversations.text
        assert requester_conversations.json()[0]["last_message_preview"] == "Yes, I can help."
        assert requester_conversations.json()[0]["unread_count"] == 0

        current["id"] = donor
        donor_receipts = await client.get(f"/v1/conversations/{conversation_id}/messages")
        assert donor_receipts.status_code == 200, donor_receipts.text
        assert donor_receipts.json()[1]["read_by_recipient"] is True

        # The resumed Android thread refreshes every eight seconds. Those
        # repeated history reads are coalesced into one audit event per
        # participant/conversation per minute, not one row per poll.
        view_audits = await run_sql(
            "SELECT actor_id, count(*) FROM audit_events "
            "WHERE action = 'conversation_messages_viewed' "
            f"AND request_id = '{created['request_id']}' "
            f"AND donor_id = '{donor}' GROUP BY actor_id"
        )
        assert dict(view_audits) == {donor: 1, requester: 1}

        # The throttle is time-bounded: a later intentional view is auditable.
        await run_sql(
            "UPDATE audit_events SET created_at = now() - interval '2 minutes' "
            "WHERE action = 'conversation_messages_viewed' "
            f"AND actor_id = '{donor}' AND request_id = '{created['request_id']}' "
            f"AND donor_id = '{donor}'"
        )
        concurrent_views = await asyncio.gather(*(
            client.get(f"/v1/conversations/{conversation_id}/messages")
            for _ in range(8)
        ))
        assert all(response.status_code == 200 for response in concurrent_views)
        refreshed_view_audits = await run_sql(
            "SELECT actor_id, count(*) FROM audit_events "
            "WHERE action = 'conversation_messages_viewed' "
            f"AND request_id = '{created['request_id']}' "
            f"AND donor_id = '{donor}' GROUP BY actor_id"
        )
        assert dict(refreshed_view_audits) == {donor: 2, requester: 1}

        message_audits = await run_sql(
            "SELECT id FROM audit_events WHERE action = 'message_sent' ORDER BY created_at"
        )
        assert len(message_audits) == 2

    run_scenario(pg_url, scenario)


def test_contact_details_are_hidden_until_explicitly_shared_and_audited(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]

        # Hidden by default.
        assert (await client.get(f"/v1/conversations/{conversation_id}/contact-shares")).json() == []

        shared = await client.post(
            f"/v1/conversations/{conversation_id}/contact-shares",
            json={"field": "phone", "value": "+63 900 000 0000"},
        )
        assert shared.status_code == 201, shared.text
        assert shared.json()["field"] == "phone"

        # The other participant can read the shared value.
        current["id"] = donor
        shares = await client.get(f"/v1/conversations/{conversation_id}/contact-shares")
        assert shares.status_code == 200, shares.text
        assert [s["value"] for s in shares.json()] == ["+63 900 000 0000"]

        # An audit record was written for the share.
        async with create_async_engine(pg_url).connect() as conn:
            result = await conn.execute(
                text("SELECT action FROM audit_events WHERE action = 'contact_share_phone'")
            )
            assert result.all() == [("contact_share_phone",)]
            reads = await conn.execute(
                text(
                    "SELECT actor_id FROM audit_events "
                    "WHERE action = 'contact_shares_viewed' AND metadata->>'conversation_id' = :conversation_id"
                ),
                {"conversation_id": conversation_id},
            )
            assert len(reads.all()) == 2

    run_scenario(pg_url, scenario)


def test_contact_share_audit_row_exists(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]
        await client.post(
            f"/v1/conversations/{conversation_id}/contact-shares",
            json={"field": "email", "value": "donor@example.test"},
        )

        async with create_async_engine(pg_url).connect() as conn:
            result = await conn.execute(
                text("SELECT actor_id, action FROM audit_events WHERE action = 'contact_share_email'")
            )
            rows = result.all()
        assert len(rows) == 1
        assert rows[0][0] == requester

    run_scenario(pg_url, scenario)



def test_contact_disclosure_rolls_back_when_audit_insert_fails(pg_url):
    """A failed audit write must not leave a contact disclosure committed."""
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        conversation_id = opened.json()["conversation_id"]

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_contact_share_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'contact_share_email' THEN "
                + "RAISE EXCEPTION 'injected audit write failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_contact_share_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_contact_share_audit()"
            )
        await trigger_engine.dispose()

        failed = await client.post(
            f"/v1/conversations/{conversation_id}/contact-shares",
            json={"field": "email", "value": "donor@example.test"},
        )
        assert failed.status_code == 503

        contact_rows = await run_sql(
            f"SELECT id FROM contact_shares WHERE conversation_id = '{conversation_id}'"
        )
        audit_rows = await run_sql(
            "SELECT id FROM audit_events WHERE action = 'contact_share_email'"
        )
        assert contact_rows == []
        assert audit_rows == []

    run_scenario(pg_url, scenario)




def test_conversation_block_rolls_back_when_audit_insert_fails(pg_url):
    """A failed block audit must not leave an unaudited block active."""
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        conversation_id = opened.json()["conversation_id"]

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_conversation_block_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'conversation_blocked' THEN "
                + "RAISE EXCEPTION 'injected block audit failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_conversation_block_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_conversation_block_audit()"
            )
        await trigger_engine.dispose()

        failed = await client.post(
            f"/v1/conversations/{conversation_id}/block",
            json={"reason": "test"},
        )
        assert failed.status_code == 503

        block_rows = await run_sql(
            f"SELECT id FROM conversation_blocks WHERE conversation_id = '{conversation_id}'"
        )
        audit_rows = await run_sql(
            "SELECT id FROM audit_events WHERE action = 'conversation_blocked'"
        )
        assert block_rows == []
        assert audit_rows == []


def test_conversation_row_lock_serializes_against_block_changes(pg_url):
    """A second participant action waits until the first transaction commits."""
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        conversation_id = opened.json()["conversation_id"]

        from app.privacy_repositories import SqlAlchemyPrivacyStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        async with sessions() as first, sessions() as second:
            await SqlAlchemyPrivacyStore(first).lock_conversation(conversation_id)
            waiting = asyncio.Event()
            acquired = asyncio.Event()

            async def acquire_from_second_transaction():
                waiting.set()
                await SqlAlchemyPrivacyStore(second).lock_conversation(conversation_id)
                acquired.set()

            task = asyncio.create_task(acquire_from_second_transaction())
            await waiting.wait()
            await asyncio.sleep(0.05)
            assert not acquired.is_set(), "second transaction must wait for the conversation lock"

            await first.commit()
            await asyncio.wait_for(acquired.wait(), timeout=2)
            await second.rollback()
            await task

        await engine.dispose()

    run_scenario(pg_url, scenario)


def test_map_visibility_read_returns_saved_consent_only_to_its_owner(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("donor")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)

        current["id"] = donor
        response = await client.get(f"/v1/donors/{donor}/map-visibility")
        assert response.status_code == 200, response.text
        assert response.json()["map_visible"] is True
        assert response.json()["exact_location_sharing_enabled"] is True
        assert response.json()["freshness_at"] is not None

        current["id"] = new_user("other-viewer")
        forbidden = await client.get(f"/v1/donors/{donor}/map-visibility")
        assert forbidden.status_code == 403, forbidden.text

        current["id"] = "development-user"
        anonymous_read = await client.get(f"/v1/donors/{donor}/map-visibility")
        assert anonymous_read.status_code == 401, anonymous_read.text
        anonymous_write = await client.put(
            f"/v1/donors/{donor}/map-visibility",
            json={"map_visible": False, "exact_location_sharing_enabled": False},
        )
        assert anonymous_write.status_code == 401, anonymous_write.text

    run_scenario(pg_url, scenario)


def test_map_visibility_off_revokes_live_share(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        activated = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        assert activated.status_code == 200, activated.text
        assert (
            await client.get(f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location")
        ).json()["shared"] is True

        # Hiding the approximate map pin also disables exact-location sharing,
        # even if a stale client submits the old exact-sharing preference as true.
        current["id"] = donor
        updated = await client.put(
            f"/v1/donors/{donor}/map-visibility",
            json={"map_visible": False, "exact_location_sharing_enabled": True},
        )
        assert updated.status_code == 200, updated.text
        assert updated.json()["map_visible"] is False
        assert updated.json()["exact_location_sharing_enabled"] is False

        current["id"] = requester
        after = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert after.json()["shared"] is False
        assert after.json()["latitude"] is None

    run_scenario(pg_url, scenario)


def test_map_visibility_response_does_not_fabricate_gps_freshness(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("donor")
        await setup_donor(client, current, donor, map_visible=False)
        await run_sql(
            f"UPDATE donors SET last_presence_at = NULL, availability_updated_at = now() WHERE id = '{donor}'"
        )
        current["id"] = donor
        response = await client.put(
            f"/v1/donors/{donor}/map-visibility",
            json={"map_visible": True, "exact_location_sharing_enabled": False},
        )
        assert response.status_code == 200, response.text
        assert response.json()["freshness_at"] is None

    run_scenario(pg_url, scenario)


def test_legacy_donor_gps_presence_refreshes_stale_location(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("donor")
        await setup_donor(client, current, donor, map_visible=True)
        await run_sql(
            f"UPDATE donors SET last_presence_at = now() - interval '10 days' WHERE id = '{donor}'"
        )
        current["id"] = donor
        refreshed = await client.post(
            f"/v1/donors/{donor}/presence",
            json={"latitude": 11.2540, "longitude": 125.0110, "precision_meters": 35},
        )
        assert refreshed.status_code == 200, refreshed.text

        current["id"] = new_user("viewer")
        body = (await client.get("/v1/donor-map")).json()
        assert len(body["entries"]) == 1
        assert body["entries"][0]["latitude"] == 11.25
        assert body["entries"][0]["longitude"] == 125.01

    run_scenario(pg_url, scenario)


def test_stale_and_missing_gps_presence_remain_visible_with_stale_labels(pg_url):
    async def scenario(client, current, run_sql):
        stale_donor, never_present = new_user("donor"), new_user("donor")
        await setup_donor(client, current, stale_donor, map_visible=True)
        await setup_donor(client, current, never_present, map_visible=True)
        await run_sql(
            f"UPDATE donors SET last_presence_at = now() - interval '10 days' "
            f"WHERE id = '{stale_donor}'"
        )
        await run_sql(f"UPDATE donors SET last_presence_at = NULL WHERE id = '{never_present}'")
        current["id"] = new_user("viewer")
        body = (await client.get("/v1/donor-map")).json()
        assert len(body["entries"]) == 2
        assert all(entry["is_stale"] for entry in body["entries"])

    run_scenario(pg_url, scenario)


def test_exact_location_requires_a_fresh_donor_location(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        await client.post(f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share")
        assert (
            await client.get(f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location")
        ).json()["shared"] is True

        # The donor's snapshot goes stale: the pin must stop being disclosed.
        await run_sql(
            f"UPDATE donors SET last_presence_at = now() - interval '10 days' WHERE id = '{donor}'"
        )
        after = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert after.json()["shared"] is False
        assert after.json()["can_request"] is False
        assert "fresh" in (after.json()["reason"] or "").lower()

        # A missing GPS timestamp must also deny disclosure; profile edits or
        # account timestamps must never be treated as a substitute GPS fix.
        await run_sql(f"UPDATE donors SET last_presence_at = NULL WHERE id = '{donor}'")
        never_present = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert never_present.json()["shared"] is False
        assert "fresh" in (never_present.json()["reason"] or "").lower()
        assert never_present.json().get("latitude") is None
        assert never_present.json().get("longitude") is None

    run_scenario(pg_url, scenario)


def test_map_coarsening_uses_a_consistent_grid(pg_url):
    async def scenario(client, current, run_sql):
        a, b = new_user("donor"), new_user("donor")
        await setup_donor(client, current, a, latitude=11.2401, longitude=125.0001, map_visible=True)
        await setup_donor(client, current, b, latitude=11.2499, longitude=125.0099, map_visible=True)
        current["id"] = new_user("viewer")
        entries = (await client.get("/v1/donor-map")).json()["entries"]
        assert len(entries) == 2
        # Both donors fall in the same ~1 km cell, so both snap to the same point.
        assert {e["latitude"] for e in entries} == {11.24}
        assert {e["longitude"] for e in entries} == {125.0}

    run_scenario(pg_url, scenario)


def test_contact_share_rejects_invalid_values(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]

        bad_email = await client.post(
            f"/v1/conversations/{conversation_id}/contact-shares",
            json={"field": "email", "value": "not-an-email"},
        )
        assert bad_email.status_code == 400
        bad_phone = await client.post(
            f"/v1/conversations/{conversation_id}/contact-shares",
            json={"field": "phone", "value": "call me"},
        )
        assert bad_phone.status_code == 400
        # Nothing invalid was stored.
        assert (await client.get(f"/v1/conversations/{conversation_id}/contact-shares")).json() == []

    run_scenario(pg_url, scenario)


def test_blank_message_is_rejected(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]
        blank = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "   "}
        )
        assert blank.status_code == 400

    run_scenario(pg_url, scenario)


def test_location_share_cannot_be_activated_on_an_inactive_request(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        cancelled = await client.post(f"/v1/emergency-requests/{created['request_id']}/cancel")
        assert cancelled.status_code == 200, cancelled.text
        eligibility = await client.get(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location"
        )
        assert eligibility.json()["can_request"] is False
        blocked = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        assert blocked.status_code == 409

    run_scenario(pg_url, scenario)


def test_sweeper_expires_elapsed_window_and_preserves_live_share(pg_url):
    async def scenario(client, current, run_sql):
        expired_donor, live_donor = new_user("donor"), new_user("donor")
        requester = new_user("requester")
        await setup_donor(client, current, expired_donor, map_visible=True, exact_sharing=True)
        await setup_donor(client, current, live_donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]
        current["id"] = requester

        for donor in (expired_donor, live_donor):
            activated = await client.post(
                f"/v1/emergency-requests/{request_id}/donors/{donor}/location-share"
            )
            assert activated.status_code == 200, activated.text

        # Only one share's own time window has passed; the request is still open.
        await run_sql(
            "UPDATE donor_location_shares "
            "SET expires_at = now() - interval '1 hour' "
            f"WHERE request_id = '{request_id}' AND donor_id = '{expired_donor}'"
        )

        from app.privacy_repositories import SqlAlchemyPrivacyStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        async with sessions() as session:
            closed = await SqlAlchemyPrivacyStore(session).expire_stale_shares()
        await engine.dispose()
        assert closed == 1

        rows = await run_sql(
            "SELECT donor_id, status FROM donor_location_shares "
            f"WHERE request_id = '{request_id}'"
        )
        statuses = dict(rows)
        assert statuses[expired_donor] == "expired"
        assert statuses[live_donor] == "active"

        # An elapsed share may be requested again while the request, match,
        # donor consent, and fresh presence are still valid; an active share
        # is already in progress and must not advertise a duplicate request.
        expired_eligibility = await client.get(
            f"/v1/emergency-requests/{request_id}/donors/{expired_donor}/location"
        )
        live_eligibility = await client.get(
            f"/v1/emergency-requests/{request_id}/donors/{live_donor}/location"
        )
        assert expired_eligibility.json()["can_request"] is True
        assert "expired" in expired_eligibility.json()["reason"].lower()
        assert live_eligibility.json()["can_request"] is False

    run_scenario(pg_url, scenario)


def test_sweeper_expires_shares_for_timed_out_requests(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        await client.post(f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share")

        # The request deadline passes without an explicit cancel/fulfil.
        await run_sql(
            f"UPDATE emergency_requests SET response_deadline = now() - interval '1 hour' "
            f"WHERE id = '{created['request_id']}'"
        )

        from app.privacy_repositories import SqlAlchemyPrivacyStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        async with sessions() as session:
            closed = await SqlAlchemyPrivacyStore(session).expire_stale_shares()
        await engine.dispose()
        assert closed >= 1

        async with create_async_engine(pg_url).connect() as conn:
            result = await conn.execute(
                text("SELECT status FROM donor_location_shares WHERE request_id = :rid"),
                {"rid": created["request_id"]},
            )
            assert result.all() == [("expired",)]

    run_scenario(pg_url, scenario)


def test_migration_007_applies_cleanly(pg_url):
    from pathlib import Path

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
        sql = (
            Path(__file__).resolve().parents[1] / "sql" / "007_donor_map_chat_contact_sharing.sql"
        ).read_text()
        async with engine.begin() as conn:
            for statement in [s.strip() for s in sql.split(";") if s.strip()]:
                await conn.execute(text(statement))
            columns = await conn.execute(
                text("SELECT column_name FROM information_schema.columns WHERE table_name = 'donors'")
            )
            names = {row[0] for row in columns.all()}
            assert {"map_visible", "map_visibility_updated_at", "exact_location_sharing_enabled"} <= names
            tables = await conn.execute(
                text("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")
            )
            table_names = {row[0] for row in tables.all()}
            assert {"donor_location_shares", "conversations", "messages", "contact_shares"} <= table_names
        await engine.dispose()

    asyncio.run(main())


def test_block_is_enforced_and_suppresses_push(pg_url, monkeypatch):
    """A block is enforceable state: the blocked participant cannot message or
    share contact details, and no push is delivered to the blocker."""
    from app import main_postgres

    delivered = []

    async def capture(recipients, title, body, data):
        delivered.append((list(recipients), title))

    monkeypatch.setattr(main_postgres, "send_push_safely", capture)

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]

        # Ignore pushes from setup (e.g. the donor-match notification).
        delivered.clear()

        # The requester blocks the donor.
        blocked = await client.post(f"/v1/conversations/{conversation_id}/block", json={"reason": "unsafe"})
        assert blocked.status_code == 200, blocked.text
        assert blocked.json()["action"] == "blocked"

        # The block is persisted as state, not just an audit event.
        async with create_async_engine(pg_url).connect() as conn:
            result = await conn.execute(
                text("SELECT blocker_id, blocked_id FROM conversation_blocks WHERE conversation_id = :cid"),
                {"cid": conversation_id},
            )
            rows = result.all()
        assert len(rows) == 1
        assert rows[0][0] == requester
        assert rows[0][1] == donor

        # The blocked donor can no longer send a message or share contact details.
        current["id"] = donor
        message = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "hello?"}
        )
        assert message.status_code == 403, message.text
        share = await client.post(
            f"/v1/conversations/{conversation_id}/contact-shares",
            json={"field": "phone", "value": "+639170000000"},
        )
        assert share.status_code == 403, share.text

        # No push was delivered to the blocker for the rejected attempts.
        assert delivered == []

    run_scenario(pg_url, scenario)


def test_conversation_moderation_is_available_to_either_participant(pg_url):
    """Report and Block are conversation-scoped, so a matched donor can use them
    (the requester-only contact endpoints would return 403 for a donor)."""
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]

        # The donor reports the requester.
        current["id"] = donor
        reported = await client.post(
            f"/v1/conversations/{conversation_id}/report", json={"reason": "spam"}
        )
        assert reported.status_code == 200, reported.text
        assert reported.json()["action"] == "reported"

        # Audit records the moderation action without duplicating user-written
        # report text, which may contain personal or sensitive information.
        audit_rows = await run_sql(
            "SELECT metadata::text FROM audit_events WHERE action = 'conversation_reported'"
        )
        assert audit_rows is not None and len(audit_rows) == 1
        assert "spam" not in audit_rows[0][0]
        assert '"reason_provided": true' in audit_rows[0][0]

        # The donor blocks the requester.
        blocked = await client.post(f"/v1/conversations/{conversation_id}/block", json={})
        assert blocked.status_code == 200, blocked.text

        # The requester is now the blocked party and cannot message the donor.
        current["id"] = requester
        message = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "hi"}
        )
        assert message.status_code == 403, message.text

        # A non-participant cannot moderate the conversation.
        current["id"] = new_user("stranger")
        denied = await client.post(f"/v1/conversations/{conversation_id}/block", json={})
        assert denied.status_code == 403

    run_scenario(pg_url, scenario)



async def _create_accepted_contact(client, current, donor: str, requester: str) -> str:
    """Create an accepted donor contact ready for requester lifecycle updates."""
    await setup_donor(client, current, donor, map_visible=True)
    created = await submit_request(client, current, requester)
    request_id = created["request_id"]

    current["id"] = donor
    response = await client.post(
        f"/v1/donors/{donor}/requests/{request_id}/response",
        json={"response": "accepted"},
    )
    assert response.status_code == 200, response.text

    current["id"] = requester
    selected = await client.post(
        f"/v1/emergency-requests/{request_id}/contact",
        json={"donor_ids": [donor]},
    )
    assert selected.status_code == 200, selected.text
    return request_id

def test_contact_status_transition_is_audited_atomically(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        request_id = await _create_accepted_contact(client, current, donor, requester)
        current["id"] = requester

        changed = await client.patch(
            f"/v1/emergency-requests/{request_id}/contacts/{donor}",
            json={"status": "contact_shared"},
        )
        assert changed.status_code == 200, changed.text

        events = await run_sql(
            "SELECT actor_id, action, request_id, donor_id, metadata FROM audit_events "
            f"WHERE request_id = '{request_id}' AND action = 'contact_contact_shared'"
        )
        assert events == [
            (
                requester,
                "contact_contact_shared",
                request_id,
                donor,
                {"from": "accepted", "to": "contact_shared"},
            )
        ]
        metadata_text = str(events[0][4])
        assert "email" not in metadata_text
        assert "phone" not in metadata_text
        assert "value" not in metadata_text

    run_scenario(pg_url, scenario)


def test_contact_status_rolls_back_when_audit_insert_fails(pg_url):
    """A rejected audit insert must leave the contact in its prior state."""
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        request_id = await _create_accepted_contact(client, current, donor, requester)

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_contact_status_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'contact_contact_shared' THEN "
                + "RAISE EXCEPTION 'injected contact status audit failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_contact_status_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_contact_status_audit()"
            )
        await trigger_engine.dispose()

        current["id"] = requester
        failed = await client.patch(
            f"/v1/emergency-requests/{request_id}/contacts/{donor}",
            json={"status": "contact_shared"},
        )
        assert failed.status_code == 503, failed.text

        contact_rows = await run_sql(
            "SELECT status FROM donor_contact_requests "
            f"WHERE request_id = '{request_id}' AND donor_id = '{donor}'"
        )
        event_count = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE request_id = '{request_id}' AND action = 'contact_contact_shared'"
        )
        assert contact_rows == [("accepted",)]
        assert event_count == [(0,)]

    run_scenario(pg_url, scenario)


def test_donor_message_notifies_the_requester(pg_url, monkeypatch):
    """When the donor sends a message, the push must go to the requester, even
    when the donor row id differs from the donor's user id."""
    from app import main_postgres

    delivered = []

    async def capture(recipients, title, body, data):
        delivered.append(list(recipients))

    monkeypatch.setattr(main_postgres, "send_push_safely", capture)

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]

        # The requester needs a profile row to hold a push token.
        current["id"] = requester
        profile = await client.put(
            "/v1/profile",
            json={"role": "requester", "display_name": "Test Requester", "can_request": True, "can_donate": False},
        )
        assert profile.status_code == 200, profile.text
        await run_sql(
            f"UPDATE lifelink_profiles SET fcm_token = 'requester-device' WHERE user_id = '{requester}'"
        )

        # The donor row id differs from the donor's user id.
        await run_sql(f"UPDATE donors SET user_id = '{donor}-user' WHERE id = '{donor}'")

        delivered.clear()
        current["id"] = donor
        sent = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "on my way"}
        )
        assert sent.status_code == 201, sent.text

        # The push went to the requester, not the donor's own token.
        assert delivered == [[(requester, "requester-device")]]

    run_scenario(pg_url, scenario)


def test_migration_008_applies_cleanly(pg_url):
    from pathlib import Path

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
        sql = (
            Path(__file__).resolve().parents[1] / "sql" / "008_conversation_blocks.sql"
        ).read_text()
        async with engine.begin() as conn:
            for statement in [s.strip() for s in sql.split(";") if s.strip()]:
                await conn.execute(text(statement))
            tables = await conn.execute(
                text("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")
            )
            assert "conversation_blocks" in {row[0] for row in tables.all()}
        await engine.dispose()

    asyncio.run(main())


def test_migration_013_saved_messages_applies_cleanly(pg_url):
    from pathlib import Path

    async def main():
        engine = create_async_engine(pg_url)
        async with engine.begin() as conn:
            await conn.execute(text("DROP TABLE IF EXISTS saved_messages CASCADE"))
            prerequisite_tables = [
                table for table in db_models.Base.metadata.sorted_tables if table.name != "saved_messages"
            ]
            await conn.run_sync(
                lambda sync_conn: db_models.Base.metadata.create_all(sync_conn, tables=prerequisite_tables)
            )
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
        sql = (Path(__file__).resolve().parents[1] / "sql" / "013_saved_messages.sql").read_text()
        async with engine.begin() as conn:
            for statement in [statement.strip() for statement in sql.split(";") if statement.strip()]:
                await conn.execute(text(statement))
            columns = await conn.execute(
                text("SELECT column_name FROM information_schema.columns WHERE table_name = 'saved_messages'")
            )
            assert {row[0] for row in columns.all()} >= {
                "id", "user_id", "conversation_id", "message_id", "saved_at"
            }
            constraints = await conn.execute(
                text("SELECT constraint_name, constraint_type FROM information_schema.table_constraints WHERE table_name = 'saved_messages'")
            )
            constraint_rows = set(constraints.all())
            assert ("uq_saved_messages_user_message", "UNIQUE") in constraint_rows
            assert sum(kind == "FOREIGN KEY" for _, kind in constraint_rows) == 2
            indexes = await conn.execute(
                text("SELECT indexname FROM pg_indexes WHERE tablename = 'saved_messages'")
            )
            assert {row[0] for row in indexes.all()} >= {
                "ix_saved_messages_user_saved_at", "ix_saved_messages_conversation_user"
            }
        await engine.dispose()

    asyncio.run(main())


def test_block_is_one_way_and_does_not_silence_the_blocker(pg_url):
    """A block silences only the blocked participant.

    Regression: ``is_blocked`` used to match on ``blocked_id`` alone, so a
    requester who blocked a donor also locked themselves out of messaging and
    contact sharing. The blocker must keep full access.
    """
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        conversation_id = opened.json()["conversation_id"]

        # The requester blocks the donor.
        blocked = await client.post(
            f"/v1/conversations/{conversation_id}/block", json={"reason": "unsafe"}
        )
        assert blocked.status_code == 200, blocked.text

        # The blocker is NOT silenced: they can still message and share contact.
        sent = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "Please stop."}
        )
        assert sent.status_code == 201, sent.text
        share = await client.post(
            f"/v1/conversations/{conversation_id}/contact-shares",
            json={"field": "phone", "value": "+639170000000"},
        )
        assert share.status_code == 201, share.text

        # The blocked donor is silenced.
        current["id"] = donor
        denied = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "hello?"}
        )
        assert denied.status_code == 403, denied.text

    run_scenario(pg_url, scenario)


def test_donor_with_distinct_user_id_can_use_the_conversation(pg_url):
    """A donor whose owning user id differs from the donor row id is a participant.

    Regression: ``conversation_for_participant`` gated on the donor *row* id, so
    such a donor was rejected with 403 before the identity-aware helpers ran.
    """
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        conversation_id = opened.json()["conversation_id"]

        # Give the donor row an owning user id that differs from its row id.
        donor_user = new_user("donor-user")
        await run_sql(f"UPDATE donors SET user_id = '{donor_user}' WHERE id = '{donor}'")

        # The donor, acting as the owning user, can read, message, report, block.
        current["id"] = donor_user
        donor_reopen = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert donor_reopen.status_code == 200, donor_reopen.text
        assert donor_reopen.json()["conversation_id"] == conversation_id
        assert (
            await client.get(f"/v1/conversations/{conversation_id}/messages")
        ).status_code == 200
        sent = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "On my way."}
        )
        assert sent.status_code == 201, sent.text
        reported = await client.post(
            f"/v1/conversations/{conversation_id}/report", json={"reason": "spam"}
        )
        assert reported.status_code == 200, reported.text
        blocked = await client.post(f"/v1/conversations/{conversation_id}/block", json={})
        assert blocked.status_code == 200, blocked.text

        # The requester is now the blocked party and cannot message the donor.
        current["id"] = requester
        denied = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "hi"}
        )
        assert denied.status_code == 403, denied.text

    run_scenario(pg_url, scenario)


def test_saved_messages_are_private_per_participant_and_conversation(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester, outsider = new_user("donor"), new_user("requester"), new_user("outsider")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        conversation_id = opened.json()["conversation_id"]
        sent = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "Bring the requested supplies."}
        )
        assert sent.status_code == 201, sent.text
        message_id = sent.json()["message_id"]

        saved = await client.put(f"/v1/conversations/{conversation_id}/messages/{message_id}/saved")
        assert saved.status_code == 200, saved.text
        assert saved.json()["message_id"] == message_id
        # Repeated save is idempotent and does not create a second bookmark.
        assert (await client.put(f"/v1/conversations/{conversation_id}/messages/{message_id}/saved")).status_code == 200
        history = await client.get(f"/v1/conversations/{conversation_id}/messages")
        assert history.status_code == 200
        assert history.json()[0]["saved_by_me"] is True
        listed = await client.get(f"/v1/conversations/{conversation_id}/saved-messages")
        assert [item["message_id"] for item in listed.json()] == [message_id]

        current["id"] = donor
        donor_history = await client.get(f"/v1/conversations/{conversation_id}/messages")
        assert donor_history.status_code == 200
        assert donor_history.json()[0]["saved_by_me"] is False
        assert (await client.get(f"/v1/conversations/{conversation_id}/saved-messages")).json() == []
        # The other participant may independently save the same message.
        assert (await client.put(f"/v1/conversations/{conversation_id}/messages/{message_id}/saved")).status_code == 200

        current["id"] = outsider
        assert (await client.get(f"/v1/conversations/{conversation_id}/saved-messages")).status_code == 403
        assert (await client.put(f"/v1/conversations/{conversation_id}/messages/{message_id}/saved")).status_code == 403

        current["id"] = requester
        assert (await client.delete(f"/v1/conversations/{conversation_id}/messages/{message_id}/saved")).status_code == 204
        assert (await client.get(f"/v1/conversations/{conversation_id}/saved-messages")).json() == []
        current["id"] = donor
        assert [
            item["message_id"]
            for item in (await client.get(f"/v1/conversations/{conversation_id}/saved-messages")).json()
        ] == [message_id]
        # Each successful message/bookmark mutation has one content-free audit event.
        audit_rows = await run_sql(
            "SELECT actor_id, action, metadata::text FROM audit_events "
            f"WHERE request_id = '{created['request_id']}' AND donor_id = '{donor}' "
            "AND action IN ('message_sent', 'message_saved', 'message_unsaved')"
        )
        assert len(audit_rows) == 4, audit_rows
        assert {(row[0], row[1], row[2]) for row in audit_rows} == {
            (requester, "message_sent", "{}"),
            (requester, "message_saved", "{}"),
            (donor, "message_saved", "{}"),
            (requester, "message_unsaved", "{}"),
        }

        # A valid message ID cannot be saved through a different conversation path.
        assert (await client.put(f"/v1/conversations/not-this-conversation/messages/{message_id}/saved")).status_code == 404

    run_scenario(pg_url, scenario)


def test_saved_message_change_fails_closed_when_audit_insert_fails(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        conversation_id = opened.json()["conversation_id"]
        sent = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "bookmark this"}
        )
        assert sent.status_code == 201, sent.text
        message_id = sent.json()["message_id"]

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_message_saved_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'message_saved' THEN "
                + "RAISE EXCEPTION 'injected audit write failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_message_saved_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_message_saved_audit()"
            )
        await trigger_engine.dispose()

        failed = await client.put(
            f"/v1/conversations/{conversation_id}/messages/{message_id}/saved"
        )
        assert failed.status_code == 503, failed.text
        saved_rows = await run_sql(
            f"SELECT id FROM saved_messages WHERE user_id = '{requester}' AND message_id = '{message_id}'"
        )
        saved_events = await run_sql(
            "SELECT id FROM audit_events WHERE action = 'message_saved' "
            f"AND request_id = '{created['request_id']}' AND actor_id = '{requester}'"
        )
        assert saved_rows == []
        assert saved_events == []

    run_scenario(pg_url, scenario)


def test_message_send_fails_closed_when_audit_insert_fails(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        conversation_id = opened.json()["conversation_id"]

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_message_send_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'message_sent' THEN "
                + "RAISE EXCEPTION 'injected audit write failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_message_send_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_message_send_audit()"
            )
        await trigger_engine.dispose()

        failed = await client.post(
            f"/v1/conversations/{conversation_id}/messages", json={"body": "private message content"}
        )
        assert failed.status_code == 503, failed.text
        messages = await run_sql(
            f"SELECT id FROM messages WHERE conversation_id = '{conversation_id}'"
        )
        events = await run_sql(
            "SELECT id FROM audit_events WHERE action = 'message_sent' "
            f"AND request_id = '{created['request_id']}'"
        )
        assert messages == []
        assert events == []

    run_scenario(pg_url, scenario)


def test_map_visibility_change_and_audit_are_atomic(pg_url):
    """A failed audit insert must roll back consent changes and share revocation."""
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True, exact_sharing=True)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        activated = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/location-share"
        )
        assert activated.status_code == 200, activated.text

        # setup_donor() records the initial visibility choice in the audit
        # log. Capture that existing count so this test checks that the failed
        # update adds no new event rather than incorrectly expecting an empty log.
        baseline_audit_rows = await run_sql(
            "SELECT COUNT(*) FROM audit_events WHERE action = 'donor_map_visibility_updated'",
        )

        # Simulate an audit-storage failure at the database boundary. The
        # privacy update must not partially commit before the audit insert.
        await run_sql(
            """
            CREATE OR REPLACE FUNCTION reject_map_visibility_audit()
            RETURNS trigger AS $$
            BEGIN
                IF NEW.action = 'donor_map_visibility_updated' THEN
                    RAISE EXCEPTION 'simulated audit storage failure';
                END IF;
                RETURN NEW;
            END;
            $$ LANGUAGE plpgsql
            """
        )
        await run_sql(
            """
            CREATE TRIGGER reject_map_visibility_audit_trigger
            BEFORE INSERT ON audit_events
            FOR EACH ROW EXECUTE FUNCTION reject_map_visibility_audit()
            """
        )

        current["id"] = donor
        failed = await client.put(
            f"/v1/donors/{donor}/map-visibility",
            json={"map_visible": False, "exact_location_sharing_enabled": True},
        )
        # Database/audit storage failures use the API-wide retryable 503 contract.
        assert failed.status_code == 503, failed.text

        # The donor's consent and existing share remain unchanged because the
        # privacy update, share revocation, and audit row share one transaction.
        state = await run_sql(
            f"SELECT map_visible, exact_location_sharing_enabled FROM donors WHERE id = '{donor}'",
        )
        assert state == [(True, True)]
        share_state = await run_sql(            f"SELECT status FROM donor_location_shares WHERE request_id = '{created['request_id']}' AND donor_id = '{donor}'",
        )
        assert share_state == [("active",)]
        audit_rows = await run_sql(
            "SELECT COUNT(*) FROM audit_events WHERE action = 'donor_map_visibility_updated'",
        )
        assert audit_rows == baseline_audit_rows

    run_scenario(pg_url, scenario)



def test_profile_mutations_are_audited_without_pii(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("profile-user")
        current["id"] = user

        created = await client.put(
            "/v1/profile",
            json={
                "role": "requester",
                "display_name": "Private Display Name",
                "can_request": True,
                "can_donate": False,
            },
        )
        assert created.status_code == 200, created.text

        create_events = await run_sql(
            "SELECT actor_id, action, metadata FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'profile.created'"
        )
        assert len(create_events) == 1
        assert create_events[0][0] == user
        assert create_events[0][2] == {
            "changed_fields": ["email", "role", "display_name"]
        }

        updated = await client.put(
            "/v1/profile",
            json={
                "role": "donor",
                "display_name": "Private Display Name",
                "can_request": True,
                "can_donate": True,
            },
        )
        assert updated.status_code == 200, updated.text
        # Client-supplied capability flags are ignored; only the explicit
        # donor enrollment endpoint can opt an account into donor capability.
        assert updated.json()["can_request"] is True
        assert updated.json()["can_donate"] is False
        stored_capabilities = await run_sql(
            "SELECT can_request, can_donate FROM lifelink_profiles "
            f"WHERE user_id = '{user}'"
        )
        assert stored_capabilities == [(True, False)]

        update_events = await run_sql(
            "SELECT actor_id, action, metadata FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'profile.updated'"
        )
        assert len(update_events) == 1
        assert update_events[0][0] == user
        assert update_events[0][2] == {
            "changed_fields": ["role"]
        }

        # A repeated profile sync with no changes must not flood the audit log.
        repeated = await client.put(
            "/v1/profile",
            json={
                "role": "donor",
                "display_name": "Private Display Name",
                "can_request": True,
                "can_donate": True,
            },
        )
        assert repeated.status_code == 200, repeated.text
        unchanged_count = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'profile.updated'"
        )
        assert unchanged_count == [(1,)]

        # Neither email nor display-name values are stored in audit metadata.
        metadata_text = str(create_events[0][2]) + str(update_events[0][2])
        assert "@" not in metadata_text
        assert "Private Display Name" not in metadata_text

    run_scenario(pg_url, scenario)


def test_profile_change_rolls_back_when_audit_insert_fails(pg_url):
    """A failed profile audit must not leave a profile mutation committed."""
    async def scenario(client, current, run_sql):
        user = new_user("profile-user")
        current["id"] = user
        created = await client.put(
            "/v1/profile",
            json={
                "role": "requester",
                "display_name": "Test User",
                "can_request": True,
                "can_donate": False,
            },
        )
        assert created.status_code == 200, created.text

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_profile_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'profile.updated' THEN "
                + "RAISE EXCEPTION 'injected profile audit failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_profile_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_profile_audit()"
            )
        await trigger_engine.dispose()

        failed = await client.put(
            "/v1/profile",
            json={
                "role": "donor",
                "display_name": "Test User",
                "can_request": True,
                "can_donate": True,
            },
        )
        assert failed.status_code == 503, failed.text

        stored = await run_sql(
            "SELECT role::text, can_request, can_donate FROM lifelink_profiles "
            f"WHERE user_id = '{user}'"
        )
        assert stored == [("requester", True, False)]
        update_events = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'profile.updated'"
        )
        assert update_events == [(0,)]

    run_scenario(pg_url, scenario)



def test_profile_sync_cannot_grant_account_capabilities(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("capability-escalation")
        current["id"] = user
        created = await client.put(
            "/v1/profile",
            json={
                "role": "requester",
                "display_name": "Capability Test",
                "can_request": False,
                "can_donate": True,
            },
        )
        assert created.status_code == 200, created.text
        assert created.json()["can_request"] is True
        assert created.json()["can_donate"] is False

        existing_request_payload = request_payload(user)
        existing_request = await client.post(
            "/v1/emergency-requests",
            json=existing_request_payload,
        )
        assert existing_request.status_code == 201, existing_request.text

        disabled = await run_sql(
            "UPDATE lifelink_profiles SET can_request = false "
            f"WHERE user_id = '{user}' RETURNING can_request"
        )
        assert disabled == [(False,)]

        # A later profile sync must not restore the administrator-managed flag.
        synced = await client.put(
            "/v1/profile",
            json={
                "role": "donor",
                "display_name": "Capability Test",
                "can_request": True,
                "can_donate": True,
            },
        )
        assert synced.status_code == 200, synced.text
        assert synced.json()["can_request"] is False
        assert synced.json()["can_donate"] is False
        stored = await run_sql(
            "SELECT can_request, can_donate FROM lifelink_profiles "
            f"WHERE user_id = '{user}'"
        )
        assert stored == [(False, False)]

        denied = await client.post(
            "/v1/emergency-requests",
            json=request_payload(user),
        )
        assert denied.status_code == 403, denied.text
        assert "disabled" in denied.json()["detail"].lower()

        broadcast = await client.post(
            f"/v1/emergency-requests/{existing_request.json()['request_id']}/manual-broadcast"
        )
        assert broadcast.status_code == 403, broadcast.text

        editable_payload = {
            key: value
            for key, value in existing_request_payload.items()
            if key not in {"requester_id", "idempotency_key"}
        }
        edited = await client.patch(
            f"/v1/emergency-requests/{existing_request.json()['request_id']}",
            json=editable_payload,
        )
        assert edited.status_code == 403, edited.text

    run_scenario(pg_url, scenario)


def test_disabled_donor_is_hidden_from_map_inbox_and_responses(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, map_visible=True)

        # Migration 036 can recover an explicit historical admin restriction
        # while the old capability flag still says enabled. The persisted
        # restriction must win across map, matching, and donor API boundaries.
        await run_sql(
            "UPDATE lifelink_profiles SET can_donate = true, donor_access_restricted = true "
            f"WHERE user_id = '{donor}'"
        )
        current["id"] = new_user("viewer-restricted-history")
        restricted_map = await client.get("/v1/donor-map")
        assert restricted_map.status_code == 200, restricted_map.text
        assert restricted_map.json()["entries"] == []
        restricted_requester = new_user("requester-restricted-history")
        restricted_request = await submit_request(client, current, restricted_requester)
        assert donor not in [match["donor_id"] for match in restricted_request["matches"]]
        current["id"] = donor
        restricted_inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert restricted_inbox.status_code == 403, restricted_inbox.text

        async def set_admin_donor_capability(enabled: bool) -> None:
            value = "true" if enabled else "false"
            restricted = "false" if enabled else "true"
            await run_sql(
                "UPDATE lifelink_profiles SET "
                f"can_donate = {value}, donor_access_restricted = {restricted} "
                f"WHERE user_id = '{donor}'"
            )

        await set_admin_donor_capability(False)

        # Self-service enrollment and the legacy donor registration route must
        # not override a later administrator restriction.
        current["id"] = donor
        enrollment = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "O+",
                "latitude": 11.244,
                "longitude": 125.001,
                "area": "Tacloban",
                "service_radius_km": 15,
                "availability_status": "available",
                "notifications_enabled": True,
                "display_name": "Test Donor",
                "donor_note": "",
                "preferred_contact_method": "in_app",
                "profile_visible": True,
            },
        )
        assert enrollment.status_code == 403, enrollment.text
        legacy_enrollment = await client.put(
            f"/v1/donors/{donor}",
            json={
                "donor_id": donor,
                "display_name": "Test Donor",
                "blood_type": "O+",
                "latitude": 11.244,
                "longitude": 125.001,
                "service_radius_km": 15,
                "verified": False,
            },
        )
        assert legacy_enrollment.status_code == 403, legacy_enrollment.text

        current["id"] = new_user("viewer")
        map_result = await client.get("/v1/donor-map")
        assert map_result.status_code == 200, map_result.text
        assert map_result.json()["entries"] == []

        created = await submit_request(client, current, requester)
        assert donor not in [match["donor_id"] for match in created["matches"]]

        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 403, inbox.text

        # An explicit administrator re-enable restores eligibility. A later
        # persisted restriction blocks contact, inbox, and response access even
        # if the legacy capability flag remains true.
        await set_admin_donor_capability(True)
        existing_requester = new_user("requester-existing")
        existing = await submit_request(client, current, existing_requester)
        assert donor in [match["donor_id"] for match in existing["matches"]]

        await run_sql(
            "UPDATE lifelink_profiles SET donor_access_restricted = true "
            f"WHERE user_id = '{donor}'"
        )
        current["id"] = existing_requester
        contact_disabled = await client.post(
            f"/v1/emergency-requests/{existing['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert contact_disabled.status_code == 409, contact_disabled.text

        current["id"] = donor
        disabled_inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert disabled_inbox.status_code == 403, disabled_inbox.text
        response = await client.post(
            f"/v1/donors/{donor}/requests/{existing['request_id']}/response",
            json={"response": "accepted"},
        )
        assert response.status_code == 403, response.text

    run_scenario(pg_url, scenario)


async def create_separate_donor_profile(client, current, user_id: str) -> None:
    current["id"] = user_id
    account = await client.put(
        "/v1/profile",
        json={
            "role": "donor",
            "display_name": "Separate Donor",
            "can_request": True,
            "can_donate": False,
        },
    )
    assert account.status_code == 200, account.text
    donor = await client.put(
        "/v1/donor-profile",
        json={
            "blood_type": "O+",
            "latitude": 11.2433,
            "longitude": 125.0,
            "area": "Tacloban",
            "service_radius_km": 15,
            "availability_status": "offline",
            "notifications_enabled": True,
            "display_name": "Separate Donor",
            "donor_note": "",
            "preferred_contact_method": "in_app",
            "profile_visible": True,
        },
    )
    assert donor.status_code == 200, donor.text


def test_donor_profile_create_and_update_are_audited_without_pii(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("audited-donor-profile")
        await create_separate_donor_profile(client, current, user)

        created = await run_sql(
            "SELECT actor_id, action, donor_id, metadata FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'donor_profile_created'"
        )
        assert created == [(
            user,
            "donor_profile_created",
            user,
            {
                "changed_fields": [
                    "blood_type", "latitude", "longitude", "location_source", "area",
                    "availability_status", "last_donation_date",
                    "notifications_enabled", "service_radius_km",
                    "display_name", "donor_note", "preferred_contact_method",
                    "profile_visible",
                ]
            },
        )]

        current["id"] = user
        updated = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "A+",
                "latitude": 11.2433,
                "longitude": 125.0,
                "area": "Updated area",
                "service_radius_km": 20,
                "availability_status": "offline",
                "notifications_enabled": True,
                "display_name": "Updated private name",
                "donor_note": "private note",
                "preferred_contact_method": "in_app",
                "profile_visible": True,
            },
        )
        assert updated.status_code == 200, updated.text

        changed = await run_sql(
            "SELECT actor_id, action, donor_id, metadata FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'donor_profile_updated'"
        )
        assert changed == [(
            user,
            "donor_profile_updated",
            user,
            {"changed_fields": [
                "blood_type", "area", "service_radius_km",
                "display_name", "donor_note",
            ]},
        )]
        assert "Updated private name" not in str(changed)
        assert "private note" not in str(changed)
        assert "11.2433" not in str(changed)

    run_scenario(pg_url, scenario)


def test_donor_profile_update_rolls_back_when_audit_insert_fails(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("donor-profile-rollback")
        await create_separate_donor_profile(client, current, user)

        trigger_engine = create_async_engine(pg_url)
        async with trigger_engine.begin() as connection:
            dollar = "$fn$"
            await connection.exec_driver_sql(
                "CREATE FUNCTION reject_donor_profile_audit() RETURNS trigger AS "
                + dollar
                + " BEGIN IF NEW.action = 'donor_profile_updated' THEN "
                + "RAISE EXCEPTION 'injected donor profile audit failure'; END IF; "
                + "RETURN NEW; END; "
                + dollar
                + " LANGUAGE plpgsql"
            )
            await connection.exec_driver_sql(
                "CREATE TRIGGER reject_donor_profile_audit_trigger "
                "BEFORE INSERT ON audit_events FOR EACH ROW "
                "EXECUTE FUNCTION reject_donor_profile_audit()"
            )
        await trigger_engine.dispose()

        current["id"] = user
        failed = await client.put(
            "/v1/donor-profile",
            json={
                "blood_type": "A+",
                "latitude": 11.2433,
                "longitude": 125.0,
                "area": "Changed area",
                "service_radius_km": 20,
                "availability_status": "offline",
                "notifications_enabled": True,
                "display_name": "Separate Donor",
                "donor_note": "",
                "preferred_contact_method": "in_app",
                "profile_visible": True,
            },
        )
        assert failed.status_code == 503, failed.text

        profile = await run_sql(
            "SELECT blood_type, area, service_radius_km FROM donor_profiles "
            f"WHERE user_id = '{user}'"
        )
        operational = await run_sql(
            "SELECT blood_type, service_radius_km FROM donors "
            f"WHERE user_id = '{user}'"
        )
        events = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'donor_profile_updated'"
        )
        assert profile == [("O+", "Tacloban", 15)]
        assert operational == [("O+", 15)]
        assert events == [(0,)]

    run_scenario(pg_url, scenario)

def test_donor_availability_changes_are_audited_without_location_data(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("separate-donor")
        await create_separate_donor_profile(client, current, user)

        current["id"] = user
        changed = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert changed.status_code == 200, changed.text

        events = await run_sql(
            "SELECT actor_id, action, donor_id, metadata FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'donor_availability_changed'"
        )
        assert len(events) == 1
        assert events[0] == (
            user,
            "donor_availability_changed",
            user,
            {"from": "offline", "to": "available"},
        )

        # Repeating the same preference is idempotent and does not create noise.
        repeated = await client.patch(
            "/v1/donor-profile/availability",
            json={"availability_status": "available"},
        )
        assert repeated.status_code == 200, repeated.text
        count = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'donor_availability_changed'"
        )
        assert count == [(1,)]

        metadata_text = str(events[0][3])
        assert "latitude" not in metadata_text
        assert "longitude" not in metadata_text
        assert "blood_type" not in metadata_text

    run_scenario(pg_url, scenario)


def test_donor_profile_removal_is_audited_with_capability_reset(pg_url):
    async def scenario(client, current, run_sql):
        user = new_user("separate-donor")
        await create_separate_donor_profile(client, current, user)

        current["id"] = user
        removed = await client.delete("/v1/donor-profile")
        assert removed.status_code == 204, removed.text

        profile_rows = await run_sql(
            "SELECT COUNT(*) FROM donor_profiles "
            f"WHERE user_id = '{user}'"
        )
        account_rows = await run_sql(
            "SELECT can_donate FROM lifelink_profiles "
            f"WHERE user_id = '{user}'"
        )
        donor_rows = await run_sql(
            "SELECT available, profile_visible FROM donors "
            f"WHERE user_id = '{user}'"
        )
        events = await run_sql(
            "SELECT actor_id, action, donor_id, metadata FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'donor_profile_deleted'"
        )

        assert profile_rows == [(0,)]
        assert account_rows == [(False,)]
        assert donor_rows == [(False, False)]
        assert events == [
            (
                user,
                "donor_profile_deleted",
                user,
                {
                    "profile_removed": True,
                    "operational_donor_disabled": True,
                    "account_capability_reset": True,
                },
            )
        ]

        # Repeating an already-completed opt-out is idempotent and does not
        # create duplicate security events.
        repeated = await client.delete("/v1/donor-profile")
        assert repeated.status_code == 204, repeated.text
        repeated_count = await run_sql(
            "SELECT COUNT(*) FROM audit_events "
            f"WHERE actor_id = '{user}' AND action = 'donor_profile_deleted'"
        )
        assert repeated_count == [(1,)]

    run_scenario(pg_url, scenario)

