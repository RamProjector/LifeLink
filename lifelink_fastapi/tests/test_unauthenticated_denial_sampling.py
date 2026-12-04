from __future__ import annotations

import asyncio
import time

from starlette.requests import Request
from starlette.responses import Response


def _request(path: str = "/v1/example") -> Request:
    return Request({
        "type": "http",
        "http_version": "1.1",
        "method": "GET",
        "scheme": "https",
        "path": path,
        "raw_path": path.encode(),
        "query_string": b"",
        "root_path": "",
        "headers": [],
        "client": ("203.0.113.10", 12345),
        "server": ("lifelink.example", 443),
    })


def test_unauthenticated_denial_counter_is_bounded_and_expires(monkeypatch):
    from app import main_postgres

    main_postgres._UNAUTH_DENIAL_WINDOWS.clear()
    monkeypatch.setenv("LIFELINK_IDS_11_THRESHOLD", "3")
    monkeypatch.setenv("LIFELINK_IDS_11_WINDOW_MINUTES", "1")

    assert main_postgres._record_unauthenticated_denial("203.0.113.10")[0] == 1
    assert main_postgres._record_unauthenticated_denial("203.0.113.10")[0] == 2
    assert main_postgres._record_unauthenticated_denial("203.0.113.10")[0] == 3
    assert main_postgres._record_unauthenticated_denial("203.0.113.10")[0] == 4
    assert len(main_postgres._UNAUTH_DENIAL_WINDOWS) == 1
    assert len(next(iter(main_postgres._UNAUTH_DENIAL_WINDOWS.values()))) == 4

    peer_key = next(iter(main_postgres._UNAUTH_DENIAL_WINDOWS))
    expired_at = time.monotonic() - 120
    main_postgres._UNAUTH_DENIAL_WINDOWS[peer_key] = type(main_postgres._UNAUTH_DENIAL_WINDOWS[peer_key])(
        [expired_at] * 4
    )
    assert main_postgres._record_unauthenticated_denial("203.0.113.10")[0] == 1


def test_unauthenticated_denial_audit_is_deferred_to_response_background(monkeypatch):
    from app import main_postgres

    main_postgres._UNAUTH_DENIAL_WINDOWS.clear()
    monkeypatch.setenv("LIFELINK_IDS_11_THRESHOLD", "20")
    recorded = []

    async def record(*args, **kwargs):
        recorded.append((args, kwargs))

    monkeypatch.setattr(main_postgres, "_record_api_error", record)

    async def call_next(_request):
        return Response(status_code=401)

    async def scenario():
        response = await main_postgres.audit_admin_denials(_request(), call_next)
        assert response.status_code == 401
        assert recorded == []
        assert response.background is not None
        await response.background()
        assert len(recorded) == 1
        assert recorded[0][1]["outcome"] == "denied"
        assert recorded[0][1]["unauthenticated_attempts"] == 1
        assert recorded[0][1]["write_event"] is True

    asyncio.run(scenario())
