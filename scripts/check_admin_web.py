#!/usr/bin/env python3
"""Static integrity checks for the LifeLink Admin Console."""
from __future__ import annotations

import base64
import hashlib
import re
import shutil
import subprocess
import sys
import tempfile
from collections import Counter
from html.parser import HTMLParser
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
HTML_PATH = ROOT / "admin-web" / "index.html"
MATERIAL_CSS_PATH = ROOT / "admin-web" / "material3.css"
ICONS_PATH = ROOT / "admin-web" / "icons.js"
MFA_JS_PATH = ROOT / "admin-web" / "mfa.js"
MFA_TEST_PATH = ROOT / "scripts" / "test_admin_mfa.js"
SERVICE_WORKER_PATH = ROOT / "admin-web" / "service-worker.js"
ADMIN_API_PATH = ROOT / "lifelink_fastapi" / "app" / "admin_api.py"
ANDROID_MAIN_PATH = ROOT / "LifeLinkAndroid" / "app" / "src" / "main" / "java" / "com" / "lifelink" / "app" / "MainActivity.kt"
ANDROID_API_PATH = ROOT / "LifeLinkAndroid" / "app" / "src" / "main" / "java" / "com" / "lifelink" / "app" / "data" / "remote" / "LifeLinkApi.kt"
ANDROID_NOTIFICATIONS_PATH = ROOT / "LifeLinkAndroid" / "app" / "src" / "main" / "java" / "com" / "lifelink" / "app" / "core" / "notifications" / "LifeLinkNotifications.kt"


class DocumentCheck(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.ids: list[str] = []
        self.icon_names: list[str] = []
        self.icon_script_found = False
        self.mfa_script_found = False
        self.inline_handlers: list[str] = []
        self.buttons_without_type: list[int] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        values = dict(attrs)
        if values.get("id"):
            self.ids.append(values["id"] or "")
        if values.get("data-icon"):
            self.icon_names.append(values["data-icon"] or "")
        self.inline_handlers.extend(name for name, _ in attrs if name.lower().startswith("on"))
        if tag == "button" and values.get("type") != "button":
            self.buttons_without_type.append(len(self.buttons_without_type) + 1)
        if tag == "script" and values.get("src") == "./icons.js":
            self.icon_script_found = True
        if tag == "script" and values.get("src") == "./mfa.js":
            self.mfa_script_found = True


def fail(message: str) -> None:
    print(f"Admin website check failed: {message}", file=sys.stderr)
    raise SystemExit(1)


def contrast_ratio(foreground: str, background: str) -> float:
    def luminance(color: str) -> float:
        if len(color) == 4:
            color = "#" + "".join(channel * 2 for channel in color[1:])
        channels = [int(color[index:index + 2], 16) / 255 for index in (1, 3, 5)]
        linear = [
            channel / 12.92 if channel <= 0.04045 else ((channel + 0.055) / 1.055) ** 2.4
            for channel in channels
        ]
        return sum(channel * weight for channel, weight in zip(linear, (0.2126, 0.7152, 0.0722)))

    lighter, darker = sorted((luminance(foreground), luminance(background)), reverse=True)
    return (lighter + 0.05) / (darker + 0.05)


def main() -> None:
    if not all(path.is_file() for path in (HTML_PATH, MATERIAL_CSS_PATH, ICONS_PATH, MFA_JS_PATH, MFA_TEST_PATH, SERVICE_WORKER_PATH, ADMIN_API_PATH, ANDROID_MAIN_PATH, ANDROID_API_PATH, ANDROID_NOTIFICATIONS_PATH)):
        fail("admin website entry point, SVG icon library, or MFA module/tests are missing")

    html = HTML_PATH.read_text(encoding="utf-8")
    icons = ICONS_PATH.read_text(encoding="utf-8")
    material_css = MATERIAL_CSS_PATH.read_text(encoding="utf-8")
    admin_api = ADMIN_API_PATH.read_text(encoding="utf-8")
    android_main = ANDROID_MAIN_PATH.read_text(encoding="utf-8")
    android_api = ANDROID_API_PATH.read_text(encoding="utf-8")
    android_notifications = ANDROID_NOTIFICATIONS_PATH.read_text(encoding="utf-8")
    parser = DocumentCheck()
    parser.feed(html)
    parser.close()

    if '<link rel="stylesheet" href="./material3.css">' not in html:
        fail("admin console must load its same-origin Material 3 stylesheet")
    if not material_css.strip():
        fail("Material 3 stylesheet must not be empty")
    css_without_comments = re.sub(r"/\*.*?\*/", "", material_css, flags=re.DOTALL)
    css_depth = 0
    for character in css_without_comments:
        if character == "{":
            css_depth += 1
        elif character == "}":
            css_depth -= 1
        if css_depth < 0:
            fail("Material 3 stylesheet has an unmatched closing brace")
    if css_depth != 0:
        fail("Material 3 stylesheet has unclosed CSS blocks")
    if "@import url(http" in css_without_comments.lower() or "@import url(https" in css_without_comments.lower():
        fail("Material 3 stylesheet must not import third-party stylesheets")

    if not shutil.which("node"):
        fail("Node.js is required to syntax-check the inline admin script")
    inline_scripts = re.findall(r"<script>(.*?)</script>", html, re.DOTALL | re.IGNORECASE)
    if len(inline_scripts) != 1:
        fail(f"expected exactly one inline application script, found {len(inline_scripts)}")
    with tempfile.NamedTemporaryFile(mode="w", suffix=".js", encoding="utf-8") as script_file:
        script_file.write(inline_scripts[0])
        script_file.flush()
        result = subprocess.run(["node", "--check", script_file.name], capture_output=True, text=True, check=False)
        if result.returncode:
            fail("inline application JavaScript syntax error: " + result.stderr.strip())

    csp_match = re.search(
        r'<meta\s+http-equiv="Content-Security-Policy"\s+content="([^"]+)"',
        html,
        re.IGNORECASE,
    )
    if not csp_match:
        fail("admin console must declare a Content Security Policy")
    csp = csp_match.group(1)
    script_hash = base64.b64encode(hashlib.sha256(inline_scripts[0].encode("utf-8")).digest()).decode("ascii")
    if f"'sha256-{script_hash}'" not in csp:
        fail(f"Content Security Policy hash does not match the inline application script; expected sha256-{script_hash}")
    script_policy = re.search(r"(?:^|;)\s*script-src\s+([^;]+)", csp)
    if not script_policy or "'unsafe-inline'" in script_policy.group(1):
        fail("inline application scripts must be hash-authorized, not allowed with unsafe-inline")
    style_policy = re.search(r"(?:^|;)\s*style-src\s+([^;]+)", csp)
    if not style_policy or "'unsafe-inline'" in style_policy.group(1) or style_policy.group(1).strip() != "'self'":
        fail("admin styles must load from the same origin without unsafe-inline")
    if re.search(r"\sstyle\s*=", html, re.IGNORECASE):
        fail("admin HTML must not contain inline style attributes")
    if "object-src 'none'" not in csp:
        fail("Content Security Policy must disable embedded object content")
    if "worker-src 'self'" not in csp:
        fail("service workers must be restricted to the same origin")
    if parser.inline_handlers:
        fail("admin HTML must not use inline event-handler attributes")
    if parser.buttons_without_type:
        fail("static admin buttons must declare type=\"button\" explicitly")
    storage_calls = re.findall(
        r"(?:localStorage|sessionStorage)[.](?:getItem|setItem|removeItem)[(]([^)]*)[)]",
        html,
    )
    # The only permitted persistent browser state is a per-account-scope hash of
    # a Web Push endpoint awaiting server-side revocation. Auth, refresh, MFA, and
    # recovery credentials must remain in memory and must never enter Web Storage.
    if (
        "sessionStorage" in html
        or storage_calls != ["key", "key,hash", "key"]
        or "pendingPushRevocationStorageKey" not in html
        or "pushEndpointHash" not in html
        or re.search(r"(?:accessToken|refreshToken|recoveryAccessToken|access_token|refresh_token)", ",".join(storage_calls))
    ):
        fail("only scoped hashed Web Push revocation metadata may use browser storage; administrator access and recovery tokens must remain in memory")
    if 'name="referrer" content="no-referrer"' not in html or 'name="robots" content="noindex,nofollow"' not in html:
        fail("admin console must prevent referrer leakage and search indexing")

    auth_css = re.sub(r"\s+", "", css_without_comments).lower()
    palette = {
        "workspace background": re.search(r"--md-bg:\s*(#[0-9a-fA-F]{6})", material_css),
        "surface": re.search(r"--md-surface:(#[0-9a-fA-F]{3}(?:[0-9a-fA-F]{3})?)", material_css),
        "low surface": re.search(r"--md-surface-low:(#[0-9a-fA-F]{6})", material_css),
        "primary": re.search(r"--md-primary:(#[0-9a-fA-F]{6})", material_css),
        "main text": re.search(r"--ink:(#[0-9a-fA-F]{6})", material_css),
        "secondary text": re.search(r"--ink-soft:(#[0-9a-fA-F]{6})", material_css),
        "muted text": re.search(r"--muted:(#[0-9a-fA-F]{6})", material_css),
        "sidebar background": re.search(r"\.sidebar\{[^}]*background:(#[0-9a-fA-F]{6})", material_css),
        "navigation group text": re.search(r"\.sidebar \.nav-group\{[^}]*color:(#[0-9a-fA-F]{6})", material_css),
        "navigation label text": re.search(r"\.sidebar \.tab\{[^}]*color:(#[0-9a-fA-F]{6})", material_css),
        "active navigation background": re.search(r"\.sidebar \.tab\.active\{[^}]*background:(#[0-9a-fA-F]{6})", material_css),
        "active navigation text": re.search(r"\.sidebar \.tab\.active\{[^}]*color:(#[0-9a-fA-F]{6})", material_css),
    }
    if any(match is None for match in palette.values()):
        fail("Material 3 palette must expose measurable text and surface colors for contrast validation")
    colors = {name: match.group(1) for name, match in palette.items() if match is not None}
    for foreground, background, label in (
        (colors["main text"], colors["workspace background"], "main workspace text"),
        (colors["main text"], colors["surface"], "main surface text"),
        (colors["secondary text"], colors["surface"], "secondary surface text"),
        (colors["muted text"], colors["workspace background"], "muted workspace text"),
        (colors["muted text"], colors["surface"], "muted surface text"),
        (colors["muted text"], colors["low surface"], "muted low-surface text"),
        ("#ffffff", colors["primary"], "primary button text"),
        (colors["navigation group text"], colors["sidebar background"], "sidebar section labels"),
        (colors["navigation label text"], colors["sidebar background"], "sidebar navigation labels"),
        (colors["active navigation text"], colors["active navigation background"], "active navigation text"),
    ):
        if contrast_ratio(foreground, background) < 4.5:
            fail(f"{label} must meet WCAG AA's 4.5:1 normal-text contrast ratio")
    if any(re.search(r'<[^>]+\bid="'+element_id+r'"[^>]*\bstyle=', html) for element_id in ("signin", "recovery-title", "recovery-submit", "recovery-cancel", "mfa-enroll-start", "mfa-audit-retry", "mfa-cancel")) or re.search(r'<[^>]+class="[^"]*\bactions\b[^"]*"[^>]*\bstyle=', html):
        fail("authentication and recovery layouts must use the shared stylesheet rather than inline presentation styles")

    if any(rule not in auth_css for rule in ("#signin{width:100%;margin-top:20px}", "#recovery-title{margin:22px06px;font-size:19px}", "#recovery-submit{width:100%;margin-top:14px}", "#recovery-cancel{width:100%;margin-top:8px}", "#mfa-enroll-start{width:100%;margin-top:12px}", "#mfa-audit-retry{width:100%;margin-top:12px}", "#mfa-cancel{width:100%;margin-top:16px}", ".recovery-approval-actions{margin-top:12px}")):
        fail("authentication and recovery controls must retain their responsive shared-style layout")

    if (
        "body:has(#login-view:not(.hidden))" not in auth_css
        or "body:has(#mfa-view:not(.hidden))" not in auth_css
        or "body:has(#login-view:not(.hidden))>.top" not in auth_css
        or "body:has(#mfa-view:not(.hidden))>.top" not in auth_css
        or ".login{width:min(calc(100%-32px),480px)" not in auth_css
        or "#mfa-view{width:min(calc(100%-32px),520px)" not in auth_css
    ):
        fail("login, recovery, and MFA verification must use centered authentication surfaces without workspace navigation")

    if (
        'id="page-title" tabindex="-1"' not in html
        or 'if(previousPage!==page){$("page-title").focus({preventScroll:true});window.scrollTo(0,0);}' not in html
    ):
        fail("admin section navigation must restore the page start and focus its heading")

    if (
        'aria-label="Toggle navigation labels"' not in html
        or not re.search(r'<input\b(?=[^>]*id="nav-collapse")(?=[^>]*\bchecked(?:\s|>))[^>]*>', html)
        or 'title="Toggle navigation labels"' not in html
        or 'setAttribute("aria-expanded"' in html
        or 'setAttribute("aria-label",e.currentTarget.checked?' in html
        or ".nav-collapse-control:focus-visible+.nav-toggle" not in auth_css
        or "@media(max-width:520px){.top{min-height:60px;padding:9px14px}.sidebar{top:60px}" not in auth_css
        or "@media(max-width:760px){#app-view:has(#nav-collapse:not(:checked)){grid-template-columns:minmax(0,1fr)}" not in auth_css
        or "#app-view:has(#nav-collapse:not(:checked)).sidebar.tab>span:not(.ll-icon){display:inline}" not in auth_css
    ):
        fail("responsive navigation must expose an accurate toggle name, visible keyboard focus, and align below the compact mobile header")

    if (
        "--muted:#5f6d62" not in auth_css
        or ".sidebar.nav-group{display:block;padding:17px12px7px;color:#5d6e60" not in auth_css
        or ".sidebar.tab.ll-icon{color:#526256}" not in auth_css
    ):
        fail("secondary text and navigation labels must retain accessible contrast on the light workspace surfaces")

    if (
        "const chartColor=getComputedStyle(document.documentElement).getPropertyValue(\"--md-primary\")" not in html
        or 'fill:"var(--md-primary)"' not in html
        or 'text-anchor":labelInside?"end":"start"' not in html
        or "#b58a43" in html
    ):
        fail("overview and analytics charts must use the Material 3 theme tokens and keep large value labels inside the plot")

    if (
        "function table(items, cols, options={})" not in html
        or "options.disableLocalStatusFilter?null:" not in html
        or "],{disableLocalStatusFilter:true});" not in html
    ):
        fail("security alerts must not duplicate their server-side status filter with a page-local filter")

    duplicates = [key for key, count in Counter(parser.ids).items() if count > 1]
    if duplicates:
        fail("duplicate HTML id attributes: " + ", ".join(sorted(duplicates)))
    if not parser.icon_script_found:
        fail("index.html does not load the reusable ./icons.js module")
    if not parser.mfa_script_found:
        fail("index.html does not load the admin MFA transport module")
    for javascript_path in (ICONS_PATH, MFA_JS_PATH, MFA_TEST_PATH, SERVICE_WORKER_PATH):
        result = subprocess.run(
            ["node", "--check", str(javascript_path)],
            capture_output=True,
            text=True,
            check=False,
        )
        if result.returncode:
            fail(f"JavaScript syntax error in {javascript_path.name}: " + result.stderr.strip())

    mfa_tests = subprocess.run(
        ["node", str(MFA_TEST_PATH)],
        capture_output=True,
        text=True,
        check=False,
    )
    if mfa_tests.returncode:
        fail("admin MFA transport regression tests failed: " + mfa_tests.stderr.strip())
    mfa_source = MFA_JS_PATH.read_text(encoding="utf-8")
    if (
        'id="mfa-copy-secret"' not in html
        or 'id="mfa-open-authenticator"' not in html
        or 'id="mfa-setup-feedback"' not in html
        or "function isTotpEnrollmentUri(" not in mfa_source
        or "function copySetupSecret(" not in mfa_source
        or "function openAuthenticator(" not in mfa_source
        or 'copyButton.addEventListener("click"' not in mfa_source
        or 'openButton.addEventListener("click"' not in mfa_source
    ):
        fail("MFA enrollment must provide private setup-key copying and a validated authenticator-app launch path")
    if "localStorage" in mfa_source or "sessionStorage" in mfa_source:
        fail("admin MFA tokens must remain in memory and never use browser storage")

    android_admin_screens = ROOT / "LifeLinkAndroid" / "app" / "src" / "main" / "java" / "com" / "lifelink" / "app" / "feature" / "admin"
    if android_admin_screens.exists():
        fail("administrator screens must remain web-only and must not ship in the Android app")

    if (
        "AdminConsoleScreen" in android_main
        or "AdminMfaGateScreen" in android_main
        or re.search(r"""["']/?v1/admin/""", android_api) is not None
        or "adminPreflight" in android_api
        or "adminMfaEvent" in android_api
    ):
        fail("Android app must not expose administrator screens, MFA gates, or administrator API contracts")

    if (
        "internal fun notificationAccountTag(ownerId: String)" not in android_notifications
        or "internal fun notificationEventTag(ownerId: String, eventId: String)" not in android_notifications
        or "manager.activeNotifications" not in android_notifications
        or 'filter { it.tag?.startsWith("$accountTag-") == true }' not in android_notifications
        or "notificationEventTag(details.ownerId, details.eventId)" not in android_notifications
        or "manager.notify(notificationTag, notificationId, notification)" not in android_notifications
        or "notify(ownerId," in android_notifications
        or "it.tag == ownerId" in android_notifications
    ):
        fail("Android notification cleanup must use opaque account-and-event-scoped tags, not raw Auth user IDs")

    if "createElementNS(NS" not in icons or "currentColor" not in icons:
        fail("SVG icons must be created with the SVG DOM API and inherit currentColor")
    if (
        len(icons.split(": [[")) < 41
        or "heartPulse" not in icons
        or "droplet" not in icons
        or "mapPin" not in icons
        or 'host.dataset.iconLabel || ""' not in icons
    ):
        fail("LifeLink SVG icon library must include the expanded domain icon set and optional accessible labels")
    if "innerHTML" in icons or "eval(" in icons:
        fail("SVG icon library must not inject HTML or evaluate code")

    declared = set(re.findall(r"^    ([A-Za-z][A-Za-z0-9]*): \[\[", icons, re.MULTILINE))
    missing = sorted(set(parser.icon_names) - declared)
    if missing:
        fail("HTML references undefined SVG icons: " + ", ".join(missing))

    if (
        "overview-chart" not in html
        or "function renderOverviewBars(data)" not in html
        or "const snapshot={...d,users,requests}" not in html
        or "renderOverviewBars(snapshot)" not in html
    ):
        fail("overview must visualize validated live dashboard totals with an accessible chart")

    if (
        'id="stat-alerts"' not in html
        or 'api("/v1/admin/security/alerts/count")' not in html
        or 'overviewCount.textContent=count.toLocaleString()' not in html
    ):
        fail("overview must show the live open-alert count returned by the protected security-alert endpoint")

    page_ids = set(re.findall(r'<section\b[^>]*id="(page-[^"]+)"', html))
    nav_pages = set(re.findall(r'data-page="([^"]+)"', html))
    if page_ids != {"page-" + page for page in nav_pages}:
        fail("every admin page must have a navigation entry, and every navigation entry must have a page")

    if (
        "FROM auth.users u" not in admin_api
        or "LEFT JOIN lifelink_user_roles ur" not in admin_api
        or "LEFT JOIN lifelink_role_permissions rp" not in admin_api
        or "array_agg(DISTINCT perm.permission_key" not in admin_api
        or "RBAC roles & admin grants" not in html
        or "mapped admin grants" not in html
        or "u.has_profile?" not in html
    ):
        fail("user inventory must include every Auth account, active RBAC roles/permissions, and profile-safe capability controls")

    if "data-table-export" not in html or "URL.createObjectURL(blob)" not in html:
        fail("admin data tables must provide client-side CSV export")
    if "const csvCell" not in html or "rows.filter(row=>!row.hidden)" not in html:
        fail("CSV export must serialize filtered rows through a dedicated cell encoder")
    if "if(/^[=+@" not in html or "text=" not in html:
        fail("CSV export must neutralize spreadsheet formula starters")

    if (
        "audit-action-filter" not in html
        or "audit-actor-filter" not in html
        or "auditActor?" not in html
        or "actor_id=" not in html
        or "auditAction?" not in html
        or "audit-filter-apply" not in html
        or 'actor_id: str | None = Query(default=None, max_length=128)' not in admin_api
    ):
        fail("audit history must expose exact-action and per-user server-side filters")

    if (
        '@router.get("/preflight")' not in admin_api
        or '"admin.identity.preflight"' not in admin_api
        or '"authorized": True' not in admin_api
        or '"mfa_required": principal.subject not in _bootstrap_admin_ids()' not in admin_api
        or 'api("/v1/admin/preflight")' not in html
        or "adminMfaRequired=preflight?.mfa_required!==false" not in html
    ):
        fail("admin MFA preflight must audit identity eligibility and return no operational data")

    if (
        "async def require_admin_identity(" not in admin_api
        or 'if principal.assurance_level != "aal2":' not in admin_api
        or "principal: Principal = Depends(require_admin_identity)" not in admin_api
        or "async def require_admin_mfa_event(" not in admin_api
        or "principal: Principal = Depends(require_admin_mfa_event)" not in admin_api
        or "FROM auth.mfa_factors" not in admin_api
        or "factor_type = 'totp' AND status = 'verified'" not in admin_api
        or '"security.admin_mfa.assurance_denied"' not in admin_api
        or '"security.admin_mfa.factor_count_denied"' not in admin_api
        or "Two verified TOTP authenticators are required for administrator access." not in admin_api
        or "if principal.subject in _bootstrap_admin_ids():" not in admin_api
    ):
        fail("operational admin routes must enforce AAL2 and two server-confirmed TOTP factors except for the explicitly configured bootstrap owner")

    if "audit-correlation-filter" not in html or "errors-correlation-filter" not in html or "correlation_id" not in admin_api:
        fail("audit and error history must support server-side correlation ID tracing")
    if '"SELECT id, log_id, actor_id, action, actions, description, session_id, ip_address, timestamp, device_used, "' not in admin_api:
        fail("error history must return the operational context used by the event table")

    if 'id="alert-status-filter"' not in html or 'alertStatus?"&status="' not in html:
        fail("security alerts must expose and use the server-side status filter")

    if (
        'id="role-integrity-table"' not in html
        or 'roleIntegrityStatus = "open"' not in html
        or 'async function loadRoleIntegrity()' not in html
        or 'roleIntegrityCorrelation?"&correlation_id="+encodeURIComponent(roleIntegrityCorrelation):""' not in html
        or 'id="role-integrity-correlation-filter"' not in html
        or "data-trace-finding" not in html
        or 'correlation_id: str | None = Query(default=None, max_length=80)' not in admin_api
        or '"AND (CAST(:correlation_id AS varchar) IS NULL OR correlation_id = CAST(:correlation_id AS varchar)) "' not in admin_api
        or '@router.get("/security/role-integrity")' not in admin_api
    ):
        fail("security center must display role-level RBAC-03 findings through its paginated, server-filtered endpoint")

    service_worker = SERVICE_WORKER_PATH.read_text(encoding="utf-8")
    if (
        'addEventListener("push"' not in service_worker
        or "showNotification" not in service_worker
        or 'addEventListener("notificationclick"' not in service_worker
        or not (
            "openWindow" in service_worker
            or 'client.postMessage({ type: "OPEN_ALERTS" })' in service_worker
        )
    ):
        fail("Admin service worker must display generic push events and safely open the same-origin console")

    push_migration = (ROOT / "lifelink_fastapi" / "sql" / "025_admin_web_push_delivery.sql").read_text(encoding="utf-8")
    if (
        "'sourceType', event_source" not in push_migration
        or "'sourceId', NEW.id::text" not in push_migration
        or "'tag', 'lifelink-security-event:' || event_source || ':' || NEW.id::text" not in push_migration
        or 'const sourceType = ["security_alert", "role_policy"].includes(payload.sourceType)' not in service_worker
        or "const sourceId = typeof payload.sourceId === \"string\"" not in service_worker
        or "`lifelink-security-event:${sourceType}:${sourceId}`" not in service_worker
        or "data: { url: \"/\", sourceType, sourceId }" not in service_worker
    ):
        fail("Admin Web Push must preserve distinct event identities and deduplicate retries per source event")

    if (
        'function stopBrowserNotifications(statusText="Off") {' not in html
        or 'async function disableBrowserNotifications()' not in html
        or 'async function initializeBrowserNotificationState()' not in html
        or 'function pushEndpointHash(endpoint)' not in html
        or 'navigator.serviceWorker.register("/service-worker.js"' not in html
        or 'const [keyResult,registration]=await Promise.all([' not in html
        or 'browserPushPublicKey=keyResult.public_key;' not in html
        or 'browserPushRegistration.pushManager.subscribe({' not in html
        or 'await api("/v1/admin/security/push/subscription"' not in html
        or 'fetch(url("/v1/admin/security/push/subscriptions/"+pending.hash)' not in html
        or "pendingPushRevocation=value" not in html
        or "savePendingPushRevocation(scopeHash,hash)" not in html
        or "async function retryPendingPushRevocation(token=accessToken)" not in html
        or '"Authorization":"Bearer "+token' not in html
        or 'await disableBrowserNotifications()' not in html
        or 'Notification.requestPermission()' not in html
    ):
        fail("background Web Push must use an authenticated subscription, service worker, explicit permission, and revocation")

    if (
        'id="scanner-health"' not in html
        or '"/v1/admin/security/scanner"' not in html
        or "async function loadScannerHealth()" not in html
        or "runningTooLong" not in html
        or "last_started_at" not in html
        or '@router.get("/security/scanner")' not in admin_api
        or "lifelink_security_scanner_runs" not in admin_api
        or "def require_admin_permission(" not in admin_api
        or 'LIFELINK_RBAC_ENFORCEMENT_MODE' not in admin_api
        or '@router.get("/security/push/public-key")' not in admin_api
        or '@router.put("/security/push/subscription")' not in admin_api
        or '@router.get("/security/push/subscriptions")' not in admin_api
        or '@router.get("/security/push/deliveries")' not in admin_api
        or 'browser-notifications-toggle' not in html
        or '"/v1/admin/security/push/deliveries?limit=20"' not in html
        or 'async function loadPushDeliveryHealth()' not in html
        or "running_age_seconds" not in admin_api
        or "success_age_seconds" not in admin_api
        or "clock_timestamp() - last_started_at" not in admin_api
        or "clock_timestamp() - last_succeeded_at" not in admin_api
        or "running_age_seconds" not in html
        or "success_age_seconds" not in html
        or "Date.now()-startedAt" in html
        or "Date.now()-succeededAt" in html
    ):
        fail("security center must expose server-clock scanner freshness and opt-in browser notifications behind staged RBAC permission enforcement")

    if (
        'RBAC_APPROVED_PERMISSION_MATRIX = {' not in admin_api
        or '"requester": frozenset()' not in admin_api
        or '"donor": frozenset()' not in admin_api
        or '"admin": frozenset({' not in admin_api
        or "operations_admin" in admin_api
        or "security_admin" in admin_api
        or "super_admin" in admin_api
    ):
        fail("backend RBAC must define exactly requester, donor, and admin product roles")

    if 'data-status="false_positive"' not in html or "a.acknowledged_at" not in html or "a.resolved_at" not in html:
        fail("security alerts must support false-positive disposition and show their recorded handling history")

    if '"s.expires_at, s.revoked_at, s.revoked_by, s.status,' not in admin_api or 's.revoked_by||"Unavailable"' not in html:
        fail("session management must show the recorded revocation timestamp and actor")

    if (
        "COALESCE(matched.correlation_id, latest.correlation_id) AS last_correlation_id" not in admin_api
        or "CAST(:correlation_id AS varchar) IS NULL" not in admin_api
        or 'id="sessions-correlation-filter"' not in html
        or 'id="alerts-correlation-filter"' not in html
        or "a.correlation_id" not in html
    ):
        fail("sessions and security alerts must expose and filter related correlation identifiers")

    required_ids = {"login-view", "mfa-view", "mfa-step-enroll", "mfa-step-challenge", "mfa-step-manage", "app-view", "page-overview", "page-users", "page-alerts", "page-sessions", "page-audit", "page-errors", "page-analytics", "page-settings"}
    missing_ids = sorted(required_ids - set(parser.ids))
    if missing_ids:
        fail("required admin page containers are missing: " + ", ".join(missing_ids))

    if (
        'data-page="settings"' not in html
        or 'id="settings-mfa-state"' not in html
        or 'id="security-rule-config"' not in html
        or 'id="browser-notifications-toggle"' not in html
        or 'if(page==="settings")' not in html
        or 'activePage!=="settings"' not in html
    ):
        fail("administrator Settings must expose server-reported MFA state, read-only IDS policy, and the existing browser notification control")

    if (
        'id="mfa-view"' not in html
        or "function enterAdminConsole()" not in html
        or 'assuranceLevel(accessToken)!=="aal2"' not in html
        or "verified.length<2" not in html
        or "function verifyMfaChallenge()" not in html
        or "function verifyMfaEnrollment()" not in html
        or "async function removeMfaFactor" not in html
        or "initial.length<=2" not in html
        or "unenroll(currentMfaConfig(),factorId)" not in html
        or 'backup=mfaMode==="backup"||mfaMode==="manage-add"' not in html
        or "mfaReturnToManage" not in html
        or 'id="mfa-recovery-ticket"' not in html
        or "recordMfaRecoveryReceipt" not in html
        or 'id="manage-mfa"' not in html
    ):
        fail("admin console must require AAL2 and two verified TOTP factors, with replacement-before-removal controls")

    sign_in_start = html.find("async function signIn()")
    sign_in_end = html.find("function table(items, cols", sign_in_start)
    if sign_in_start < 0 or sign_in_end < 0:
        fail("admin sign-in flow is missing")
    sign_in_flow = html[sign_in_start:sign_in_end]
    admin_check = sign_in_flow.find('api("/v1/admin/preflight")')
    factor_discovery = sign_in_flow.find("mfaFactors=await")
    if admin_check < 0 or factor_discovery < 0 or admin_check > factor_discovery:
        fail("identity-only server-side admin preflight must run before MFA enrollment")
    enter_start = html.find("async function enterAdminConsole()")
    enter_end = html.find("function showBackupEnrollment()", enter_start)
    if enter_start < 0 or enter_end < 0 or 'await api("/v1/admin/me")' not in html[enter_start:enter_end]:
        fail("full admin identity response must be requested only after the AAL2 enrollment/challenge gate")
    if "mfaFlowGeneration" not in html or "if(flow!==mfaFlowGeneration)" not in html:
        fail("MFA enrollment and verification must ignore stale asynchronous responses after cancellation")
    management_start = html.find("async function showMfaManagement()")
    management_end = html.find("function showAddMfaFactor()", management_start)
    if management_start < 0 or management_end < 0:
        fail("MFA factor management flow is missing")
    management_flow = html[management_start:management_end]
    if "const flow=mfaFlowGeneration" not in management_flow or management_flow.count("if(flow!==mfaFlowGeneration)") < 2:
        fail("MFA factor management must ignore stale responses after cancellation")
    sign_in_flow = html[sign_in_start:sign_in_end]
    if "const flow=++mfaFlowGeneration" not in sign_in_flow or "if(flow!==mfaFlowGeneration)return" not in sign_in_flow:
        fail("Admin sign-in must not restore a stale session after cancellation")

    if (
        'id="mfa-audit-retry"' not in html
        or "pendingMfaEnrollmentCompletion = false" not in html
        or "async function finishVerifiedMfaEnrollment(" not in html
        or 'pendingMfaEnrollmentCompletion=true' not in html
        or 'await api("/v1/admin/mfa/events"' not in html
        or 'pendingMfaEnrollmentCompletion=false;retry.classList.add("hidden")' not in html
        or 'mfa-audit-retry").addEventListener("click",()=>finishVerifiedMfaEnrollment())' not in html
    ):
        fail("web MFA enrollment must retry factor inventory/audit receipts and block admin entry until the receipt is saved")

    reset_flow = html[html.index("async function requestPasswordReset()"):html.index("async function updateRecoveredPassword()")]
    if (
        "safeError(e" in reset_flow
        or "If this address belongs to a LifeLink account" not in reset_flow
        or "We could not confirm the reset request" not in reset_flow
    ):
        fail("password-reset failures must not expose account-aware throttling or account-existence signals")

    recovery_start = html.find('id="mfa-recovery-ticket"')
    recovery_copy = html[max(0, recovery_start - 120):recovery_start + 900]
    if (
        "Record reconciliation receipt" not in recovery_copy
        or "LifeLink does not approve the recovery or verify operator identities." not in recovery_copy
        or "Record approved recovery" in recovery_copy
    ):
        fail("MFA recovery UI must distinguish an audit receipt from actual two-operator approval")

    recovery_api = ADMIN_API_PATH.read_text(encoding="utf-8")
    recovery_migration = ROOT / "lifelink_fastapi" / "sql" / "027_admin_mfa_two_operator_recovery.sql"
    database_bootstrap = (ROOT / "lifelink_fastapi" / "app" / "db.py").read_text(encoding="utf-8")
    if (
        '@router.post("/mfa/recovery-approvals")' not in recovery_api
        or "Two distinct, unexpired operator approvals are required" not in recovery_api
        or "pg_advisory_xact_lock" not in recovery_api
        or "UPDATE lifelink_admin_mfa_recovery_approvals SET consumed_at" not in recovery_api
        or 'id="mfa-recovery-approval-panel"' not in html
        or 'id="recovery-approval-submit"' not in html
        or 'async function submitMfaRecoveryApproval()' not in html
        or '/v1/admin/mfa/recovery-approvals' not in html
        or "distinct operator approvals recorded" not in html
        or not recovery_migration.is_file()
        or "lifelink_admin_mfa_recovery_approvals" not in database_bootstrap
    ):
        fail("MFA recovery must enforce two distinct, expiring, one-time operator approvals in the database")

    print(f"Admin website integrity passed: {len(parser.ids)} unique IDs, {len(set(parser.icon_names))} SVG icon types.")


if __name__ == "__main__":
    main()

