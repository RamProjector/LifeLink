"use strict";

self.addEventListener("push", event => {
  let payload = {};
  try {
    payload = event.data ? event.data.json() : {};
  } catch {
    payload = {};
  }
  const title = typeof payload.title === "string" ? payload.title.slice(0, 80) : "LifeLink security event";
  const body = typeof payload.body === "string"
    ? payload.body.slice(0, 180)
    : "A new security event requires review in the Admin Console.";
  const sourceType = ["security_alert", "role_policy"].includes(payload.sourceType)
    ? payload.sourceType
    : null;
  const sourceId = typeof payload.sourceId === "string"
    && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(payload.sourceId)
    ? payload.sourceId
    : null;
  const hasStableSource = Boolean(sourceType && sourceId);
  const tag = hasStableSource
    ? `lifelink-security-event:${sourceType}:${sourceId}`
    : `lifelink-security-event:fallback:${Date.now()}:${Math.random().toString(36).slice(2)}`;
  event.waitUntil(self.registration.showNotification(title, {
    body,
    tag,
    renotify: !hasStableSource,
    icon: "/favicon.svg",
    badge: "/favicon.svg",
    data: { url: "/", sourceType, sourceId },
  }));
});

self.addEventListener("notificationclick", event => {
  event.notification.close();
  event.waitUntil((async () => {
    const windows = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    for (const client of windows) {
      if (new URL(client.url).origin === self.location.origin) {
        await client.focus();
        client.postMessage({ type: "OPEN_ALERTS" });
        return;
      }
    }
    await self.clients.openWindow("/#alerts");
  })());
});
