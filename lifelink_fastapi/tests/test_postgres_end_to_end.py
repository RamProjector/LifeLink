"""End-to-end tests for the production (PostgreSQL) API against a real Postgres.

These reproduce what the mock-backed tests cannot: request persistence,
history restore after sign-in, request lifecycle actions, and donor matching
on real enum and timestamptz columns.

Run them with `pip install pgserver` (a pip-installable PostgreSQL). Without
it the whole module is skipped, so CI and Docker builds are unaffected.
"""
from __future__ import annotations

import asyncio
import tempfile
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import pytest
from fastapi import Depends, HTTPException
from starlette.requests import Request

ROOT = Path(__file__).resolve().parents[1]

pgserver = pytest.importorskip("pgserver")

import httpx
from sqlalchemy import event, select, text
from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

from app import admin_api, db_models, main_postgres
from app.db import get_db_session
from app.main_postgres import app
from app.security import Principal, get_postgres_principal

# The hosted database uses PostGIS geography columns; a plain Postgres has no
# such type, and no test here reads those columns.
db_models.GeographyPoint.get_col_spec = lambda self, **kw: "TEXT"  # type: ignore[method-assign]


@pytest.fixture(scope="module")
def pg_url() -> str:
    server = pgserver.get_server(tempfile.mkdtemp(prefix="lifelink-pg-"))
    host = parse_qs(urlsplit(server.get_uri()).query)["host"][0]
    yield f"postgresql+asyncpg://postgres@/postgres?host={host}"
    server.cleanup()


def run_scenario(pg_url: str, scenario):
    """Fresh schema, real API app, per-request DB sessions like production."""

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
                CREATE TABLE IF NOT EXISTS auth.mfa_factors (
                    id UUID PRIMARY KEY,
                    user_id VARCHAR(128) NOT NULL,
                    factor_type TEXT NOT NULL,
                    status TEXT NOT NULL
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
        import asyncpg
        host = parse_qs(urlsplit(pg_url).query)["host"][0]
        migration_connection = await asyncpg.connect(
            user="postgres", database="postgres", host=host
        )
        try:
            await migration_connection.execute(
                (ROOT / "sql" / "026_audit_event_contract.sql").read_text(encoding="utf-8")
            )
        finally:
            await migration_connection.close()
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
                # The end-to-end concurrency scenario can coordinate independent
                # database sessions while requests use the same API dependency.

                async def run_sql(statement: str):
                    async with engine.begin() as conn:
                        result = await conn.execute(text(statement))
                        if statement.lstrip().upper().startswith("SELECT"):
                            return result.all()
                        return None

                await scenario(client, current, run_sql)
        finally:
            app.dependency_overrides.clear()
            await engine.dispose()

    asyncio.run(main())


def test_admin_requires_two_server_confirmed_totp_factors(pg_url: str, monkeypatch):
    async def ignore_denial_audit(session, principal, request, **kwargs):
        return None

    monkeypatch.setattr(admin_api, "_record_denied_admin_attempt", ignore_denial_audit)

    async def scenario(client, current, run_sql):
        user_id = str(uuid.uuid4())
        monkeypatch.setenv("LIFELINK_ADMIN_USER_IDS", user_id)
        request = Request({
            "type": "http",
            "method": "GET",
            "path": "/v1/admin/dashboard",
            "headers": [],
            "query_string": b"",
            "scheme": "http",
            "server": ("test", 80),
            "client": ("127.0.0.1", 12345),
        })

        async with current["sessions"]() as session:
            principal = Principal(
                subject=user_id,
                email="admin-security-test@example.test",
                email_verified=True,
                session_id="admin-security-test-session",
                assurance_level="aal2",
            )
            await run_sql(
                "INSERT INTO auth.mfa_factors (id, user_id, factor_type, status) "
                f"VALUES ('{uuid.uuid4()}', '{user_id}', 'totp', 'verified')"
            )
            with pytest.raises(HTTPException) as denied:
                await admin_api.require_admin(request, principal, session)
            assert denied.value.status_code == 403

            await run_sql(
                "INSERT INTO auth.mfa_factors (id, user_id, factor_type, status) "
                f"VALUES ('{uuid.uuid4()}', '{user_id}', 'totp', 'verified')"
            )
            authorized = await admin_api.require_admin(request, principal, session)
            assert authorized.subject == user_id

    run_scenario(pg_url, scenario)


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


async def setup_donor(
    client, current, donor_id: str, *, claim_verified: bool = False, blood_type: str = "O+", available: bool = True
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
            "latitude": 11.2440,
            "longitude": 125.0010,
            "service_radius_km": 15,
            "verified": claim_verified,
        },
    )
    assert saved.status_code == 200, saved.text
    if available:
        availability = await client.patch(f"/v1/donors/{donor_id}/availability", json={"availability": "available"})
        assert availability.status_code == 200, availability.text
    presence = await client.post(
        f"/v1/donors/{donor_id}/presence",
        json={"latitude": 11.2440, "longitude": 125.0010, "precision_meters": 35},
    )
    assert presence.status_code == 200, presence.text


async def submit_request(client, current, requester_id: str, **kwargs) -> dict:
    current["id"] = requester_id
    response = await client.post("/v1/emergency-requests", json=request_payload(requester_id, **kwargs))
    assert response.status_code == 201, response.text
    return response.json()


def test_self_registered_donor_receives_the_matched_request(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)

        created = await submit_request(client, current, requester)
        # Submitting must not broadcast: matches are stored for review, but no
        # donor notification is created until the requester contacts them.
        assert created["notifications_created"] == 0
        assert [m["donor_id"] for m in created["matches"]] == [donor]

        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [created["request_id"]]

    run_scenario(pg_url, scenario)


def test_submit_does_not_broadcast_but_contact_does(pg_url, monkeypatch):
    pushes: list[dict] = []

    async def capture(recipients, title, body, data):
        pushes.append({"recipients": list(recipients), "data": dict(data)})

    monkeypatch.setattr(main_postgres, "send_push_safely", capture)

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)

        pushes.clear()
        created = await submit_request(client, current, requester)
        assert created["notifications_created"] == 0
        assert pushes == [], "submitting a request must not broadcast to donors"

        current["id"] = requester
        contacted = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert contacted.status_code == 200, contacted.text
        assert pushes, "contacting a selected donor is the intended broadcast trigger"
        assert pushes[-1]["data"]["type"] == "contact_request"
        audit_rows = await run_sql(
            "SELECT action, actor_id, metadata->>'donor_count' FROM audit_events "
            f"WHERE request_id = '{created['request_id']}' AND action = 'contact_requested'"
        )
        assert audit_rows == [("contact_requested", requester, "1")]

    run_scenario(pg_url, scenario)


def test_replaying_request_creation_is_idempotent_and_reports_no_notifications(pg_url):
    """A retry after a lost response returns the same request without side effects.

    Matches are candidates for requester review; they are not donor
    notifications. Replaying the same idempotency key must not report them as
    newly created notifications or insert a second request.
    """
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        payload = request_payload(requester)
        # Exercise the non-AI distance-only path: its strategy must survive
        # database persistence and an idempotent replay.
        payload["ai_matching_enabled"] = False

        current["id"] = requester
        first = await client.post("/v1/emergency-requests", json=payload)
        assert first.status_code == 201, first.text
        first_body = first.json()
        assert [item["donor_id"] for item in first_body["matches"]] == [donor]
        assert first_body["matching_version"] == "v1-distance-only"
        assert first_body["notifications_created"] == 0

        # Simulate the client retrying because the original response was lost.
        replay = await client.post("/v1/emergency-requests", json=payload)
        assert replay.status_code == 201, replay.text
        replay_body = replay.json()
        assert replay_body["request_id"] == first_body["request_id"]
        assert replay_body["status"] == first_body["status"]
        assert replay_body["matching_version"] == "v1-distance-only"
        assert replay_body["notifications_created"] == 0

        engine = create_async_engine(pg_url)
        async with engine.connect() as connection:
            count = await connection.scalar(
                text("SELECT count(*) FROM emergency_requests WHERE idempotency_key = :key"),
                {"key": payload["idempotency_key"]},
            )
        await engine.dispose()
        assert count == 1, "replaying a create request must not insert a duplicate row"

    run_scenario(pg_url, scenario)


def test_reusing_request_idempotency_key_with_changed_payload_is_rejected(pg_url):
    """A key identifies one request intent; changing its payload must not replay it."""
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        payload = request_payload(requester)
        current["id"] = requester
        first = await client.post("/v1/emergency-requests", json=payload)
        assert first.status_code == 201, first.text

        changed = dict(payload)
        changed["units"] = payload["units"] + 1
        replay = await client.post("/v1/emergency-requests", json=changed)
        assert replay.status_code == 422, replay.text
        assert "different emergency request" in replay.json()["detail"]

        count = await run_sql(
            "SELECT count(*) FROM emergency_requests "
            f"WHERE idempotency_key = '{payload['idempotency_key']}'"
        )
        assert count == [(1,)], "a changed-payload retry must not create another request"

    run_scenario(pg_url, scenario)


def test_concurrent_request_creation_with_same_key_returns_one_request(pg_url):
    """Simultaneous retries serialize and converge on one durable request."""
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        payload = request_payload(requester)
        current["id"] = requester

        first, second = await asyncio.gather(
            client.post("/v1/emergency-requests", json=payload),
            client.post("/v1/emergency-requests", json=payload),
        )
        assert first.status_code == 201, first.text
        assert second.status_code == 201, second.text
        first_body, second_body = first.json(), second.json()
        assert first_body["request_id"] == second_body["request_id"]
        assert first_body["notifications_created"] == 0
        assert second_body["notifications_created"] == 0

        count = await run_sql(
            "SELECT count(*) FROM emergency_requests "
            f"WHERE idempotency_key = '{payload['idempotency_key']}'"
        )
        assert count == [(1,)], "concurrent retries must persist exactly one request"

    run_scenario(pg_url, scenario)


def test_cancel_stops_the_donor_search_broadcast(pg_url):
    """Cancelling a request must stop its donor search, not just flip its status.

    The broadcast is the donor-search result set: the matches created at submit
    time. Cancel must withdraw them so the donor inbox stops showing the request
    and the requester no longer sees a live match for a cancelled request.
    """

    async def scenario(client, current, run_sql):
        """Submit, verify the broadcast is live, cancel, then verify it is stopped."""
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)

        created = await submit_request(client, current, requester)
        assert [m["donor_id"] for m in created["matches"]] == [donor]

        # The donor search is live: the donor sees the request in their inbox.
        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [created["request_id"]]

        # Cancel the request.
        current["id"] = requester
        cancelled = await client.post(f"/v1/emergency-requests/{created['request_id']}/cancel")
        assert cancelled.status_code == 200, cancelled.text
        assert cancelled.json()["status"] == "cancelled"

        # The donor search is stopped: the request is gone from the donor inbox.
        current["id"] = donor
        inbox_after = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox_after.status_code == 200, inbox_after.text
        assert inbox_after.json() == [], "cancel must stop the donor search broadcast"

        # The match the broadcast created is withdrawn, so the requester no longer
        # sees it as a live match for the cancelled request.
        current["id"] = requester
        status = await client.get(f"/v1/emergency-requests/{created['request_id']}")
        assert status.status_code == 200, status.text
        assert status.json()["matches"] == [], "cancel must withdraw the donor-search matches"
        match_rows = await run_sql(
            "SELECT status::text, responded_at FROM request_matches "
            f"WHERE request_id = '{created['request_id']}'"
        )
        assert match_rows == [("withdrawn", None)], "withdrawal must not fabricate a donor response"
        audit_rows = await run_sql(
            "SELECT action, actor_id FROM audit_events "
            f"WHERE request_id = '{created['request_id']}' AND action = 'request_cancelled'"
        )
        assert audit_rows == [("request_cancelled", requester)]

    run_scenario(pg_url, scenario)


def test_sweeper_expires_requests_and_closes_open_matches_and_contacts(pg_url):
    """The background sweep expires requests and closes their active child rows."""

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        contacted = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert contacted.status_code == 200, contacted.text

        # The deadline passes with a pending donor contact and no client read.
        await run_sql(
            f"UPDATE emergency_requests SET response_deadline = now() - interval '1 hour' "
            f"WHERE id = '{created['request_id']}'"
        )

        # A different requester may create a request while the first request is
        # overdue but has not yet been swept.
        other_requester = new_user("other-requester")
        still_open = await submit_request(client, current, other_requester)

        from app.repositories import SqlAlchemyRequestStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        async with sessions() as session:
            expired = await SqlAlchemyRequestStore(session).expire_timed_out_requests_async()
        await engine.dispose()
        assert expired >= 1

        rows = await run_sql(
            "SELECT id, status::text, updated_at > created_at "
            f"FROM emergency_requests WHERE id IN ('{created['request_id']}', '{still_open['request_id']}')"
        )
        by_id = {row[0]: (row[1], row[2]) for row in rows}
        assert by_id[created["request_id"]] == ("expired", True)
        assert by_id[still_open["request_id"]][0] in {
            "matching",
            "awaiting_responses",
            "partially_fulfilled",
            "manual_broadcast",
        }

        match_rows = await run_sql(
            "SELECT status::text FROM request_matches "
            f"WHERE request_id = '{created['request_id']}'"
        )
        contact_rows = await run_sql(
            "SELECT status FROM donor_contact_requests "
            f"WHERE request_id = '{created['request_id']}'"
        )
        assert match_rows == [("withdrawn",)]
        assert contact_rows == [("cancelled",)]
        expiry_audit = await run_sql(
            "SELECT action, actor_id, metadata->>'reason' FROM audit_events "
            f"WHERE request_id = '{created['request_id']}' AND action = 'request_expired'"
        )
        assert expiry_audit == [("request_expired", "system", "response_deadline_elapsed")]

    run_scenario(pg_url, scenario)


def test_donor_response_after_deadline_expires_request_and_closes_children(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        contacted = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert contacted.status_code == 200, contacted.text

        await run_sql(
            f"UPDATE emergency_requests SET response_deadline = now() - interval '1 second' "
            f"WHERE id = '{created['request_id']}'"
        )
        current["id"] = donor
        response = await client.post(
            f"/v1/donors/{donor}/requests/{created['request_id']}/response",
            json={"response": "accepted"},
        )
        assert response.status_code == 409, response.text

        request_rows = await run_sql(
            "SELECT status::text FROM emergency_requests "
            f"WHERE id = '{created['request_id']}'"
        )
        match_rows = await run_sql(
            "SELECT status::text FROM request_matches "
            f"WHERE request_id = '{created['request_id']}'"
        )
        contact_rows = await run_sql(
            "SELECT status FROM donor_contact_requests "
            f"WHERE request_id = '{created['request_id']}'"
        )
        assert request_rows == [("expired",)]
        assert match_rows == [("withdrawn",)]
        assert contact_rows == [("cancelled",)]

    run_scenario(pg_url, scenario)


def test_sweeper_limit_bounds_a_single_sweep(pg_url):
    """A single sweep must not transition more than ``limit`` requests.

    A large backlog has to be drained across ticks instead of loading every row
    into one transaction, so the bound is part of the sweeper's contract.
    """

    async def scenario(client, current, run_sql):
        requesters = [new_user("requester") for _ in range(3)]
        created = [await submit_request(client, current, requester) for requester in requesters]
        ids = ", ".join(f"'{item['request_id']}'" for item in created)
        await run_sql(
            f"UPDATE emergency_requests SET response_deadline = now() - interval '1 hour' "
            f"WHERE id IN ({ids})"
        )

        from app.repositories import SqlAlchemyRequestStore

        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        async with sessions() as session:
            first = await SqlAlchemyRequestStore(session).expire_timed_out_requests_async(limit=2)
        async with sessions() as session:
            second = await SqlAlchemyRequestStore(session).expire_timed_out_requests_async(limit=2)
        await engine.dispose()

        assert first == 2, "the sweep must stop at the requested limit"
        assert second == 1, "the next tick must pick up the remainder"

    run_scenario(pg_url, scenario)


def test_sweeper_filters_statuses_orders_oldest_first_and_is_idempotent(pg_url, monkeypatch):
    """Exercise SQL eligibility and batch ordering, which a mocked session cannot prove."""
    from app import repositories
    from app.repositories import SqlAlchemyRequestStore

    now = datetime.now(UTC)
    previous_update = now - timedelta(days=2)

    class FrozenDateTime(datetime):
        @classmethod
        def now(cls, tz=None):
            return now.astimezone(tz) if tz else now.replace(tzinfo=None)

    monkeypatch.setattr(repositories, "datetime", FrozenDateTime)

    async def scenario(client, current, run_sql):
        # Deliberately insert out of deadline order, with terminal and future
        # rows mixed in. The boundary row is due at exactly the sweep's clock.
        cases = [
            ("matching", now - timedelta(minutes=1), True),
            ("fulfilled", now - timedelta(days=1), False),
            ("awaiting_responses", now - timedelta(minutes=3), True),
            ("cancelled", now - timedelta(days=1), False),
            ("partially_fulfilled", now - timedelta(minutes=2), True),
            ("expired", now - timedelta(days=1), False),
            ("manual_broadcast", now, True),
            ("draft", now - timedelta(days=1), False),
            ("awaiting_responses", now + timedelta(microseconds=1), False),
        ]
        # The sweep is global; distinct owners also avoid the per-user create limit.
        ids = [(await submit_request(client, current, new_user("requester")))["request_id"] for _ in cases]
        engine = create_async_engine(pg_url)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        try:
            async with engine.begin() as conn:
                for request_id, (status, deadline, _) in zip(ids, cases, strict=True):
                    await conn.execute(
                        text("UPDATE emergency_requests SET status = :status, response_deadline = :deadline, "
                             "updated_at = :updated WHERE id = :id"),
                        {"id": request_id, "status": status, "deadline": deadline, "updated": previous_update},
                    )

            async with sessions() as session:
                assert await SqlAlchemyRequestStore(session).expire_timed_out_requests_async(limit=2) == 2

            async with engine.connect() as conn:
                rows = (await conn.execute(text("SELECT id FROM emergency_requests WHERE updated_at = :now"), {"now": now})).all()
                assert {row[0] for row in rows} == {ids[2], ids[4]}

            async with sessions() as session:
                assert await SqlAlchemyRequestStore(session).expire_timed_out_requests_async(limit=2) == 2
            async with sessions() as session:
                assert await SqlAlchemyRequestStore(session).expire_timed_out_requests_async(limit=2) == 0

            async with engine.connect() as conn:
                rows = (await conn.execute(text("SELECT id, status::text, updated_at FROM emergency_requests"))).all()
            persisted = {row[0]: (row[1], row[2]) for row in rows}
            for request_id, (status, _, eligible) in zip(ids, cases, strict=True):
                expected = ("expired", now) if eligible else (status, previous_update)
                assert persisted[request_id] == expected
        finally:
            await engine.dispose()

    run_scenario(pg_url, scenario)


def test_cancel_resets_request_and_allows_a_new_one(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        selected = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert selected.status_code == 200, selected.text

        cancelled = await client.post(f"/v1/emergency-requests/{created['request_id']}/cancel")
        assert cancelled.status_code == 200, cancelled.text
        assert cancelled.json()["status"] == "cancelled"

        # The cancelled request's open contacts are closed, not left pending.
        contacts = await client.get(f"/v1/emergency-requests/{created['request_id']}/contacts")
        assert contacts.status_code == 200, contacts.text
        assert contacts.json()[0]["status"] == "cancelled"

        # The donor no longer sees the cancelled request in their inbox.
        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert inbox.json() == []

        # A brand-new request can still be created afterwards.
        current["id"] = requester
        second = await submit_request(client, current, requester)
        assert second["request_id"] != created["request_id"]
        history = await client.get("/v1/emergency-requests")
        assert history.status_code == 200, history.text
        statuses = {item["request_id"]: item["status"] for item in history.json()}
        assert statuses[created["request_id"]] == "cancelled"
        assert statuses[second["request_id"]] == "awaiting_responses"

    run_scenario(pg_url, scenario)


def test_blood_type_change_immediately_rematches_active_requests(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        # The donor starts as A+, which is not compatible with an O+ request.
        await setup_donor(client, current, donor, blood_type="A+")

        created = await submit_request(client, current, requester)
        assert created["matches"] == []

        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert inbox.json() == []

        # Changing the blood type to O+ must surface the active O+ request at once.
        saved = await client.put(
            f"/v1/donors/{donor}",
            json={
                "donor_id": donor,
                "display_name": "Test Donor",
                "blood_type": "O+",
                "latitude": 11.2440,
                "longitude": 125.0010,
                "service_radius_km": 15,
                "verified": False,
            },
        )
        assert saved.status_code == 200, saved.text

        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [created["request_id"]]

        # Changing away again removes the now-incompatible request.
        saved = await client.put(
            f"/v1/donors/{donor}",
            json={
                "donor_id": donor,
                "display_name": "Test Donor",
                "blood_type": "A+",
                "latitude": 11.2440,
                "longitude": 125.0010,
                "service_radius_km": 15,
                "verified": False,
            },
        )
        assert saved.status_code == 200, saved.text
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert inbox.json() == []

    run_scenario(pg_url, scenario)


def test_donor_inbox_excludes_expired_and_closed_requests(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("donor")
        active_requester = new_user("active-requester")
        expired_requester = new_user("expired-requester")
        cancelled_requester = new_user("cancelled-requester")
        fulfilled_requester = new_user("fulfilled-requester")
        await setup_donor(client, current, donor)

        active = await submit_request(client, current, active_requester)
        expired = await submit_request(client, current, expired_requester)
        cancelled = await submit_request(client, current, cancelled_requester)
        fulfilled = await submit_request(client, current, fulfilled_requester)
        await run_sql(
            "UPDATE emergency_requests SET response_deadline = now() - interval '5 minutes' "
            f"WHERE id = '{expired['request_id']}'"
        )
        await run_sql(
            f"UPDATE emergency_requests SET status = 'cancelled' WHERE id = '{cancelled['request_id']}'"
        )
        await run_sql(
            f"UPDATE emergency_requests SET status = 'fulfilled' WHERE id = '{fulfilled['request_id']}'"
        )

        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [active["request_id"]]

    run_scenario(pg_url, scenario)


def test_request_history_survives_the_deadline_passing(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        created = await submit_request(client, current, requester)

        # "Sign out, sign back in": history is the only thing the app has to restore from.
        history = await client.get("/v1/emergency-requests")
        assert history.status_code == 200, history.text
        assert [item["request_id"] for item in history.json()] == [created["request_id"]]

        # Time passes: the deadline is now behind us.
        await run_sql("UPDATE emergency_requests SET response_deadline = now() - interval '5 minutes'")

        history = await client.get("/v1/emergency-requests")
        assert history.status_code == 200, history.text
        items = history.json()
        assert [item["request_id"] for item in items] == [created["request_id"]]
        assert items[0]["status"] == "expired"

        status = await client.get(f"/v1/emergency-requests/{created['request_id']}")
        assert status.status_code == 200, status.text
        assert status.json()["status"] == "expired"

        # An old expired request must not stop a new one from being saved or listed.
        second = await submit_request(client, current, requester)
        history = await client.get("/v1/emergency-requests")
        assert history.status_code == 200, history.text
        assert {item["request_id"] for item in history.json()} == {created["request_id"], second["request_id"]}

    run_scenario(pg_url, scenario)


def test_requester_cannot_create_two_active_requests_concurrently(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        current["id"] = requester
        first_payload = request_payload(requester)
        second_payload = request_payload(requester)

        first, second = await asyncio.gather(
            client.post("/v1/emergency-requests", json=first_payload),
            client.post("/v1/emergency-requests", json=second_payload),
        )
        assert sorted([first.status_code, second.status_code]) == [201, 409]
        conflict = first if first.status_code == 409 else second
        assert "active_request_exists" in conflict.json()["detail"]

        rows = await run_sql(
            "SELECT count(*) FROM emergency_requests "
            f"WHERE requester_id = '{requester}' "
            "AND status IN ('matching', 'awaiting_responses', 'partially_fulfilled', 'manual_broadcast') "
            "AND response_deadline > now()"
        )
        assert rows == [(1,)]

        created = first if first.status_code == 201 else second
        request_id = created.json()["request_id"]
        cancelled = await client.post(f"/v1/emergency-requests/{request_id}/cancel")
        assert cancelled.status_code == 200, cancelled.text

        replacement = await submit_request(client, current, requester)
        assert replacement["request_id"] != request_id

    run_scenario(pg_url, scenario)


def test_requester_can_edit_pending_request_before_any_donor_contact(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]

        current["id"] = requester
        editable = await client.get(f"/v1/emergency-requests/{request_id}/editable")
        assert editable.status_code == 200, editable.text
        assert editable.json()["payload"]["units"] == 2
        assert editable.json()["payload"]["location"]["latitude"] == 11.2433

        update_payload = request_payload(requester)
        update_payload.pop("requester_id")
        update_payload.pop("idempotency_key")
        update_payload["units"] = 3
        update_payload["urgency"] = "planned"
        update_payload["note"] = "Updated verified blood-bank requirement"
        current["id"] = requester
        edited = await client.patch(f"/v1/emergency-requests/{request_id}", json=update_payload)
        assert edited.status_code == 200, edited.text
        assert edited.json()["request_id"] == request_id
        assert edited.json()["notifications_created"] == 0

        update_payload["units"] = 4
        repeated_edit = await client.patch(f"/v1/emergency-requests/{request_id}", json=update_payload)
        assert repeated_edit.status_code == 200, repeated_edit.text

        rows = await run_sql(
            "SELECT units, urgency, status, idempotency_key FROM emergency_requests "
            f"WHERE id = '{request_id}'"
        )
        assert rows[0][0:3] == (4, "planned", "awaiting_responses")
        assert rows[0][3]
        match_rows = await run_sql(
            "SELECT count(*) FROM request_matches WHERE request_id = '" + request_id + "'"
        )
        assert match_rows[0][0] == 1

        history = await client.get("/v1/emergency-requests")
        item = next(row for row in history.json() if row["request_id"] == request_id)
        assert item["units"] == 4
        assert item["urgency"] == "planned"

        contacted = await client.post(
            f"/v1/emergency-requests/{request_id}/contact",
            json={"donor_ids": [donor]},
        )
        assert contacted.status_code == 200, contacted.text
        blocked_edit = await client.patch(f"/v1/emergency-requests/{request_id}", json=update_payload)
        assert blocked_edit.status_code == 409
        blocked_details = await client.get(f"/v1/emergency-requests/{request_id}/editable")
        assert blocked_details.status_code == 409

        current["id"] = new_user("unrelated")
        denied = await client.patch(f"/v1/emergency-requests/{request_id}", json=update_payload)
        assert denied.status_code == 403
        denied_details = await client.get(f"/v1/emergency-requests/{request_id}/editable")
        assert denied_details.status_code == 403

    run_scenario(pg_url, scenario)


def test_cancelled_request_can_be_reposted_with_fresh_identity_and_idempotency(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        created = await submit_request(client, current, requester)
        old_id = created["request_id"]
        old_key = await run_sql(
            "SELECT idempotency_key FROM emergency_requests "
            f"WHERE id = '{old_id}'"
        )
        cancelled = await client.post(f"/v1/emergency-requests/{old_id}/cancel")
        assert cancelled.status_code == 200, cancelled.text

        current["id"] = requester
        reposted = await client.post(
            f"/v1/emergency-requests/{old_id}/repost",
            json={"response_deadline": (datetime.now(UTC) + timedelta(hours=2)).isoformat()},
        )
        assert reposted.status_code == 201, reposted.text
        new_id = reposted.json()["request_id"]
        assert new_id != old_id
        new_key = await run_sql(
            "SELECT idempotency_key FROM emergency_requests "
            f"WHERE id = '{new_id}'"
        )
        assert old_key[0][0] != new_key[0][0]
        assert await run_sql(
            "SELECT status FROM emergency_requests WHERE id = '" + old_id + "'"
        ) == [("cancelled",)]

        retry = await client.post(
            f"/v1/emergency-requests/{old_id}/repost",
            json={"response_deadline": (datetime.now(UTC) + timedelta(hours=2)).isoformat()},
        )
        assert retry.status_code == 201, retry.text
        assert retry.json()["request_id"] == new_id

        cancelled_repost = await client.post(f"/v1/emergency-requests/{new_id}/cancel")
        assert cancelled_repost.status_code == 200, cancelled_repost.text
        repost_after_terminal = await client.post(
            f"/v1/emergency-requests/{old_id}/repost",
            json={"response_deadline": (datetime.now(UTC) + timedelta(hours=2)).isoformat()},
        )
        assert repost_after_terminal.status_code == 201, repost_after_terminal.text
        assert repost_after_terminal.json()["request_id"] != new_id
        await client.post(f"/v1/emergency-requests/{repost_after_terminal.json()['request_id']}/cancel")
        second_source = await submit_request(client, current, requester)
        second_source_id = second_source["request_id"]
        second_source_cancel = await client.post(f"/v1/emergency-requests/{second_source_id}/cancel")
        assert second_source_cancel.status_code == 200, second_source_cancel.text
        active_request = await submit_request(client, current, requester)
        blocked_repost = await client.post(
            f"/v1/emergency-requests/{second_source_id}/repost",
            json={"response_deadline": (datetime.now(UTC) + timedelta(hours=2)).isoformat()},
        )
        assert blocked_repost.status_code == 409
        assert "active_request_exists" in blocked_repost.text
        assert active_request["request_id"] != second_source_id

        current["id"] = new_user("unrelated")
        denied = await client.post(
            f"/v1/emergency-requests/{old_id}/repost",
            json={"response_deadline": (datetime.now(UTC) + timedelta(hours=2)).isoformat()},
        )
        assert denied.status_code == 403

    run_scenario(pg_url, scenario)


def test_critical_request_can_be_reposted_with_a_compliant_deadline(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("critical-reposter")
        created = await submit_request(client, current, requester)
        old_id = created["request_id"]
        await run_sql(
            "UPDATE emergency_requests SET urgency = 'critical' "
            f"WHERE id = '{old_id}'"
        )
        cancelled = await client.post(f"/v1/emergency-requests/{old_id}/cancel")
        assert cancelled.status_code == 200, cancelled.text

        current["id"] = requester
        reposted = await client.post(
            f"/v1/emergency-requests/{old_id}/repost",
            json={"response_deadline": (datetime.now(UTC) + timedelta(hours=12)).isoformat()},
        )
        assert reposted.status_code == 201, reposted.text
        new_id = reposted.json()["request_id"]
        deadline = await run_sql(
            "SELECT response_deadline > now(), "
            "response_deadline <= now() + interval '2 hours' "
            f"FROM emergency_requests WHERE id = '{new_id}'"
        )
        assert deadline == [(True, True)]

    run_scenario(pg_url, scenario)


def test_overdue_active_request_is_expired_before_replacement(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        created = await submit_request(client, current, requester)
        request_id = created["request_id"]

        await run_sql(
            "UPDATE emergency_requests SET response_deadline = now() - interval '1 minute' "
            f"WHERE id = '{request_id}'"
        )
        replacement = await submit_request(client, current, requester)

        # Verify the write itself expired the old row; the GET endpoint also
        # performs expiry maintenance and must not be what makes this pass.
        async with current["sessions"]() as verify_session:
            persisted_status = await verify_session.scalar(
                text("SELECT status::text FROM emergency_requests WHERE id = :request_id"),
                {"request_id": request_id},
            )
        assert persisted_status == "expired"

        old = await client.get(f"/v1/emergency-requests/{request_id}")
        assert old.status_code == 200, old.text
        assert old.json()["status"] == "expired"
        assert replacement["request_id"] != request_id

    run_scenario(pg_url, scenario)


def test_cancel_fulfill_and_manual_broadcast_succeed(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("requester")

        first = await submit_request(client, current, requester)
        cancelled = await client.post(f"/v1/emergency-requests/{first['request_id']}/cancel")
        assert cancelled.status_code == 200, cancelled.text
        assert cancelled.json()["status"] == "cancelled"

        # Repeating cancellation is idempotent, but a terminal request cannot
        # be reopened through a conflicting lifecycle action.
        repeated_cancel = await client.post(f"/v1/emergency-requests/{first['request_id']}/cancel")
        assert repeated_cancel.status_code == 200, repeated_cancel.text
        rejected_fulfill = await client.post(f"/v1/emergency-requests/{first['request_id']}/fulfill")
        assert rejected_fulfill.status_code == 409, rejected_fulfill.text

        second = await submit_request(client, current, requester)
        fulfilled = await client.post(f"/v1/emergency-requests/{second['request_id']}/fulfill")
        assert fulfilled.status_code == 200, fulfilled.text
        assert fulfilled.json()["status"] == "fulfilled"
        fulfilled_audit = await run_sql(
            "SELECT action, actor_id FROM audit_events "
            f"WHERE request_id = '{second['request_id']}' AND action = 'request_fulfilled'"
        )
        assert fulfilled_audit == [("request_fulfilled", requester)]
        rejected_cancel = await client.post(f"/v1/emergency-requests/{second['request_id']}/cancel")
        assert rejected_cancel.status_code == 409, rejected_cancel.text
        rejected_broadcast = await client.post(f"/v1/emergency-requests/{second['request_id']}/manual-broadcast")
        assert rejected_broadcast.status_code == 409, rejected_broadcast.text

        third = await submit_request(client, current, requester)
        broadcast = await client.post(f"/v1/emergency-requests/{third['request_id']}/manual-broadcast")
        assert broadcast.status_code == 200, broadcast.text
        broadcast_audit = await run_sql(
            "SELECT action, actor_id FROM audit_events "
            f"WHERE request_id = '{third['request_id']}' AND action = 'request_manual_broadcast'"
        )
        assert broadcast_audit == [("request_manual_broadcast", requester)]

        history = await client.get("/v1/emergency-requests")
        assert history.status_code == 200, history.text
        statuses = {item["request_id"]: item["status"] for item in history.json()}
        assert statuses[first["request_id"]] == "cancelled"
        assert statuses[second["request_id"]] == "fulfilled"
        assert statuses[third["request_id"]] == "manual_broadcast"

    run_scenario(pg_url, scenario)


def test_donor_acceptance_waits_for_request_cancellation(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        sessions = current["sessions"]

        async with sessions() as locking_session:
            request_row = await locking_session.scalar(
                select(db_models.EmergencyRequest)
                .where(db_models.EmergencyRequest.id == created["request_id"])
                .with_for_update()
            )
            assert request_row is not None

            lock_requested = asyncio.Event()
            loop = asyncio.get_running_loop()

            def observe_request_lock(connection, cursor, statement, parameters, context, executemany):
                if "FOR UPDATE" in statement.upper() and "EMERGENCY_REQUESTS" in statement.upper():
                    loop.call_soon_threadsafe(lock_requested.set)

            engine = current["engine"]
            event.listen(engine.sync_engine, "before_cursor_execute", observe_request_lock)
            try:
                current["id"] = donor
                response_task = asyncio.create_task(
                    client.post(
                        f"/v1/donors/{donor}/requests/{created['request_id']}/response",
                        json={"response": "accepted"},
                    )
                )
                # Observe the donor query reaching the database before asserting
                # it is blocked by the request lock (avoids a timing-only test).
                await asyncio.wait_for(lock_requested.wait(), timeout=5)
                assert not response_task.done()

                await main_postgres.SqlAlchemyRequestStore(locking_session).set_cancelled_async(
                    created["request_id"]
                )
            finally:
                event.remove(engine.sync_engine, "before_cursor_execute", observe_request_lock)

        response = await response_task
        assert response.status_code == 409, response.text
        current["id"] = requester
        restored = await client.get(f"/v1/emergency-requests/{created['request_id']}")
        assert restored.status_code == 200, restored.text
        assert restored.json()["status"] == "cancelled"
        assert restored.json()["matches"] == []

    run_scenario(pg_url, scenario)


def test_donor_response_is_saved_and_survives_a_new_session(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        restored = await client.get(f"/v1/emergency-requests/{created['request_id']}")
        assert restored.status_code == 200, restored.text
        assert [match["donor_id"] for match in restored.json()["matches"]] == [donor]
        assert "latitude" not in restored.json()["matches"][0]
        assert "longitude" not in restored.json()["matches"][0]

        current["id"] = donor
        accepted = await client.post(
            f"/v1/donors/{donor}/requests/{created['request_id']}/response", json={"response": "accepted"}
        )
        assert accepted.status_code == 200, accepted.text

        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert inbox.json()[0]["status"] == "confirmed"

    run_scenario(pg_url, scenario)


def test_donor_arrival_does_not_block_requester_contact_completion(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = requester
        selected = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert selected.status_code == 200, selected.text

        current["id"] = donor
        accepted = await client.post(
            f"/v1/donors/{donor}/requests/{created['request_id']}/response", json={"response": "accepted"}
        )
        assert accepted.status_code == 200, accepted.text
        arrived = await client.post(
            f"/v1/donors/{donor}/requests/{created['request_id']}/response", json={"response": "arrived"}
        )
        assert arrived.status_code == 200, arrived.text
        response_audit = await run_sql(
            "SELECT action, actor_id, metadata->>'response' FROM audit_events "
            f"WHERE request_id = '{created['request_id']}' "
            "AND action IN ('donor_response_accepted', 'donor_response_arrived') ORDER BY action"
        )
        assert response_audit == [
            ("donor_response_accepted", donor, "accepted"),
            ("donor_response_arrived", donor, "arrived"),
        ]

        current["id"] = requester
        contacts = await client.get(f"/v1/emergency-requests/{created['request_id']}/contacts")
        assert contacts.status_code == 200, contacts.text
        assert contacts.json()[0]["status"] == "arrived"
        assert contacts.json()[0]["accepted_at"] is not None
        shared = await client.patch(
            f"/v1/emergency-requests/{created['request_id']}/contacts/{donor}",
            json={"status": "contact_shared"},
        )
        assert shared.status_code == 200, shared.text
        assert shared.json()["status"] == "contact_shared"

        repeated = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert repeated.status_code == 200, repeated.text
        assert repeated.json()["donor_ids"] == []
        contacts_after_repeat = await client.get(f"/v1/emergency-requests/{created['request_id']}/contacts")
        assert contacts_after_repeat.status_code == 200, contacts_after_repeat.text
        assert contacts_after_repeat.json()[0]["status"] == "contact_shared"
        assert contacts_after_repeat.json()[0]["contact_shared_at"] is not None

        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert inbox.json()[0]["status"] == "contact_shared"

        current["id"] = requester
        history = await client.get("/v1/emergency-requests")
        assert history.status_code == 200, history.text
        assert history.json()[0]["matches_responded"] == 1
        status = await client.get(f"/v1/emergency-requests/{created['request_id']}")
        assert status.status_code == 200, status.text
        assert status.json()["matches_responded"] == 1

    run_scenario(pg_url, scenario)


def test_donor_response_before_requester_selection_is_preserved(pg_url):
    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)

        current["id"] = donor
        accepted = await client.post(
            f"/v1/donors/{donor}/requests/{created['request_id']}/response", json={"response": "accepted"}
        )
        assert accepted.status_code == 200, accepted.text

        current["id"] = requester
        selected = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/contact",
            json={"donor_ids": [donor]},
        )
        assert selected.status_code == 200, selected.text
        assert selected.json()["donor_ids"] == [donor]
        contacts = await client.get(f"/v1/emergency-requests/{created['request_id']}/contacts")
        assert contacts.status_code == 200, contacts.text
        assert contacts.json()[0]["status"] == "accepted"
        assert contacts.json()[0]["accepted_at"] is not None

    run_scenario(pg_url, scenario)


def test_strict_mode_only_matches_verified_donors(pg_url, monkeypatch):
    monkeypatch.setenv("LIFELINK_REQUIRE_VERIFIED_DONORS", "true")

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        assert created["notifications_created"] == 0
        assert created["matches"] == []

        await run_sql(f"UPDATE donors SET verified = TRUE WHERE id = '{donor}'")
        current["id"] = requester
        cancelled = await client.post(f"/v1/emergency-requests/{created['request_id']}/cancel")
        assert cancelled.status_code == 200, cancelled.text
        created = await submit_request(client, current, requester)
        assert created["notifications_created"] == 0
        assert [m["donor_id"] for m in created["matches"]] == [donor]

    run_scenario(pg_url, scenario)


def test_a_client_cannot_mark_itself_verified(pg_url):
    async def scenario(client, current, run_sql):
        donor = new_user("donor")
        await setup_donor(client, current, donor, claim_verified=True)
        current["id"] = donor
        profile = await client.get(f"/v1/donors/{donor}")
        assert profile.status_code == 200, profile.text
        assert profile.json()["verified"] is False

    run_scenario(pg_url, scenario)


def test_going_available_matches_existing_active_requests(pg_url):
    """A donor who becomes available must be matched to requests already open.

    Matching runs when a request is submitted, so a donor who was offline at
    that moment has no stored match. When they later go available they must be
    matched to the still-open requests, otherwise a donor who turns on
    availability never receives anything until a brand-new request is created.
    """

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        # The donor completes setup but stays offline while the request is made.
        await setup_donor(client, current, donor, available=False)

        created = await submit_request(client, current, requester)
        assert created["matches"] == [], "an offline donor must not be matched at submit time"

        current["id"] = donor
        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert inbox.json() == []

        # Going available must surface the already-open request immediately.
        available = await client.patch(f"/v1/donors/{donor}/availability", json={"availability": "available"})
        assert available.status_code == 200, available.text

        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [created["request_id"]]

        # The requester can now see and contact the newly matched donor.
        current["id"] = requester
        status = await client.get(f"/v1/emergency-requests/{created['request_id']}")
        assert status.status_code == 200, status.text
        assert [m["donor_id"] for m in status.json()["matches"]] == [donor]

    run_scenario(pg_url, scenario)


def test_going_available_does_not_match_own_or_closed_requests(pg_url):
    """Becoming available must not match a donor to their own or closed requests."""

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor, available=False)

        # The donor's own request must never appear as a donor opportunity.
        own = await submit_request(client, current, donor)
        # A request that will be cancelled before the donor goes available.
        cancelled = await submit_request(client, current, requester)
        current["id"] = requester
        await client.post(f"/v1/emergency-requests/{cancelled['request_id']}/cancel")
        # A request that will have expired before the donor goes available.
        expired = await submit_request(client, current, requester)
        await run_sql(
            f"UPDATE emergency_requests SET response_deadline = now() - interval '5 minutes' "
            f"WHERE id = '{expired['request_id']}'"
        )
        # A request that is still open and must match.
        active = await submit_request(client, current, requester)

        current["id"] = donor
        available = await client.patch(f"/v1/donors/{donor}/availability", json={"availability": "available"})
        assert available.status_code == 200, available.text

        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [active["request_id"]]
        assert own["request_id"] not in {item["request_id"] for item in inbox.json()}

    run_scenario(pg_url, scenario)


def test_going_available_does_not_duplicate_an_existing_match(pg_url):
    """Re-selecting availability must not create a second match for one request."""

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        assert [m["donor_id"] for m in created["matches"]] == [donor]

        current["id"] = donor
        for _ in range(2):
            available = await client.patch(f"/v1/donors/{donor}/availability", json={"availability": "available"})
            assert available.status_code == 200, available.text

        inbox = await client.get(f"/v1/donors/{donor}/requests")
        assert inbox.status_code == 200, inbox.text
        assert [item["request_id"] for item in inbox.json()] == [created["request_id"]]

        async with create_async_engine(pg_url).connect() as conn:
            count = await conn.scalar(
                text("SELECT count(*) FROM request_matches WHERE request_id = :rid AND donor_id = :did"),
                {"rid": created["request_id"], "did": donor},
            )
        assert count == 1, "availability changes must not duplicate a stored match"

    run_scenario(pg_url, scenario)


def test_startup_upgrade_adds_requester_location_source_to_existing_schema(pg_url, monkeypatch):
    """The Render startup path must upgrade pre-existing request tables, not only fresh DBs."""
    from app import db

    async def scenario():
        engine = create_async_engine(pg_url)
        async with engine.begin() as connection:
            await connection.execute(text("DROP SCHEMA public CASCADE"))
            await connection.execute(text("CREATE SCHEMA public"))
            await connection.run_sync(db_models.Base.metadata.create_all)

            # Recreate the schema shape of a database deployed before the new
            # location-source field existed.
            await connection.execute(
                text("ALTER TABLE emergency_requests DROP COLUMN requester_location_source")
            )

        monkeypatch.setattr(db, "engine", engine)
        await db.create_all_tables()

        async with engine.connect() as connection:
            column_default = await connection.scalar(
                text(
                    "SELECT column_default FROM information_schema.columns "
                    "WHERE table_schema = 'public' AND table_name = 'emergency_requests' "
                    "AND column_name = 'requester_location_source'"
                )
            )
            constraint_exists = await connection.scalar(
                text(
                    "SELECT EXISTS (SELECT 1 FROM pg_constraint "
                    "WHERE conname = 'ck_emergency_requests_requester_location_source' "
                    "AND conrelid = 'emergency_requests'::regclass)"
                )
            )

        assert column_default is not None
        assert "unknown" in column_default
        assert constraint_exists is True
        await engine.dispose()

    asyncio.run(scenario())




def test_admin_session_correlation_filter_matches_revocation_target(pg_url, monkeypatch):
    """A revocation correlation must return the revoked target session, not its actor."""

    async def scenario(client, current, run_sql):
        from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

        engine = create_async_engine(pg_url)
        async with engine.begin() as connection:
            # The admin audit columns are additive startup migrations and are
            # intentionally installed here to exercise the production query.
            await connection.execute(text(
                "ALTER TABLE audit_events "
                "ADD COLUMN IF NOT EXISTS session_id VARCHAR(128), "
                "ADD COLUMN IF NOT EXISTS timestamp TIMESTAMPTZ NOT NULL DEFAULT now(), "
                "ADD COLUMN IF NOT EXISTS target_type VARCHAR(64), "
                "ADD COLUMN IF NOT EXISTS target_id VARCHAR(128), "
                "ADD COLUMN IF NOT EXISTS correlation_id VARCHAR(80)"
            ))
            await connection.execute(text(
                "INSERT INTO lifelink_user_sessions "
                "(session_id, user_id, device_used, status) VALUES "
                "('admin-session-pg-test', 'admin-user', 'test', 'active'), "
                "('revoked-session-pg-test', 'target-user', 'test', 'revoked')"
            ))
            await connection.execute(text(
                "INSERT INTO audit_events "
                "(id, actor_id, action, metadata, created_at, session_id, timestamp, "
                "target_type, target_id, correlation_id) "
                "VALUES (:id, 'admin-user', 'admin.session.revoke', '{}'::json, now(), "
                "'admin-session-pg-test', now(), 'user_session', "
                "'revoked-session-pg-test', 'revoke-correlation-pg-test')"
            ), {"id": "audit-revoke-correlation-pg-test"})

        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)

        async def skip_list_audit(*args, **kwargs):
            return None

        monkeypatch.setattr(admin_api, "_write_audit", skip_list_audit)
        request = Request({
            "type": "http",
            "http_version": "1.1",
            "method": "GET",
            "scheme": "http",
            "path": "/v1/admin/sessions",
            "raw_path": b"/v1/admin/sessions",
            "query_string": b"correlation_id=revoke-correlation-pg-test",
            "headers": [],
            "client": ("127.0.0.1", 12345),
            "server": ("testserver", 80),
        })
        async with sessions() as db_session:
            response = await admin_api.admin_list_sessions(
                request=request,
                session=db_session,
                principal=Principal(
                    subject="admin-user",
                    email="admin@example.com",
                    session_id="admin-session-pg-test",
                ),
                limit=50,
                offset=0,
                correlation_id="revoke-correlation-pg-test",
                x_correlation_id="list-correlation-pg-test",
            )

        assert {item["session_id"] for item in response["items"]} == {
            "admin-session-pg-test",
            "revoked-session-pg-test",
        }
        assert response["items"][0]["last_correlation_id"] == (
            "revoke-correlation-pg-test"
        )
        await engine.dispose()

    run_scenario(pg_url, scenario)



def test_admin_security_alert_correlation_filter_matches_persisted_alert(pg_url, monkeypatch):
    """The alert filter must find the persisted alert by its stored correlation ID."""

    async def scenario(client, current, run_sql):
        from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

        engine = create_async_engine(pg_url)
        async with engine.begin() as connection:
            await connection.execute(text(
                "CREATE TABLE lifelink_security_alerts ("
                "id UUID PRIMARY KEY DEFAULT gen_random_uuid(), "
                "rule_id VARCHAR(64) NOT NULL, severity VARCHAR(16) NOT NULL, "
                "status VARCHAR(20) NOT NULL, user_id VARCHAR(128) NOT NULL, "
                "session_id VARCHAR(128), summary TEXT NOT NULL, "
                "evidence JSONB NOT NULL DEFAULT '{}'::jsonb, "
                "occurrences INTEGER NOT NULL DEFAULT 1, "
                "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
                "last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
                "acknowledged_at TIMESTAMPTZ, acknowledged_by VARCHAR(128), "
                "resolved_at TIMESTAMPTZ, resolved_by VARCHAR(128), "
                "correlation_id VARCHAR(80))"
            ))
            await connection.execute(text(
                "INSERT INTO lifelink_security_alerts "
                "(rule_id, severity, status, user_id, session_id, summary, evidence, correlation_id) "
                "VALUES ('AUTH-TEST', 'high', 'open', 'target-user', "
                "'target-session-pg-test', 'Test alert', '{}'::jsonb, "
                "'alert-correlation-pg-test')"
            ))

        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)

        async def skip_alert_audit(*args, **kwargs):
            return None

        async def skip_rbac_scan(*args, **kwargs):
            return None

        monkeypatch.setattr(admin_api, "_write_audit", skip_alert_audit)
        monkeypatch.setattr(admin_api, "_scan_rbac_discrepancies", skip_rbac_scan)
        request = Request({
            "type": "http",
            "http_version": "1.1",
            "method": "GET",
            "scheme": "http",
            "path": "/v1/admin/security/alerts",
            "raw_path": b"/v1/admin/security/alerts",
            "query_string": b"correlation_id=alert-correlation-pg-test",
            "headers": [],
            "client": ("127.0.0.1", 12345),
            "server": ("testserver", 80),
        })
        async with sessions() as db_session:
            response = await admin_api.admin_security_alerts(
                request=request,
                session=db_session,
                principal=Principal(
                    subject="admin-user",
                    email="admin@example.com",
                    session_id="admin-session-pg-test",
                ),
                limit=50,
                offset=0,
                alert_status=None,
                correlation_id="alert-correlation-pg-test",
                rule_id=None,
                severity=None,
                x_correlation_id="list-alerts-correlation-pg-test",
            )

        assert len(response["items"]) == 1
        assert response["items"][0]["rule_id"] == "AUTH-TEST"
        assert response["items"][0]["correlation_id"] == (
            "alert-correlation-pg-test"
        )

        # Exercise both nullable filter parameters together. This reproduces
        # the production request shape when the Admin Console opens the alerts
        # page without a status or correlation filter.
        async with sessions() as db_session:
            unfiltered = await admin_api.admin_security_alerts(
                request=request,
                session=db_session,
                principal=Principal(
                    subject="admin-user",
                    email="admin@example.com",
                    session_id="admin-session-pg-test",
                ),
                limit=50,
                offset=0,
                alert_status=None,
                correlation_id=None,
                rule_id=None,
                severity=None,
                x_correlation_id="list-alerts-unfiltered-pg-test",
            )

        assert len(unfiltered["items"]) == 1
        assert unfiltered["items"][0]["rule_id"] == "AUTH-TEST"
        await engine.dispose()

    run_scenario(pg_url, scenario)



def test_security_alert_upsert_refreshes_latest_correlation_id(pg_url, monkeypatch):
    """A repeated finding must expose the correlation ID of its latest occurrence."""

    async def scenario(client, current, run_sql):
        from sqlalchemy.ext.asyncio import async_sessionmaker, create_async_engine

        engine = create_async_engine(pg_url)
        async with engine.begin() as connection:
            await connection.execute(text(
                "ALTER TABLE audit_events ADD COLUMN IF NOT EXISTS timestamp TIMESTAMPTZ"
            ))
            await connection.execute(text(
                "CREATE TABLE lifelink_security_alerts ("
                "id UUID PRIMARY KEY DEFAULT gen_random_uuid(), "
                "rule_id VARCHAR(64) NOT NULL, severity VARCHAR(16) NOT NULL, "
                "status VARCHAR(20) NOT NULL, user_id VARCHAR(128) NOT NULL, "
                "session_id VARCHAR(128), summary TEXT NOT NULL, "
                "evidence JSONB NOT NULL DEFAULT '{}'::jsonb, "
                "occurrences INTEGER NOT NULL DEFAULT 1, "
                "created_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
                "last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(), "
                "acknowledged_at TIMESTAMPTZ, acknowledged_by VARCHAR(128), "
                "resolved_at TIMESTAMPTZ, resolved_by VARCHAR(128), "
                "correlation_id VARCHAR(80))"
            ))
            await connection.execute(text(
                "CREATE UNIQUE INDEX ux_test_security_alert_active "
                "ON lifelink_security_alerts (rule_id, user_id) "
                "WHERE status IN ('open', 'acknowledged', 'investigating')"
            ))
            await connection.execute(text(
                "INSERT INTO audit_events (id, actor_id, action, metadata, timestamp) "
                "VALUES ('alert-upsert-count-row', 'alert-user', "
                "'security.admin_access.denied', '{}'::json, now())"
            ))

        async def skip_audit(*args, **kwargs):
            return None

        monkeypatch.setattr(admin_api, "_write_audit", skip_audit)
        sessions = async_sessionmaker(engine, expire_on_commit=False, autoflush=False)
        principal = Principal(
            subject="alert-user",
            email="alert-user@example.com",
            session_id="alert-session-pg-test",
        )

        for correlation in ("alert-first-correlation", "alert-latest-correlation"):
            request = Request({
                "type": "http",
                "http_version": "1.1",
                "method": "GET",
                "scheme": "http",
                "path": "/v1/admin/test",
                "raw_path": b"/v1/admin/test",
                "query_string": b"",
                "headers": [(b"x-correlation-id", correlation.encode())],
                "client": ("127.0.0.1", 12345),
                "server": ("testserver", 80),
            })
            async with sessions() as db_session:
                await admin_api._record_denied_admin_attempt(
                    db_session,
                    principal,
                    request,
                    rule_id="IDS-TEST",
                    action="security.admin_access.denied",
                    severity="high",
                    threshold=1,
                    summary="Repeated test finding",
                )

        async with sessions() as db_session:
            result = await db_session.execute(text(
                "SELECT occurrences, correlation_id FROM lifelink_security_alerts "
                "WHERE rule_id = 'IDS-TEST' AND user_id = 'alert-user'"
            ))
            row = result.mappings().one()
            assert row["occurrences"] == 2
            assert row["correlation_id"] == "alert-latest-correlation"

        await engine.dispose()

    run_scenario(pg_url, scenario)


async def _prepare_three_role_migration_database(pg_url: str, *, legacy_assignment: bool):
    import asyncpg

    host = parse_qs(urlsplit(pg_url).query)["host"][0]
    connection = await asyncpg.connect(user="postgres", database="postgres", host=host)
    await connection.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;")
    await connection.execute("""
        CREATE TABLE public.lifelink_roles (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            role_key VARCHAR(64) NOT NULL UNIQUE,
            display_name VARCHAR(100) NOT NULL,
            description VARCHAR(500) NOT NULL DEFAULT '',
            is_system BOOLEAN NOT NULL DEFAULT TRUE
        );
        CREATE TABLE public.lifelink_permissions (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            permission_key VARCHAR(100) NOT NULL UNIQUE
        );
        CREATE TABLE public.lifelink_user_roles (
            user_id UUID NOT NULL,
            role_id UUID NOT NULL REFERENCES public.lifelink_roles(id) ON DELETE RESTRICT,
            PRIMARY KEY (user_id, role_id)
        );
        CREATE TABLE public.lifelink_role_permissions (
            role_id UUID NOT NULL REFERENCES public.lifelink_roles(id) ON DELETE CASCADE,
            permission_id UUID NOT NULL REFERENCES public.lifelink_permissions(id) ON DELETE CASCADE,
            PRIMARY KEY (role_id, permission_id)
        );
    """)
    await connection.execute("""
        INSERT INTO public.lifelink_roles (role_key, display_name, description) VALUES
            ('requester', 'Requester', 'Requester role'),
            ('donor', 'Donor', 'Donor role'),
            ('super_admin', 'Super Administrator', 'Legacy administrator role'),
            ('security_admin', 'Security Administrator', 'Legacy administrator role'),
            ('operations_admin', 'Operations Administrator', 'Legacy administrator role'),
            ('user_admin', 'User Administrator', 'Legacy administrator role'),
            ('auditor', 'Auditor', 'Legacy administrator role');
        INSERT INTO public.lifelink_permissions (permission_key) VALUES
            ('dashboard.read'), ('users.read'), ('users.update'), ('users.suspend'),
            ('requests.read'), ('operations.read'), ('reports.read'), ('roles.read'),
            ('audit.read'), ('security.alerts.read'), ('security.alerts.manage'),
            ('security.sessions.read'), ('security.sessions.revoke');
        INSERT INTO public.lifelink_role_permissions (role_id, permission_id)
        SELECT r.id, p.id
        FROM public.lifelink_roles r
        JOIN public.lifelink_permissions p ON p.permission_key = ANY(
            CASE r.role_key
                WHEN 'operations_admin' THEN ARRAY['dashboard.read','users.read','requests.read','operations.read','reports.read']::varchar[]
                WHEN 'user_admin' THEN ARRAY['dashboard.read','users.read','users.update','users.suspend','roles.read']::varchar[]
                WHEN 'security_admin' THEN ARRAY['dashboard.read','audit.read','security.alerts.read','security.alerts.manage','security.sessions.read','security.sessions.revoke']::varchar[]
                WHEN 'auditor' THEN ARRAY['dashboard.read','audit.read','reports.read']::varchar[]
                ELSE ARRAY[]::varchar[]
            END
        );
    """)
    await connection.execute("""
        INSERT INTO public.lifelink_role_permissions (role_id, permission_id)
        SELECT r.id, p.id
        FROM public.lifelink_roles r
        JOIN public.lifelink_permissions p ON p.permission_key = 'security.alerts.read'
        WHERE r.role_key IN ('requester', 'donor');
    """)
    if legacy_assignment:
        await connection.execute("""
            INSERT INTO public.lifelink_user_roles (user_id, role_id)
            SELECT '00000000-0000-0000-0000-000000000001', id
            FROM public.lifelink_roles WHERE role_key = 'auditor';
        """)
    return connection


def test_three_product_role_migration_reconciles_real_postgres_registry(pg_url: str):
    import asyncio

    async def check():
        connection = await _prepare_three_role_migration_database(pg_url, legacy_assignment=False)
        try:
            migration = (ROOT / "sql" / "024_three_product_roles.sql").read_text(encoding="utf-8")
            await connection.execute(migration)
            # Reapplying the guarded normalization against its populated result
            # must remain safe and preserve the exact three-role registry.
            await connection.execute(migration)
            roles = await connection.fetch("SELECT role_key FROM public.lifelink_roles ORDER BY role_key")
            grants = await connection.fetch("""
                SELECT p.permission_key
                FROM public.lifelink_role_permissions rp
                JOIN public.lifelink_roles r ON r.id = rp.role_id
                JOIN public.lifelink_permissions p ON p.id = rp.permission_id
                WHERE r.role_key = 'admin'
                ORDER BY p.permission_key
            """)
            non_admin_grants = await connection.fetch("""
                SELECT r.role_key, count(rp.permission_id) AS count
                FROM public.lifelink_roles r
                LEFT JOIN public.lifelink_role_permissions rp ON rp.role_id = r.id
                WHERE r.role_key IN ('requester', 'donor')
                GROUP BY r.role_key
            """)
            assert [row["role_key"] for row in roles] == ["admin", "donor", "requester"]
            assert len(grants) == 13
            assert {row["role_key"]: row["count"] for row in non_admin_grants} == {"requester": 0, "donor": 0}
            assert {row["permission_key"] for row in grants} == {
                "dashboard.read", "users.read", "users.update", "users.suspend",
                "requests.read", "operations.read", "reports.read", "roles.read",
                "audit.read", "security.alerts.read", "security.alerts.manage",
                "security.sessions.read", "security.sessions.revoke",
            }
        finally:
            await connection.close()

    asyncio.run(check())


def test_three_product_role_migration_refuses_legacy_assignments(pg_url: str):
    import asyncio

    import asyncpg

    async def check():
        connection = await _prepare_three_role_migration_database(pg_url, legacy_assignment=True)
        try:
            migration = (ROOT / "sql" / "024_three_product_roles.sql").read_text(encoding="utf-8")
            with pytest.raises(asyncpg.PostgresError, match="legacy role assignments require reviewed mapping"):
                await connection.execute(migration)
            await connection.execute("ROLLBACK")
            roles = await connection.fetch("SELECT role_key FROM public.lifelink_roles ORDER BY role_key")
            assert "auditor" in {row["role_key"] for row in roles}
            assignments = await connection.fetch("SELECT count(*) AS count FROM public.lifelink_user_roles")
            assert assignments[0]["count"] == 1
        finally:
            await connection.close()

    asyncio.run(check())


def test_admin_web_push_migration_is_backend_only_and_queues_security_events():
    migration = (ROOT / "sql" / "025_admin_web_push_delivery.sql").read_text(encoding="utf-8")
    assert "CREATE TABLE IF NOT EXISTS lifelink_admin_push_subscriptions" in migration
    assert "CREATE TABLE IF NOT EXISTS lifelink_admin_notification_deliveries" in migration
    assert "ENABLE ROW LEVEL SECURITY" in migration
    assert "REVOKE ALL ON TABLE lifelink_admin_push_subscriptions FROM PUBLIC" in migration
    assert "REVOKE ALL ON TABLE lifelink_admin_notification_deliveries FROM PUBLIC" in migration
    assert "REVOKE ALL ON TABLE lifelink_admin_push_subscriptions FROM authenticated" in migration
    assert "REVOKE ALL ON TABLE lifelink_admin_notification_deliveries FROM authenticated" in migration
    assert "trg_lifelink_alert_admin_push" in migration
    assert "trg_lifelink_role_finding_admin_push" in migration
    assert "SECURITY DEFINER" in migration
    assert "SET search_path = public, pg_temp" in migration
    assert "REVOKE ALL ON FUNCTION lifelink_enqueue_admin_push_delivery() FROM PUBLIC" in migration
    assert "ON CONFLICT (source_type, source_id, subscription_id) DO NOTHING" in migration
    assert "A new security event requires review in the Admin Console." in migration


def test_admin_web_push_migration_creates_transactional_outbox_triggers(pg_url: str):
    import asyncio

    import asyncpg

    async def check():
        host = parse_qs(urlsplit(pg_url).query)["host"][0]
        connection = await asyncpg.connect(user="postgres", database="postgres", host=host)
        try:
            await connection.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;")
            await connection.execute("""
                CREATE TABLE public.lifelink_security_alerts (
                    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                    rule_id VARCHAR(64) NOT NULL,
                    severity VARCHAR(16) NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                );
                CREATE TABLE public.lifelink_role_security_findings (
                    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
                    rule_id VARCHAR(64) NOT NULL,
                    severity VARCHAR(16) NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                );
            """)
            migration = (ROOT / "sql" / "025_admin_web_push_delivery.sql").read_text(encoding="utf-8")
            await connection.execute(migration)
            await connection.execute(migration)

            subscription_id = await connection.fetchval("""
                INSERT INTO public.lifelink_admin_push_subscriptions
                    (user_id, endpoint_hash, encrypted_subscription)
                VALUES ('admin-1', repeat('a', 64), 'encrypted-test-payload')
                RETURNING id
            """)
            alert_id = await connection.fetchval("""
                INSERT INTO public.lifelink_security_alerts (rule_id, severity)
                VALUES ('IDS-TEST', 'high') RETURNING id
            """)
            finding_id = await connection.fetchval("""
                INSERT INTO public.lifelink_role_security_findings (rule_id, severity)
                VALUES ('RBAC-TEST', 'medium') RETURNING id
            """)

            rows = await connection.fetch("""
                SELECT source_type, source_id, subscription_id, status, payload->>'body' AS body
                FROM public.lifelink_admin_notification_deliveries
                ORDER BY source_type
            """)
            assert len(rows) == 2
            assert {(row["source_type"], row["source_id"]) for row in rows} == {
                ("security_alert", str(alert_id)),
                ("role_policy", str(finding_id)),
            }
            assert all(row["subscription_id"] == subscription_id for row in rows)
            assert all(row["status"] == "queued" for row in rows)
            assert all(
                row["body"] == "A new security event requires review in the Admin Console."
                for row in rows
            )
            rls = await connection.fetch("""
                SELECT relname, relrowsecurity
                FROM pg_class
                WHERE relname IN (
                    'lifelink_admin_push_subscriptions',
                    'lifelink_admin_notification_deliveries'
                )
                ORDER BY relname
            """)
            assert len(rls) == 2
            assert all(row["relrowsecurity"] for row in rls)
            policies = await connection.fetchval("""
                SELECT count(*) FROM pg_policies
                WHERE tablename IN (
                    'lifelink_admin_push_subscriptions',
                    'lifelink_admin_notification_deliveries'
                )
            """)
            assert policies == 0
            function = await connection.fetchrow("""
                SELECT prosecdef, proconfig
                FROM pg_proc
                WHERE proname = 'lifelink_enqueue_admin_push_delivery'
            """)
            assert function["prosecdef"] is True
            assert "search_path=public, pg_temp" in function["proconfig"]
        finally:
            await connection.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;")
            await connection.close()

    asyncio.run(check())


def test_expired_request_can_be_reposted_without_rewriting_terminal_history(pg_url):
    async def scenario(client, current, run_sql):
        requester = new_user("requester")
        created = await submit_request(client, current, requester)
        old_id = created["request_id"]
        await run_sql(
            "UPDATE emergency_requests SET status = 'expired', "
            "response_deadline = now() - interval '1 minute' "
            f"WHERE id = '{old_id}'"
        )
        current["id"] = requester
        reposted = await client.post(
            f"/v1/emergency-requests/{old_id}/repost",
            json={"response_deadline": (datetime.now(UTC) + timedelta(hours=2)).isoformat()},
        )
        assert reposted.status_code == 201, reposted.text
        new_id = reposted.json()["request_id"]
        assert new_id != old_id
        assert await run_sql(
            "SELECT status FROM emergency_requests WHERE id = '" + old_id + "'"
        ) == [("expired",)]
        assert await run_sql(
            "SELECT status FROM emergency_requests WHERE id = '" + new_id + "'"
        ) == [("awaiting_responses",)]
        history = await client.get("/v1/emergency-requests")
        history_ids = {item["request_id"] for item in history.json()}
        assert {old_id, new_id}.issubset(history_ids)

    run_scenario(pg_url, scenario)


def test_requester_opening_chat_commits_contact_and_audit_together(pg_url, monkeypatch):
    from app import main_postgres

    async def ignore_push(*_args, **_kwargs):
        return None

    monkeypatch.setattr(main_postgres, "send_push_safely", ignore_push)

    async def scenario(client, current, run_sql):
        donor, requester = new_user("donor"), new_user("requester")
        await setup_donor(client, current, donor)
        created = await submit_request(client, current, requester)
        current["id"] = requester
        opened = await client.post(
            f"/v1/emergency-requests/{created['request_id']}/donors/{donor}/conversation"
        )
        assert opened.status_code == 200, opened.text
        assert opened.json()["request_id"] == created["request_id"]
        contact_rows = await run_sql(
            "SELECT status FROM donor_contact_requests "
            f"WHERE request_id = '{created['request_id']}' AND donor_id = '{donor}'"
        )
        assert contact_rows == [("pending",)]
        audit_rows = await run_sql(
            "SELECT action, actor_id, metadata->>'donor_count' FROM audit_events "
            f"WHERE request_id = '{created['request_id']}' AND action = 'contact_requested'"
        )
        assert audit_rows == [("contact_requested", requester, "1")]

    run_scenario(pg_url, scenario)


def test_audit_event_contract_migration_backfills_and_protects_existing_rows(pg_url: str):
    import asyncio

    import asyncpg

    async def check():
        host = parse_qs(urlsplit(pg_url).query)["host"][0]
        connection = await asyncpg.connect(user="postgres", database="postgres", host=host)
        try:
            await connection.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;")
            await connection.execute("""
                DO $roles$
                BEGIN
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
                        CREATE ROLE anon;
                    END IF;
                    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
                        CREATE ROLE authenticated;
                    END IF;
                END;
                $roles$;
                CREATE TABLE public.audit_events (
                    id VARCHAR(128) PRIMARY KEY,
                    actor_id VARCHAR(128) NOT NULL,
                    action VARCHAR(64) NOT NULL,
                    request_id VARCHAR(128),
                    donor_id VARCHAR(128),
                    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
                );
            """)
            await connection.execute("""
                INSERT INTO public.audit_events
                    (id, actor_id, action, request_id, metadata, created_at)
                VALUES
                    ('old-1', 'user-1', 'request_cancelled', 'req-1',
                     '{"session_id":"session-1","correlation_id":"corr-1"}'::jsonb,
                     '2026-11-01T10:00:00Z'),
                    ('old-2', 'user-2', 'session_revoked', NULL, '{}'::jsonb,
                     '2026-11-02T10:00:00Z'),
                    ('old-3', 'user-3', 'conversation_messages_viewed', NULL, '{}'::jsonb,
                     '2026-11-03T10:00:00Z'),
                    ('old-4', 'user-4', 'role_assigned', NULL, '{}'::jsonb,
                     '2026-11-04T10:00:00Z'),
                    ('old-5', 'user-5', 'conversation_saved_messages_viewed', NULL, '{}'::jsonb,
                     '2026-11-05T10:00:00Z'),
                    ('old-6', 'user-6', 'message_saved', NULL, '{}'::jsonb,
                     '2026-11-06T10:00:00Z'),
                    ('old-7', 'user-7', 'security.mfa.factor_enrollment_verified', NULL, '{}'::jsonb,
                     '2026-11-07T10:00:00Z');
            """)
            migration = (ROOT / "sql" / "026_audit_event_contract.sql").read_text(encoding="utf-8")
            await connection.execute(migration)
            await connection.execute(migration)

            rows = await connection.fetch("""
                SELECT id, log_id, actions, description, session_id, ip_address,
                       "timestamp", created_at, device_used, outcome, target_type, target_id, correlation_id
                FROM public.audit_events
                ORDER BY id
            """)
            by_id = {row["id"]: row for row in rows}
            assert by_id["old-1"]["actions"] == "EDIT"
            assert by_id["old-1"]["description"] == "request cancelled"
            assert by_id["old-1"]["session_id"] == "session-1"
            assert by_id["old-1"]["ip_address"] is None
            assert by_id["old-1"]["device_used"] == "unknown"
            assert by_id["old-1"]["target_type"] == "request"
            assert by_id["old-1"]["target_id"] == "req-1"
            assert by_id["old-1"]["correlation_id"] == "corr-1"
            assert by_id["old-2"]["actions"] == "DELETE"
            assert by_id["old-3"]["actions"] == "OTHER"
            assert by_id["old-4"]["actions"] == "ADD"
            assert by_id["old-5"]["actions"] == "OTHER"
            assert by_id["old-6"]["actions"] == "ADD"
            assert by_id["old-7"]["actions"] == "ADD"
            assert all(row["log_id"] is not None for row in rows)
            assert len({row["log_id"] for row in rows}) == len(rows)
            assert all(row["timestamp"] == row["created_at"] for row in rows)

            rls_enabled = await connection.fetchval("""
                SELECT relrowsecurity FROM pg_class
                WHERE oid = 'public.audit_events'::regclass
            """)
            assert rls_enabled is True
            policies = await connection.fetchval("""
                SELECT count(*) FROM pg_policies WHERE tablename = 'audit_events'
            """)
            assert policies == 0
            assert await connection.fetchval(
                "SELECT has_table_privilege('anon', 'public.audit_events', 'SELECT')"
            ) is False
            assert await connection.fetchval(
                "SELECT has_table_privilege('authenticated', 'public.audit_events', 'SELECT')"
            ) is False

            inserted_id = await connection.fetchval("""
                INSERT INTO public.audit_events (id, actor_id, action)
                VALUES ('new-1', 'user-5', 'request_created')
                RETURNING log_id
            """)
            assert inserted_id is not None
            defaults = await connection.fetchrow("""
                SELECT actions, description, device_used, outcome, "timestamp"
                FROM public.audit_events WHERE id = 'new-1'
            """)
            assert defaults["actions"] == "ADD"
            assert defaults["description"] == "request created"
            assert defaults["device_used"] == "unknown"
            assert defaults["outcome"] == "success"
            assert defaults["timestamp"] is not None
            await connection.execute("""
                INSERT INTO public.audit_events (id, actor_id, action)
                VALUES
                    ('new-2', 'user-6', 'conversation_saved_messages_viewed'),
                    ('new-3', 'user-7', 'message_saved'),
                    ('new-4', 'user-8', 'security.mfa.factor_enrollment_verified')
            """)
            trigger_actions = await connection.fetch(
                "SELECT id, actions FROM public.audit_events WHERE id IN ('new-2', 'new-3', 'new-4')"
            )
            assert {row["id"]: row["actions"] for row in trigger_actions} == {
                "new-2": "OTHER",
                "new-3": "ADD",
                "new-4": "ADD",
            }
            await connection.execute("""
                INSERT INTO public.audit_events (id, actor_id, action, outcome)
                VALUES ('new-error', 'system', 'error.api', 'error')
            """)
            assert await connection.fetchval(
                "SELECT outcome FROM public.audit_events WHERE id = 'new-error'"
            ) == "error"
        finally:
            await connection.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public;")
            await connection.close()

    asyncio.run(check())
