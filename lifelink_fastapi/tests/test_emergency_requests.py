from datetime import UTC, datetime, timedelta

from fastapi.testclient import TestClient

from app.main import app, request_store
from app.security import Principal

client = TestClient(app)


def make_payload(**overrides):
    payload = {
        "requester_id": "coordinator-1",
        "blood_type": "O-",
        "units": 2,
        "urgency": "critical",
        "response_deadline": (datetime.now(UTC) + timedelta(minutes=90)).isoformat(),
        "location": {
            "facility_id": "facility-1",
            "facility_name": "St. Luke’s Medical Center",
            "area": "Quezon City",
            "latitude": 14.6466,
            "longitude": 121.0437,
            "verified": True,
        },
        "contact_method": "in_app",
        "note": "Two units needed for the verified blood bank request.",
        "genuine_request_confirmed": True,
        "sharing_consent_confirmed": True,
        "idempotency_key": "idempotency-key-0001",
    }
    payload.update(overrides)
    return payload


def test_critical_repost_deadline_is_clamped_to_two_hours():
    from app.main_postgres import _repost_deadline_for_urgency

    now = datetime(2026, 12, 1, 10, 0, tzinfo=UTC)
    assert _repost_deadline_for_urgency(
        "critical",
        now + timedelta(hours=5),
        now,
    ) == now + timedelta(hours=2)
    assert _repost_deadline_for_urgency(
        "critical",
        now - timedelta(minutes=5),
        now,
    ) == now + timedelta(hours=2)


def test_non_critical_repost_keeps_the_requested_deadline():
    from app.main_postgres import _repost_deadline_for_urgency

    now = datetime(2026, 12, 1, 10, 0, tzinfo=UTC)
    requested = now + timedelta(hours=12)
    assert _repost_deadline_for_urgency("urgent", requested, now) == requested


def test_health():
    response = client.get("/health")
    assert response.status_code == 200
    assert response.json()["status"] == "ok"


def test_request_returns_eligible_ranked_matches():
    response = client.post(
        "/v1/emergency-requests",
        json=make_payload(),
        headers={"Idempotency-Key": "idempotency-key-0001"},
    )
    assert response.status_code == 201
    body = response.json()
    assert body["status"] == "awaiting_responses"
    assert body["matching_version"] == "v1-explainable-weighted"
    assert body["notifications_created"] == 0
    assert all(match["explanation"]["eligible"] for match in body["matches"])
    assert all("Blood type" in match["explanation"]["factors"][0] for match in body["matches"])
    assert body["matches"] == sorted(
        body["matches"],
        key=lambda match: (-match["score"], match["estimated_travel_minutes"], match["distance_km"]),
    )


def test_idempotency_returns_same_request():
    payload = make_payload(idempotency_key="idempotency-key-0002")
    first = client.post("/v1/emergency-requests", json=payload)
    second = client.post("/v1/emergency-requests", json=payload)

    assert first.status_code == 201
    assert second.status_code == 201
    assert first.json()["request_id"] == second.json()["request_id"]
    assert first.json()["notifications_created"] == 0
    assert second.json()["notifications_created"] == 0


def test_request_history_returns_owned_summary_without_coordinates():
    payload = make_payload(idempotency_key="idempotency-key-history-01")
    created = client.post("/v1/emergency-requests", json=payload).json()
    response = client.get("/v1/emergency-requests")
    assert response.status_code == 200
    item = next(entry for entry in response.json() if entry["request_id"] == created["request_id"])
    assert item["blood_type"] == "O-"
    assert item["status"] == "awaiting_responses"
    assert item["notifications_created"] == 0
    assert "latitude" not in item
    assert "longitude" not in item


def test_request_status_restores_safe_donor_matches():
    payload = make_payload(idempotency_key="idempotency-key-status-matches")
    created = client.post("/v1/emergency-requests", json=payload).json()
    response = client.get(f"/v1/emergency-requests/{created['request_id']}")
    assert response.status_code == 200
    body = response.json()
    assert [match["donor_id"] for match in body["matches"]] == [match["donor_id"] for match in created["matches"]]
    assert all("latitude" not in match and "longitude" not in match for match in body["matches"])


def test_request_location_source_accepts_known_categories_and_rejects_unknown_values():
    supported = (
        "fused", "gps", "network", "passive", "unknown",
        "manual_pin", "manual_coordinates", "facility",
    )
    for index, source in enumerate(supported):
        payload = make_payload(idempotency_key=f"request-location-source-{index:02}")
        payload["location"]["source"] = source
        response = client.post("/v1/emergency-requests", json=payload)
        assert response.status_code == 201, (source, response.text)

    invalid = make_payload(idempotency_key="request-location-source-invalid")
    invalid["location"]["source"] = "wifi"
    response = client.post("/v1/emergency-requests", json=invalid)
    assert response.status_code == 422


def test_mismatched_idempotency_header_is_rejected():
    response = client.post(
        "/v1/emergency-requests",
        json=make_payload(idempotency_key="idempotency-key-0003"),
        headers={"Idempotency-Key": "different-key-0000"},
    )
    assert response.status_code == 400
    assert "must match" in response.json()["detail"]


def test_unknown_blood_type_uses_manual_fallback():
    response = client.post(
        "/v1/emergency-requests",
        json=make_payload(blood_type="UNKNOWN", idempotency_key="idempotency-key-0004"),
    )
    assert response.status_code == 201
    assert response.json()["status"] == "manual_broadcast"
    assert "blood type" in response.json()["reason"].lower()


def test_gps_request_does_not_require_verified_facility():
    payload = make_payload(idempotency_key="idempotency-key-0005")
    payload["location"]["verified"] = False
    response = client.post("/v1/emergency-requests", json=payload)
    assert response.status_code == 201


def test_missing_consent_is_rejected():
    response = client.post(
        "/v1/emergency-requests",
        json=make_payload(
            sharing_consent_confirmed=False,
            idempotency_key="idempotency-key-0006",
        ),
    )
    assert response.status_code == 422
    assert "consent" in response.json()["detail"].lower()


def test_manual_broadcast_updates_request_status():
    payload = make_payload(idempotency_key="idempotency-key-0007")
    created = client.post("/v1/emergency-requests", json=payload).json()
    response = client.post(f"/v1/emergency-requests/{created['request_id']}/manual-broadcast")
    assert response.status_code == 200
    assert response.json()["status"] == "manual_broadcast"


def test_contact_endpoint_contacts_only_selected_eligible_donors():
    payload = make_payload(idempotency_key="idempotency-key-0008")
    created = client.post("/v1/emergency-requests", json=payload).json()
    eligible_id = created["matches"][0]["donor_id"]
    response = client.post(
        f"/v1/emergency-requests/{created['request_id']}/contact",
        json={"donor_ids": [eligible_id]},
    )
    assert response.status_code == 200
    assert response.json()["status"] == "contact_requested"
    assert response.json()["donor_ids"] == [eligible_id]


def test_contact_endpoint_rejects_donor_not_in_matches():
    payload = make_payload(idempotency_key="idempotency-key-0009")
    created = client.post("/v1/emergency-requests", json=payload).json()
    response = client.post(
        f"/v1/emergency-requests/{created['request_id']}/contact",
        json={"donor_ids": ["donor-not-matched"]},
    )
    assert response.status_code == 400
    assert "not eligible" in response.json()["detail"]


def test_authenticated_contact_requires_request_ownership(monkeypatch):
    monkeypatch.setenv("LIFELINK_AUTH_REQUIRED", "true")
    monkeypatch.setattr("app.security._verify_supabase_token", lambda token: Principal(subject=token))
    payload = make_payload(idempotency_key="idempotency-key-0010")
    created = client.post(
        "/v1/emergency-requests",
        json=payload,
        headers={"Authorization": "Bearer coordinator-1"},
    ).json()
    eligible_id = created["matches"][0]["donor_id"]
    response = client.post(
        f"/v1/emergency-requests/{created['request_id']}/contact",
        json={"donor_ids": [eligible_id]},
        headers={"Authorization": "Bearer coordinator-other"},
    )
    assert response.status_code == 403


def teardown_function():
    request_store.records.clear()
    request_store.by_idempotency.clear()
