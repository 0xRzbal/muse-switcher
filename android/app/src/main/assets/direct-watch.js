// rzbal fork: direct-chat watcher. Detects a finished assistant reply
// and approval cards in a direct muse.ai chat, reports via the
// MuseDirectWatch bridge. Inert if the bridge is absent.
(() => {
  if (window.__museDirectWatch) return;
  window.__museDirectWatch = true;
  const bridge = window.MuseDirectWatch;
  if (!bridge || typeof bridge.onEvent !== 'function') return;
  const ASST = '[data-message-author-role="assistant"], [data-role="assistant"], [data-testid*="assistant" i]';
  const APPROVAL_RE = /^(allow|approve|allow once|approve once|izinkan|setujui)$/i;
  let lastText = '';
  let lastChangeAt = Date.now();
  let notifiedHash = '';
  let approvalActive = false;
  let baselined = false;

  function hash(s) {
    let h = 0;
    for (let i = 0; i < s.length; i++) { h = ((h << 5) - h + s.charCodeAt(i)) | 0; }
    return String(h) + ':' + s.length;
  }
  function lastAssistantText() {
    let nodes;
    try { nodes = Array.from(document.querySelectorAll(ASST)); } catch (_) { return ''; }
    nodes = nodes.filter((el) => {
      try { const r = el.getBoundingClientRect(); return r.width > 20 && r.height > 8; }
      catch (_) { return false; }
    });
    if (!nodes.length) return '';
    const last = nodes[nodes.length - 1];
    return (last.innerText || last.textContent || '').trim();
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
  function scan() {
    const text = lastAssistantText();
    if (!baselined) {
      baselined = true;
      lastText = text;
      notifiedHash = hash(text);
      approvalActive = approvalVisible();
      return;
    }
    if (text !== lastText) {
      lastText = text;
      lastChangeAt = Date.now();
    } else if (text.length > 0 && Date.now() - lastChangeAt >= 2500) {
      const h = hash(text);
      if (h !== notifiedHash) {
        notifiedHash = h;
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
    setTimeout(() => { pending = false; scan(); }, 500);
  });
  try {
    obs.observe(document.documentElement, { childList: true, subtree: true, characterData: true });
  } catch (_) { }
  setInterval(scan, 3000);
  scan();
})();
