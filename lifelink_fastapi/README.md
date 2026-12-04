# LifeLink FastAPI Matching Service

This package implements the emergency blood-request endpoint and explainable donor matching flow.

## Does it cost money?

No. Running the API on your own computer for development and testing is free. The demo mode uses in-memory storage and needs only Python packages. The PostgreSQL mode is also free when PostgreSQL runs locally. Costs may begin only when you deploy the service to a hosted server, use a managed database, send production push notifications, or connect paid mapping/routing and authentication services.

The easiest hosted free option for this project is **Supabase Free**: it provides managed PostgreSQL and supports the PostGIS extension needed by the schema. Supabase currently lists two free projects, 500 MB database size per project, and 5 GB monthly egress. Free projects can pause when inactive, so this is appropriate for an MVP and testing rather than guaranteed production uptime. See the [Supabase Free Plan](https://supabase.com/docs/guides/platform/billing-on-supabase) and [Supabase PostGIS guide](https://supabase.com/docs/guides/database/extensions/postgis).

## Fastest free demo

Use this mode to test the API without PostgreSQL:

```bash
cd lifelink_fastapi
python3 -m venv .venv
source .venv/bin/activate              # Windows: .venv\\Scripts\\activate
pip install -r requirements.txt
uvicorn app.main:app --reload --port 8000
```

Then open `http://localhost:8000/docs`. This mode is suitable for local development and automated tests; data is reset whenever the server stops.

## Run locally with PostgreSQL

The database layer uses PostgreSQL with async SQLAlchemy 2.0 and recommends PostGIS for distance queries.

```bash
cd lifelink_fastapi
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
export LIFELINK_DATABASE_URL='postgresql+asyncpg://lifelink:lifelink@localhost:5432/lifelink'
# Local-only Supabase Auth compatibility stub. Supabase-hosted databases already
# provide auth.users; never run this bootstrap against a hosted project.
psql "postgresql://lifelink:lifelink@localhost:5432/lifelink" -v ON_ERROR_STOP=1 <<'SQL'
CREATE SCHEMA IF NOT EXISTS auth;
CREATE TABLE IF NOT EXISTS auth.users (
    id uuid PRIMARY KEY,
    email varchar(255),
    created_at timestamptz NOT NULL DEFAULT now(),
    deleted_at timestamptz,
    banned_until timestamptz,
    email_confirmed_at timestamptz,
    is_anonymous boolean NOT NULL DEFAULT false
);
SQL
for migration in sql/*.sql; do
  psql "postgresql://lifelink:lifelink@localhost:5432/lifelink" \
    -v ON_ERROR_STOP=1 -f "$migration" || exit 1
done
uvicorn app.main_postgres:app --reload --port 8000
```

Open the API documentation at `http://localhost:8000/docs`.

For private PostgreSQL backup creation and the required disposable restore-rehearsal
procedure, see [Database Backup and Restore](../docs/DATABASE_BACKUP_AND_RESTORE.md).

## Free cloud database with Supabase

1. Create a project at [supabase.com](https://supabase.com/) and choose the Free plan.
2. In **Database → Extensions**, enable `postgis`. Supabase may place it in the `extensions` schema; the LifeLink migration includes that schema in its search path.
3. Copy the project’s PostgreSQL connection string from **Connect → ORMs / Connection string**. Prefer the session or transaction pooler string if the provider recommends it for serverless hosting.
4. From a machine with `psql` installed, create the LifeLink tables:

```bash
cd lifelink_fastapi
for migration in sql/*.sql; do
  psql "postgresql://USER:PASSWORD@HOST:5432/postgres?sslmode=require" \
    -v ON_ERROR_STOP=1 -f "$migration" || exit 1
done
```

Run this loop only for a new, empty LifeLink database. It applies the versioned
schema changes in filename order; do not rerun the initial SQL files against a
database whose migrations have already been applied.

5. Configure and start the PostgreSQL-backed API without committing the password:

```bash
export LIFELINK_DATABASE_URL='postgresql://USER:PASSWORD@HOST:5432/postgres?sslmode=require'
export LIFELINK_AUTH_REQUIRED='true'
uvicorn app.main_postgres:app --host 0.0.0.0 --port 8000
```

The application converts `sslmode=require` to the `ssl=require` parameter expected by `asyncpg`. Use `.env.example` as a template, but keep the real `.env` file out of Git.

Nearby hospital and clinic discovery is available through `GET /v1/health-facilities/nearby`. It queries OpenStreetMap through Overpass with a maximum 25 km radius, a maximum 50 results, a short-lived server cache, and a descriptive `User-Agent`. Set `LIFELINK_OVERPASS_URL` to a compliant provider or an organization-managed Overpass instance. Results are discovery aids, not clinical verification; the app must still direct users to licensed facilities and verify details independently.

The database is cloud-hosted, but the FastAPI server still needs a reachable host. For a completely free development setup, run FastAPI on your own computer and connect it to Supabase. To make the API publicly reachable, deploy FastAPI to a hosting provider with a free tier or run it on your own server; availability and free-tier limits vary.

**Important:** Supabase is the database provider, not the complete API hosting solution. The Android app needs the public URL of the FastAPI server, not the Supabase URL.

## Optional free public API hosting with Render

The repository includes `Dockerfile` and `render.yaml` for deploying the PostgreSQL-backed API to Render Free. Create a Render Web Service from the repository, choose the Free instance type, and set these environment variables in the Render dashboard:

```text
LIFELINK_DATABASE_URL=postgresql://USER:PASSWORD@HOST:5432/postgres?sslmode=require
LIFELINK_AUTH_REQUIRED=true
LIFELINK_DONOR_LOCATION_MAX_AGE_MINUTES=1440
DB_POOL_SIZE=3
DB_MAX_OVERFLOW=5
```

`LIFELINK_DONOR_LOCATION_MAX_AGE_MINUTES` defaults to `1440` (24 hours). An available donor whose availability/location snapshot is older than this cutoff is excluded from new matching rather than merely receiving a lower freshness score. Donors can become eligible again by refreshing availability from the app.

Render Free services sleep after 15 minutes without inbound traffic and take about a minute to wake. They also have monthly free instance-hour and bandwidth limits, so this is suitable for an MVP or testing, not guaranteed production availability. See the [official Render free-service limits](https://render.com/docs/free).

The free public architecture is:

```text
Android app → Render Free FastAPI → Supabase Free PostgreSQL
```

Outbound Android push notifications are enabled by setting `FIREBASE_SERVICE_ACCOUNT_JSON` in the Render dashboard to the complete JSON service-account key for the Firebase project used by the Android app. The API registers Android tokens at `PUT /v1/push-token` and sends notifications for requester contact selections, donor responses, exact-location sharing, conversation messages, and explicit contact sharing. Per-recipient FCM delivery outcomes for these event types are persisted in the backend-only ledger introduced by migration `033_push_delivery_outcomes.sql`; token values and notification content are never stored in that ledger. Submitting a request does **not** broadcast it: matches are computed and stored for the requester to review, and donors are notified only when the requester contacts selected donors. Delivery is skipped safely when the secret is absent, so local development remains usable.

### Optional background push for the web-only Admin Console

The Admin Console supports standards-based Web Push through a service worker; unlike the former foreground polling, the browser can receive generic security-event notifications while the console tab is closed. The API stores each browser subscription encrypted with AES-256-GCM and queues alert/role-policy deliveries transactionally. Delivery attempts are bounded to five with exponential retry, stale worker-claim recovery, terminal handling for ambiguous outcomes after worker cancellation, invalid-subscription revocation, and an Admin Console delivery-health view. Push text intentionally contains no alert evidence or personal information.

To enable it in a hosted environment:

1. Apply migrations `025_admin_web_push_delivery.sql` through `034_security_subject_block_uuid_identity.sql` only after the existing migration ledger/schema has been reconciled and each migration has been rehearsed in non-production. This range includes durable Web Push worker heartbeats (`032_admin_push_worker_heartbeats.sql`), the mobile FCM delivery-outcome ledger (`033_push_delivery_outcomes.sql`), and UUID identity enforcement for temporary security subject blocks (`034_security_subject_block_uuid_identity.sql`). Do not run them against production without explicit approval.
2. Generate a VAPID key pair with a trusted Web Push implementation. Set `LIFELINK_WEB_PUSH_VAPID_PUBLIC_KEY` to the URL-safe base64 public key.
3. Store the VAPID private key as a PEM secret file and set `LIFELINK_WEB_PUSH_VAPID_PRIVATE_KEY` to that file's path. Never commit the private key.
4. Generate a random 32-byte key and encode it as unpadded URL-safe base64 for `LIFELINK_WEB_PUSH_ENCRYPTION_KEY`. Keep this key stable and backed up securely; losing it makes existing encrypted subscriptions unreadable.
5. Set `LIFELINK_WEB_PUSH_VAPID_SUBJECT` to a monitored `mailto:` contact. Then enable background notifications from the Admin Console after signing in with the required AAL2 session and two verified TOTP factors.

The API intentionally reports push configuration as unavailable until the required keys exist. A queued delivery is not proof of receipt: the delivery-health view distinguishes queued, sending, sent-to-provider, and failed states. Provider acceptance is not proof that a person saw the notification. Browser permission, service-worker support, migration application, provider configuration, and a real test receipt must be verified in non-production before production rollout.

## PostgreSQL package

- `sql/001_initial_schema.sql`–`sql/034_security_subject_block_uuid_identity.sql` — ordered PostgreSQL/PostGIS schema migrations, constraints, indexes, triggers, requester/donor privacy workflows, audit and IDS/IPS foundations, RBAC, three-role registry normalization, encrypted administrator Web Push subscriptions with a durable delivery outbox and multi-instance worker heartbeat registry, the normalized audit-event contract, the backend-only two-operator MFA recovery approval ledger, its dedicated route permission, temporary application-level account access restriction, and privacy-safe per-recipient mobile FCM delivery outcomes for incident containment, and explicit RLS/client-role revocation for the session registry and security-alert tables, plus UUID-typed identity storage for temporary security subject blocks. Apply only the migrations not already recorded in the target database's migration ledger; never rerun the initial migration loop against an existing database.
- `app/db_models.py` — SQLAlchemy 2.0 typed models.
- `app/db.py` — async engine and session dependency.
- `app/repositories.py` — PostgreSQL donor and request repositories.
- `app/main_postgres.py` — async FastAPI route adapter using PostgreSQL.

## Production schema startup safety

When `LIFELINK_AUTH_REQUIRED=true`, API startup validates the required RBAC,
audit, IDS/IPS scanner, and administrator Web Push schema, including the alert
and role-finding enqueue triggers, and performs **no automatic table creation
or schema alteration**. Missing tables, audit columns, or notification triggers
stop startup with an explicit migration-readiness error. Apply the reviewed SQL
migrations in order, reconcile the migration ledger, and verify the schema
before deploying the authenticated service.

`LIFELINK_ALLOW_SCHEMA_BOOTSTRAP=true` is an explicit development/test escape
hatch for local disposable databases only. Do not enable it on Render or against
a hosted Supabase project. Production schema changes must be performed by the
reviewed migration process, never by API startup.

## Endpoint

```text
POST /v1/emergency-requests
PATCH /v1/emergency-requests/{request_id}
POST /v1/emergency-requests/{request_id}/repost
GET  /v1/emergency-requests/{request_id}
POST /v1/emergency-requests/{request_id}/manual-broadcast
POST /v1/emergency-requests/{request_id}/cancel
POST /v1/emergency-requests/{request_id}/contact
GET  /v1/health-facilities/nearby?latitude=14.5995&longitude=120.9842&radius_km=10&limit=20
PUT  /v1/donors/{donor_id}
PATCH /v1/donors/{donor_id}/availability
GET  /v1/donors/{donor_id}/requests
POST /v1/donors/{donor_id}/requests/{request_id}/response
```

The endpoint:

1. Validates the request payload.
2. Enforces idempotency using `idempotency_key`.
3. Filters donors by rule-based ABO/Rh compatibility.
4. Scores eligible donors by distance, estimated travel time, availability freshness, verification, response likelihood, and urgency.
5. Returns a ranked list with a human-readable explanation for every score.
6. Returns a manual-fallback response if blood type is unknown or automatic matching is unavailable.

Blood-type compatibility is deliberately rule-based. The prioritization score is not a medical eligibility decision and must be reviewed against local blood-bank policy before production use.

The status endpoint is used by the Android active-request screen for polling. The PostgreSQL API now supports editing an owned pending request only before any donor contact/response, and reposting only cancelled/expired requests as a new request with a server-generated ID and idempotency key. Repost preserves the old terminal history. Cancellation changes the request to the terminal `cancelled` state. Android now includes Retrofit contracts, repository/ViewModel actions, a pending-request edit dialog, a history repost action, and regression tests for these operations. Automated CI results must be checked against the exact commit being considered; emulator/physical-device acceptance and live backend acceptance remain outstanding.

Donor devices use the donor endpoints to register a profile, set availability, view only their eligible request matches, and accept, decline, or mark arrival. The in-memory demo adapter uses caller-supplied path IDs and is not a production authorization boundary. Use the PostgreSQL-backed adapter for authenticated deployments; it validates the Supabase-authenticated principal and enforces server-side ownership and role checks.

The in-memory demo adapter's bearer check is only a development seam and must not be treated as authentication. For authenticated deployments, run `app.main_postgres` with Supabase JWT verification enabled (`LIFELINK_AUTH_REQUIRED=true`), and retain its subject-to-resource ownership checks. Do not expose the in-memory demo adapter as a production API.

## Existing demo route

`app/main.py` remains a self-contained in-memory version for fast tests and demos. The PostgreSQL-backed application is `app/main_postgres.py`.

## Production integration points

Before production rollout, verify the deployed Supabase JWT verification and runtime database identity, complete the approved migration-ledger reconciliation, and perform requester/donor multi-account acceptance. A real routing provider may replace the current explainable travel-time estimate when approved. Run schema changes through the reviewed versioned migration process; never call `Base.metadata.create_all()` as a production migration mechanism.

Mobile FCM notifications have durable per-recipient delivery outcome telemetry for the five currently implemented event types: contact requests, donor responses, exact-location shares, conversation messages, and explicit contact shares. The Admin Security Center reports aggregate counts and attempt freshness without exposing recipient IDs or device tokens. Firebase `UNREGISTERED` responses clear only the exact token that was sent; other provider failures do not clear registrations. Android uses generic lock-screen-safe previews for message, contact-share, location-share, donor-response, and contact-status events, and persists the same redacted copy in the local Updates feed. This is delivery-attempt telemetry, not proof of Android notification display or receipt. Migration 033 must be included in the approved migration reconciliation and rehearsal before deploying the matching API source.
