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
  event.waitUntil(self.registration.showNotification(title, {
    body,
    tag: "lifelink-security-event",
    renotify: false,
    icon: "/favicon.svg",
    badge: "/favicon.svg",
    data: { url: "/" },
  }));
});

self.addEventListener("notificationclick", event => {
  event.notification.close();
  event.waitUntil((async () => {
    const windows = await self.clients.matchAll({ type: "window", includeUncontrolled: true });
    for (const client of windows) {
      if (new URL(client.url).origin === self.location.origin) {
        await client.focus();
        if ("navigate" in client) await client.navigate("/#alerts");
        return;
      }
    }
    await self.clients.openWindow("/#alerts");
  })());
});
