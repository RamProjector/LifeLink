/* LifeLink inline SVG icon system.
 * Creates SVG nodes with the SVG DOM API; no HTML injection, icon fonts, or image assets.
 */
(() => {
  "use strict";
  const NS = "http://www.w3.org/2000/svg";
  const shapes = {
    lifelink: [["path",{d:"M9.2 14.8 7.4 16.6a3.6 3.6 0 0 1-5.1-5.1l4.1-4.1a3.6 3.6 0 0 1 5.1 0"}],["path",{d:"m14.8 9.2 1.8-1.8a3.6 3.6 0 0 1 5.1 5.1l-4.1 4.1a3.6 3.6 0 0 1-5.1 0"}],["path",{d:"m8.5 15.5 7-7"}]],
    dashboard: [["rect",{x:"3",y:"3",width:"8",height:"8",rx:"1.5"}],["rect",{x:"14",y:"3",width:"7",height:"5",rx:"1.5"}],["rect",{x:"14",y:"11",width:"7",height:"10",rx:"1.5"}],["rect",{x:"3",y:"14",width:"8",height:"7",rx:"1.5"}]],
    users: [["path",{d:"M16 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2"}],["circle",{cx:"10",cy:"7",r:"4"}],["path",{d:"M20 21v-2a4 4 0 0 0-3-3.87M16 3.13a4 4 0 0 1 0 7.75"}]],
    shieldAlert: [["path",{d:"M12 22s8-4 8-11V5l-8-3-8 3v6c0 7 8 11 8 11Z"}],["path",{d:"M12 8v4"}],["path",{d:"M12 16h.01"}]],
    monitor: [["rect",{x:"3",y:"4",width:"18",height:"13",rx:"2"}],["path",{d:"M8 21h8M12 17v4"}]],
    clipboard: [["rect",{x:"5",y:"4",width:"14",height:"17",rx:"2"}],["path",{d:"M9 4.5h6M9 9h6M9 13h6M9 17h3"}]],
    alert: [["path",{d:"m10.3 3.9-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.7-3.1l-8-14a2 2 0 0 0-3.4 0Z"}],["path",{d:"M12 9v4"}],["path",{d:"M12 17h.01"}]],
    refresh: [["path",{d:"M20 7v5h-5M4 17v-5h5"}],["path",{d:"M5.6 9A7 7 0 0 1 17.5 6L20 12M4 12l2.5 6A7 7 0 0 0 18.4 15"}]],
    logout: [["path",{d:"M10 17l5-5-5-5M15 12H3"}],["path",{d:"M12 3h6a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2h-6"}]],
    usersRound: [["path",{d:"M18 21a8 8 0 0 0-16 0"}],["circle",{cx:"10",cy:"8",r:"5"}],["path",{d:"M20 8v6M23 11h-6"}]],
    activity: [["path",{d:"M22 12h-4l-3 9L9 3l-3 9H2"}]],
    inbox: [["path",{d:"M4 4h16l2 11v5H2v-5L4 4Z"}],["path",{d:"M2 15h6l2 3h4l2-3h6"}]],
    shieldCheck: [["path",{d:"M12 22s8-4 8-11V5l-8-3-8 3v6c0 7 8 11 8 11Z"}],["path",{d:"m9 12 2 2 4-4"}]],
    search: [["circle",{cx:"11",cy:"11",r:"7"}],["path",{d:"m20 20-4-4"}]],
    chevronRight: [["path",{d:"m9 18 6-6-6-6"}]],
    chevronLeft: [["path",{d:"m15 18-6-6 6-6"}]],
    clock: [["circle",{cx:"12",cy:"12",r:"9"}],["path",{d:"M12 7v5l3 2"}]],
    check: [["path",{d:"m5 12 4 4L19 6"}]],
    info: [["circle",{cx:"12",cy:"12",r:"9"}],["path",{d:"M12 11v5M12 8h.01"}]],
    chart: [["path",{d:"M3 3v18h18"}],["path",{d:"M18 17V9M13 17V5M8 17v-3"}]],
    key: [["circle",{cx:"8",cy:"15",r:"5"}],["path",{d:"m21 2-9.6 9.6M15.5 7.5l3 3L22 7"}]],
    edit: [["path",{d:"M12 20h9"}],["path",{d:"M16.5 3.5a2.1 2.1 0 0 1 3 3L8 18l-4 1 1-4Z"}]],
    download: [["path",{d:"M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"}],["path",{d:"m7 10 5 5 5-5M12 15V3"}]],
    filter: [["path",{d:"M4 7h16M7 12h10M10 17h4"}]],
    analytics: [["path",{d:"M3 20h18"}],["rect",{x:"5",y:"11",width:"3",height:"6",rx:"1"}],["rect",{x:"11",y:"7",width:"3",height:"10",rx:"1"}],["rect",{x:"17",y:"4",width:"3",height:"13",rx:"1"}],["path",{d:"m5 8 5-3 4 1 5-4"}]],
    securityAlerts: [["path",{d:"M12 22s8-4 8-11V5l-8-3-8 3v6c0 7 8 11 8 11Z"}],["path",{d:"M5.5 12h3l1.4-2.3 2.1 4.6 1.5-2.3h5"}]],
    sessions: [["rect",{x:"3",y:"4",width:"15",height:"12",rx:"2"}],["path",{d:"M8 20h5M10.5 16v4"}],["circle",{cx:"18",cy:"17",r:"4"}],["path",{d:"M18 15v2l1.3 1"}]],
    audit: [["path",{d:"M7 3h8l4 4v14H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z"}],["path",{d:"M15 3v5h5M9 12h6M9 16h3"}],["path",{d:"m14 17 1.5 1.5L19 15"}]],
    systemErrors: [["path",{d:"m10.3 3.9-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.7-3.1l-8-14a2 2 0 0 0-3.4 0Z"}],["path",{d:"M12 9v4"}],["circle",{cx:"12",cy:"17",r:".7"}]],
    roles: [["path",{d:"M12 22s8-4 8-11V5l-8-3-8 3v6c0 7 8 11 8 11Z"}],["circle",{cx:"12",cy:"11",r:"2.3"}],["path",{d:"M12 13.5V17"}]],
    heartPulse: [["path",{d:"M20.8 8.8c0 5.2-8.8 11-8.8 11s-8.8-5.8-8.8-11A4.8 4.8 0 0 1 12 6.1a4.8 4.8 0 0 1 8.8 2.7Z"}],["path",{d:"M4.5 12h4l1.8-3.2 3.1 6.2 1.8-3H20"}]],
    droplet: [["path",{d:"M12 2.8S5.2 10 5.2 15.2a6.8 6.8 0 0 0 13.6 0C18.8 10 12 2.8 12 2.8Z"}],["path",{d:"M9 16.2a3.2 3.2 0 0 0 3.2 3.2"}]],
    mapPin: [["path",{d:"M20 10.2c0 5.2-8 11-8 11s-8-5.8-8-11a8 8 0 1 1 16 0Z"}],["circle",{cx:"12",cy:"10",r:"2.5"}]],
    calendar: [["rect",{x:"3",y:"5",width:"18",height:"16",rx:"2"}],["path",{d:"M16 3v4M8 3v4M3 10h18M8 14h.01M12 14h.01M16 14h.01M8 17h.01M12 17h.01"}]],
    bell: [["path",{d:"M18 9a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9"}],["path",{d:"M10 21h4"}]],
    mail: [["rect",{x:"3",y:"5",width:"18",height:"14",rx:"2"}],["path",{d:"m3 7 9 6 9-6"}]],
    lock: [["rect",{x:"4",y:"10",width:"16",height:"11",rx:"2"}],["path",{d:"M8 10V7a4 4 0 1 1 8 0v3M12 14v3"}]],
    database: [["ellipse",{cx:"12",cy:"5",rx:"8",ry:"3"}],["path",{d:"M4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"}]],
    server: [["rect",{x:"3",y:"3",width:"18",height:"8",rx:"2"}],["rect",{x:"3",y:"13",width:"18",height:"8",rx:"2"}],["path",{d:"M7 7h.01M7 17h.01M11 7h6M11 17h6"}]],
    fileText: [["path",{d:"M6 3h8l5 5v13H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Z"}],["path",{d:"M14 3v5h5M8 13h8M8 17h8"}]],
    user: [["circle",{cx:"12",cy:"8",r:"4"}],["path",{d:"M4 21a8 8 0 0 1 16 0"}]],
    plusCircle: [["circle",{cx:"12",cy:"12",r:"9"}],["path",{d:"M12 8v8M8 12h8"}]],
    arrowUpRight: [["path",{d:"M7 17 17 7M8 7h9v9"}]],
    chevronDown: [["path",{d:"m6 9 6 6 6-6"}]],
    settings: [["path",{d:"M12 8.2a3.8 3.8 0 1 0 0 7.6 3.8 3.8 0 0 0 0-7.6Z"}],["path",{d:"m19.4 13.5 1.1.9-1.1 1.9-1.4-.5a7.8 7.8 0 0 1-1.6.9l-.2 1.5h-2.2l-.3-1.5a7.8 7.8 0 0 1-1.7-.9l-1.4.5-1.1-1.9 1.1-.9a7.5 7.5 0 0 1 0-1.9l-1.1-.9 1.1-1.9 1.4.5a7.8 7.8 0 0 1 1.7-.9l.3-1.5h2.2l.2 1.5a7.8 7.8 0 0 1 1.6.9l1.4-.5 1.1 1.9-1.1.9a7.5 7.5 0 0 1 0 1.9Z"}]]
  };
  function hostLabel(className) {
    return className && className.startsWith("a11y:") ? className.slice(5) : "";
  }
  function create(name, size = 18, className = "") {
    const svg = document.createElementNS(NS, "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("width", String(size));
    svg.setAttribute("height", String(size));
    svg.setAttribute("fill", "none");
    svg.setAttribute("stroke", "currentColor");
    svg.setAttribute("stroke-width", "1.8");
    svg.setAttribute("stroke-linecap", "round");
    svg.setAttribute("stroke-linejoin", "round");
    const label = hostLabel(className);
    if (label) {
      svg.setAttribute("role", "img");
      svg.setAttribute("aria-label", label);
    } else {
      svg.setAttribute("aria-hidden", "true");
    }
    svg.setAttribute("focusable", "false");
    svg.setAttribute("shape-rendering", "geometricPrecision");
    if (className) svg.setAttribute("class", className);
    for (const [tag, attrs] of (shapes[name] || shapes.info)) {
      const node = document.createElementNS(NS, tag);
      for (const [key, value] of Object.entries(attrs)) node.setAttribute(key, value);
      svg.appendChild(node);
    }
    return svg;
  }
  function render(root = document) {
    root.querySelectorAll("[data-icon]").forEach((host) => {
      if (host.dataset.iconReady === "true") return;
      const name = host.dataset.icon;
      const size = Number(host.dataset.iconSize || 18);
      host.replaceChildren(create(name, Number.isFinite(size) ? size : 18, "ll-icon-svg"));
      host.dataset.iconReady = "true";
    });
  }
  window.LifeLinkIcons = Object.freeze({ create, render });
})();
