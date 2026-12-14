// rzbal fork: direct-chat watcher v3. Detects a finished assistant
// reply and approval cards in a direct muse.ai chat, reports via
// the MuseDirectWatch bridge. Inert if the bridge is absent.
//
// v3 fixes (device test 14 Dec: short replies never pinged):
// - Episode gate now opens on assistant-node COUNT increase, not
//   only on element identity / growth steps. A one-render short
//   reply ("Tes masuk") used to fail every gate.
// - SPA href changes no longer blindly re-baseline while a
//   generation episode is active (new-chat URL swap mid-reply).
// - The installed flag is set only after the bridge is confirmed,
//   so an early injection without the bridge cannot kill the
//   watcher for the page's lifetime.
// - Diag events report node counts so Settings can show whether
//   the watcher is attached and seeing messages.
(() => {
  const bridge = window.MuseDirectWatch;
  if (!bridge || typeof bridge.onEvent !== 'function') return;
  if (window.__museDirectWatch) return;
  window.__museDirectWatch = true;
  const ASST = '[data-message-author-role="assistant"], [data-role="assistant"], [data-testid*="assistant" i]';
  const STOP_SEL = 'button[aria-label*="Stop" i], button[aria-label*="停止"], button[data-testid*="stop" i]';
  const APPROVAL_RE = /^(allow|approve|allow once|approve once|allow this time|izinkan|setujui|允许|批准)$/i;
  const ACK_RE = /(sebentar|lagi dibuka|lagi gw|working|browser|membuka|mengecek|tunggu|proses)/i;
  let lastText = '';
  let lastCount = 0;
  let lastChangeAt = Date.now();
  let notifiedHash = '';
  let approvalActive = false;
  let baselined = false;
  let lastHref = '';
  let episode = false;
  let lastDiagAt = 0;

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
  function assistantNodes() {
    let nodes;
    try { nodes = Array.from(document.querySelectorAll(ASST)); } catch (_) { return []; }
    nodes = nodes.filter((el) => isVis(el) && !isChrome(el));
    return nodes.filter((el) => !nodes.some((o) => o !== el && o.contains && o.contains(el)));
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
  function stabilityNeeded(text) {
    return ACK_RE.test(text.slice(-160)) ? 4000 : 900;
  }
  function diag(count) {
    const now = Date.now();
    if (now - lastDiagAt < 10000) return;
    lastDiagAt = now;
    try { bridge.onEvent('diag', String(count)); } catch (_) { }
  }
  function baseline(text, count) {
    baselined = true;
    lastText = text;
    lastCount = count;
    notifiedHash = hash(text);
    lastChangeAt = Date.now();
    episode = false;
    approvalActive = approvalVisible();
    lastDiagAt = 0;
    diag(count);
  }
  function scan() {
    const nodes = assistantNodes();
    const count = nodes.length;
    const last = count ? nodes[count - 1] : null;
    const text = last ? (last.innerText || last.textContent || '').trim() : '';
    const href = (window.location && window.location.href) || '';
    if (href !== lastHref) {
      const first = lastHref === '';
      lastHref = href;
      // Navigation re-baselines history — unless a reply episode is
      // live (new-chat URL swaps land mid-generation).
      if (first || !episode) { baseline(text, count); return; }
    }
    if (!baselined) { baseline(text, count); return; }
    diag(count);
    if (count > lastCount) episode = true;
    if (generating()) { episode = true; lastChangeAt = Date.now(); }
    if (text !== lastText) {
      if (text.length > 0) episode = true;
      lastText = text;
      lastChangeAt = Date.now();
    } else if (text.length > 0 && episode && Date.now() - lastChangeAt >= stabilityNeeded(text)) {
      const h = hash(text);
      if (h !== notifiedHash) {
        notifiedHash = h;
        episode = false;
        try { bridge.onEvent('reply', text.slice(0, 140)); } catch (_) { }
      } else {
        episode = false;
      }
    }
    lastCount = count;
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
