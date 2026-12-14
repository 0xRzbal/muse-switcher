// rzbal fork standby profile: keep browser-visible signals consistent
// with the account's relay exit (FR -> Europe/Paris, US -> New York,
// NL -> Amsterdam), and hide Muse's per-message "..." buttons without
// ever touching composer or chrome controls. The geo profile runs ONLY
// for relay accounts (__RZ_GEO__); Direct accounts keep their native
// signals so they match their real IP. Placeholders: __RZ_GEO__,
// __RZ_TZ__, __RZ_LAT__, __RZ_LNG__, __RZ_LANGS__ (JSON array literal).
(() => {
  try {
    if (window.__rzStandby) return;
    window.__rzStandby = true;
    const TZ = "__RZ_TZ__";
    const LAT = __RZ_LAT__;
    const LNG = __RZ_LNG__;
    const LANGS = __RZ_LANGS__;

    // Geo profile: relay exits only. Direct accounts skip this whole
    // block so timezone/geolocation/language stay native and consistent
    // with their real (Indonesian) IP.
    if (__RZ_GEO__) {
    // Language
    try {
      Object.defineProperty(navigator, "language", { get: () => "en-US" });
      Object.defineProperty(navigator, "languages", { get: () => LANGS.slice() });
      if (document.documentElement) document.documentElement.lang = "en-US";
    } catch (_) {}

    // Timezone: Intl + offset. Offset computed for the target zone.
    try {
      const tzOffset = (() => {
        const now = new Date();
        const parts = new Intl.DateTimeFormat("en-US", {
          timeZone: TZ, hour12: false,
          year: "numeric", month: "2-digit", day: "2-digit",
          hour: "2-digit", minute: "2-digit", second: "2-digit",
        }).formatToParts(now).reduce((a, p) => (a[p.type] = p.value, a), {});
        const asUTC = Date.UTC(+parts.year, +parts.month - 1, +parts.day,
          +parts.hour % 24, +parts.minute, +parts.second);
        return Math.round((now.getTime() - asUTC) / 60000);
      })();
      Date.prototype.getTimezoneOffset = function () { return tzOffset; };
      const OrigDTF = Intl.DateTimeFormat;
      function PatchedDTF(locales, options) {
        const opts = Object.assign({}, options || {});
        if (!opts.timeZone) opts.timeZone = TZ;
        return new OrigDTF(locales || "en-US", opts);
      }
      PatchedDTF.prototype = OrigDTF.prototype;
      PatchedDTF.supportedLocalesOf = OrigDTF.supportedLocalesOf.bind(OrigDTF);
      Intl.DateTimeFormat = PatchedDTF;
    } catch (_) {}

    // Geolocation
    try {
      const pos = {
        coords: {
          latitude: LAT, longitude: LNG, accuracy: 25,
          altitude: null, altitudeAccuracy: null, heading: null, speed: null,
        },
        timestamp: Date.now(),
      };
      const geo = {
        getCurrentPosition: (ok) => { if (ok) setTimeout(() => ok(pos), 0); },
        watchPosition: (ok) => { if (ok) setTimeout(() => ok(pos), 0); return 1; },
        clearWatch: () => {},
      };
      Object.defineProperty(navigator, "geolocation", { get: () => geo });
      if (navigator.permissions && navigator.permissions.query) {
        const origQuery = navigator.permissions.query.bind(navigator.permissions);
        navigator.permissions.query = (desc) =>
          desc && desc.name === "geolocation"
            ? Promise.resolve({ state: "granted", onchange: null })
            : origQuery(desc);
      }
    } catch (_) {}
    }

    // ---- Hide per-message "..." buttons (composer/chrome-safe) ----
    const style = document.createElement("style");
    style.textContent =
      '[class*="ellipsis" i],[class*="kebab" i]{display:none!important}';
    (document.head || document.documentElement).appendChild(style);

    const NEVER = /close|dismiss|cancel|back|send|stop|attach|voice|mic|record|expand|collapse|minimi|maximi/i;
    const DOTS_LABEL = /more|options|menu|actions|ellipsis|kebab/i;

    function labelOf(el) {
      return ((el.getAttribute("aria-label") || "") + " " +
        (el.getAttribute("title") || "")).trim();
    }
    function inComposer(el) {
      let n = el;
      for (let i = 0; i < 8 && n; i++, n = n.parentElement) {
        if (n.querySelector && n.querySelector(
          "textarea,[contenteditable='true'],[role='textbox']")) return true;
      }
      return false;
    }
    function inChrome(el) {
      return !!el.closest("header,nav,[role='tablist'],[role='tab'],[role='toolbar'],[role='banner']");
    }
    function looksLikeDots(el) {
      const lab = labelOf(el);
      if (NEVER.test(lab)) return false;
      if (DOTS_LABEL.test(lab)) return true;
      const svg = el.querySelector("svg");
      if (!svg) return (el.textContent || "").trim() === "..." ||
        (el.textContent || "").trim() === "…";
      const circles = svg.querySelectorAll("circle,ellipse").length;
      if (circles >= 2) return true;
      const shapes = svg.querySelectorAll("path,line,polyline,polygon,rect").length;
      return shapes === 0 && circles === 0;
    }

    const groups = new Map();
    function scan(root) {
      const btns = (root.querySelectorAll ? root.querySelectorAll("button") : []);
      btns.forEach((el) => {
        if (el.dataset.rzSeen) return;
        el.dataset.rzSeen = "1";
        if (inComposer(el) || inChrome(el) || !looksLikeDots(el)) return;
        const r = el.getBoundingClientRect();
        const svg = el.querySelector("svg");
        const sig = el.tagName + "|" + (el.className || "") + "|" +
          Math.round(r.width) + "x" + Math.round(r.height) + "|" +
          (svg ? svg.innerHTML.length : 0);
        if (!groups.has(sig)) groups.set(sig, []);
        const g = groups.get(sig);
        g.push(el);
        const live = g.filter((b) => b.isConnected);
        groups.set(sig, live);
        if (live.length >= 2) {
          live.forEach((b) => { b.style.display = "none"; });
        } else if (DOTS_LABEL.test(labelOf(el))) {
          el.style.display = "none";
        }
      });
    }
    let pending = false;
    function flush() {
      pending = false;
      try { scan(document); } catch (_) {}
    }
    const mo = new MutationObserver(() => {
      if (!pending) { pending = true; setTimeout(flush, 300); }
    });
    const start = () => {
      try {
        scan(document);
        mo.observe(document.body || document.documentElement,
          { childList: true, subtree: true });
      } catch (_) {}
    };
    if (document.body) start();
    else document.addEventListener("DOMContentLoaded", start);
  } catch (_) {}
})();
