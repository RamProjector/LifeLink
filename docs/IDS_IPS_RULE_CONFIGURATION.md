# IDS/IPS rule configuration

LifeLink IDS thresholds and rolling detection windows are configurable through
server-side environment variables. Configuration is read by the FastAPI service;
requesters, donors, and Admin Console clients cannot change detection policy.

## Supported settings

| Rule | Default threshold | Default window | Configuration |
|---|---:|---:|---|
| IDS-03 — repeated unauthorized Admin access | 5 | 10 minutes | `LIFELINK_IDS_03_THRESHOLD`, `LIFELINK_IDS_03_WINDOW_MINUTES` |
| IDS-04 — missing Admin session context | 3 | 10 minutes | `LIFELINK_IDS_04_THRESHOLD`, `LIFELINK_IDS_04_WINDOW_MINUTES` |
| IDS-05 — revoked Admin session reuse | 1 | 10 minutes | `LIFELINK_IDS_05_THRESHOLD`, `LIFELINK_IDS_05_WINDOW_MINUTES` |
| IDS-06 — Admin access without AAL2 | 3 | 10 minutes | `LIFELINK_IDS_06_THRESHOLD`, `LIFELINK_IDS_06_WINDOW_MINUTES` |
| IDS-07 — Admin access without two verified TOTP factors | 3 | 10 minutes | `LIFELINK_IDS_07_THRESHOLD`, `LIFELINK_IDS_07_WINDOW_MINUTES` |
| IDS-08 — denied per-route RBAC permission | 3 | 10 minutes | `LIFELINK_IDS_08_THRESHOLD`, `LIFELINK_IDS_08_WINDOW_MINUTES` |
| IDS-09 — repeated access to a restricted account | 5 | 10 minutes | `LIFELINK_IDS_09_THRESHOLD`, `LIFELINK_IDS_09_WINDOW_MINUTES` |
| IDS-10 — distributed denied Admin access | 8 distinct identities | 10 minutes | `LIFELINK_IDS_10_THRESHOLD`, `LIFELINK_IDS_10_WINDOW_MINUTES` |
| IDS-11 — unauthenticated API denials from one peer | 20 | 10 minutes | `LIFELINK_IDS_11_THRESHOLD`, `LIFELINK_IDS_11_WINDOW_MINUTES` |
| IDS-12 — consecutive RBAC scanner failures | 3 consecutive failures | Not time-windowed | `LIFELINK_IDS_12_THRESHOLD` |

Repeated Admin-surface denials for IDS-03, IDS-06, IDS-07, and IDS-08 also
activate the existing shared 10-minute Admin-only cooldown by default. Its
duration is configurable with `LIFELINK_IDS_ADMIN_COOLDOWN_SECONDS`.

## Bounds and fallback behavior

- Thresholds are clamped to 1–10,000.
- Rolling windows are clamped to 1–1,440 minutes.
- Admin cooldown is clamped to 60–3,600 seconds.
- Missing settings use the defaults in the table.
- Non-integer or otherwise invalid values fall back to the reviewed default;
  raw environment values are never copied into audit or alert evidence.
- IDS-12 measures consecutive scanner failures, so it has no rolling time
  window. Its alert evidence records the effective configured threshold.
- Changing these values changes detection sensitivity, not the rule's severity,
  authorization boundary, or response type.

## Prevention and shared-network safety

IDS-03/06/07/08 retain server-side Admin-surface cooldown enforcement.
IDS-09 remains backed by the explicit temporary account restriction at the
authenticated API boundary. IDS-10 and IDS-11 remain alert-only because an
observed peer address can represent a shared NAT, carrier, campus, or reverse
proxy. Do not turn those detections into automatic IP bans. The application
restriction is not a Supabase Auth ban and does not revoke refresh tokens.

Configure these values only in trusted server deployment settings. Restart or
redeploy the API through the normal reviewed release process for changes to
take effect. Production rollout remains subject to the existing migration,
backup, non-production rehearsal, review, and explicit authorization gates.
