// rzbal fork: direct-chat watcher. Detects a finished assistant reply
// and approval cards in a direct muse.ai chat, reports via the
// MuseDirectWatch bridge. Inert if the bridge is absent.
//
// Hardened after a code audit of the first version (1.12.46):
// - A reply only counts when a generation episode was observed (stop
//   button visible, or the text grew in steps). A bare 2.5s of text
//   stability used to fire on mid-generation acks ("sebentar, lagi
//   dibuka...") while a tool/browser step was still running.
// - SPA navigation re-baselines silently: opening an old chat must
//   never ping as a fresh reply. Mid-stream URL changes still notify,
//   because the baseline holds the partial text and the finished text
//   hashes differently.
// - Message nodes are deduped to the outermost match and chrome
//   (nav/aside/header/footer/form) is excluded, mirroring group-poll.
(() => {
  if (window.__museDirectWatch) return;
  window.__museDirectWatch = true;
  const bridge = window.MuseDirectWatch;
  if (!bridge || typeof bridge.onEvent !== 'function') return;
  const ASST = '[data-message-author-role="assistant"], [data-role="assistant"], [data-testid*="assistant" i]';
  const STOP_SEL = 'button[aria-label*="Stop" i], button[aria-label*="停止"], button[data-testid*="stop" i]';
  const APPROVAL_RE = /^(allow|approve|allow once|approve once|allow this time|izinkan|setujui|允许|批准)$/i;
  let lastText = '';
  let prevLen = 0;
  let lastChangeAt = Date.now();
  let notifiedHash = '';
  let approvalActive = false;
  let baselined = false;
  let lastHref = '';
  let sawGenerating = false;
  let growthSteps = 0;

  function hash(s) {
    let h = 0;
    for (let i = 0; i < s.length; i++) { h = ((h << 5) - h + s.charCodeAt(i)) | 0; }
    return String(h) + ':' + s.length;
  }
  function isVis(el) {
    try { const r = el.getBoundingClientRect(); return r.width > 20 && r.height > 8; }
    catch (_) { return false; }
  }
  function isChrome(el) {
    try { return !!(el.closest && el.closest('nav, aside, header, footer, form')); }
    catch (_) { return false; }
  }
  let lastNodeEl = null;
  function lastAssistant() {
    let nodes;
    try { nodes = Array.from(document.querySelectorAll(ASST)); } catch (_) { return { el: null, text: '' }; }
    nodes = nodes.filter((el) => isVis(el) && !isChrome(el));
    // Outermost match only: a wrapper and its child can both match the
    // selector; the child's fragment must not pose as the reply.
    nodes = nodes.filter((el) => !nodes.some((o) => o !== el && o.contains && o.contains(el)));
    if (!nodes.length) return { el: null, text: '' };
    const last = nodes[nodes.length - 1];
    return { el: last, text: (last.innerText || last.textContent || '').trim() };
  }
  function generating() {
    let els;
    try { els = document.querySelectorAll(STOP_SEL); } catch (_) { return false; }
    for (const el of els) {
      if (isChrome(el)) continue;
      try { const r = el.getBoundingClientRect(); if (r.width > 0 && r.height > 0) return true; }
      catch (_) { }
    }
    const btns = document.querySelectorAll('button, [role="button"]');
    for (const b of btns) {
      const t = (b.innerText || b.getAttribute('aria-label') || b.getAttribute('title') || '').trim();
      if (/^(停止|停止生成|Stop|Stop generating)$/i.test(t) && isVis(b)) return true;
    }
    return false;
  }
  function approvalVisible() {
    const btns = document.querySelectorAll('button, [role="button"]');
    for (const b of btns) {
      const t = (b.innerText || b.textContent || '').trim();
      if (APPROVAL_RE.test(t)) {
        try { const r = b.getBoundingClientRect(); if (r.width > 0 && r.height > 0) return true; }
        catch (_) { }
      }
    }
    return false;
  }
  const ACK_RE = /(sebentar|lagi dibuka|lagi gw|working|browser|membuka|mengecek|tunggu|proses)/i;
  function stabilityNeeded(text) {
    // Acks ("sebentar, lagi dibuka...") can sit still while a tool
    // step runs without a stop button; give those a longer leash.
    return ACK_RE.test(text.slice(-160)) ? 4000 : 900;
  }
  function baseline(text, el) {
    baselined = true;
    lastNodeEl = el || null;
    lastText = text;
    prevLen = text.length;
    notifiedHash = hash(text);
    lastChangeAt = Date.now();
    sawGenerating = false;
    growthSteps = 0;
    approvalActive = approvalVisible();
  }
  function scan() {
    const href = (window.location && window.location.href) || '';
    if (href !== lastHref) {
      // SPA navigation (or first scan): whatever is on screen now is
      // history, not a fresh reply.
      lastHref = href;
      baselined = false;
    }
    const found = lastAssistant();
    const text = found.text;
    if (!baselined) { baseline(text, found.el); return; }
    // A brand-new assistant bubble is a generation episode by itself,
    // even when a fast reply never shows a stop button to a scan.
    if (found.el && lastNodeEl && found.el !== lastNodeEl) sawGenerating = true;
    if (found.el) lastNodeEl = found.el;
    if (generating()) {
      sawGenerating = true;
      lastChangeAt = Date.now();
    }
    if (text !== lastText) {
      if (text.length > prevLen && prevLen > 0) growthSteps++;
      prevLen = text.length;
      lastText = text;
      lastChangeAt = Date.now();
    } else if (text.length > 0 && Date.now() - lastChangeAt >= stabilityNeeded(text)) {
      const h = hash(text);
      if (h !== notifiedHash && (sawGenerating || growthSteps >= 2)) {
        notifiedHash = h;
        sawGenerating = false;
        growthSteps = 0;
        try { bridge.onEvent('reply', text.slice(0, 140)); } catch (_) { }
      }
    }
    const ap = approvalVisible();
    if (ap && !approvalActive) {
      approvalActive = true;
      try { bridge.onEvent('approval', ''); } catch (_) { }
    } else if (!ap) {
      approvalActive = false;
    }
  }
  let pending = false;
  const obs = new MutationObserver(() => {
    if (pending) return;
    pending = true;
    setTimeout(() => { pending = false; scan(); }, 120);
  });
  try {
    obs.observe(document.documentElement, { childList: true, subtree: true, characterData: true });
  } catch (_) { }
  setInterval(scan, 700);
  scan();
})();
