(() => {
  try {
    const adapter = __MUSE_ADAPTER_JSON__;
    const jobId = __MUSE_JOB_JSON__;
    const promptText = __MUSE_PROMPT_JSON__;
    const host = (location.hostname || '').toLowerCase();
    const path = (location.pathname || '').toLowerCase();
    const isVis = (el, minW = 16, minH = 12) => {
      if (!el || !el.isConnected) return false;
      const r = el.getBoundingClientRect();
      if (r.width < minW || r.height < minH) return false;
      let cur = el;
      for (let d = 0; cur && cur.nodeType === 1 && d < 8; d++) {
        try {
          const st = getComputedStyle(cur);
          if (st.display === 'none' || st.visibility === 'hidden') return false;
          const op = parseFloat(st.opacity);
          if (!Number.isNaN(op) && op < 0.05) return false;
        } catch (_) {}
        cur = cur.parentElement;
      }
      return true;
    };

    if (window.__museAutoApprove === true && typeof window.__museScanAutoApprove === 'function') {
      if (window.__museScanAutoApprove()) return JSON.stringify({ ok: false, status: 'retry_soon', error: '' });
    }
    if ((typeof window.__museHasPendingApproval === 'function' && window.__museHasPendingApproval())
        || (typeof window.__museFindAuthPrompt === 'function' && window.__museFindAuthPrompt())) {
      return JSON.stringify({ ok: false, status: 'needs_auth', error: 'Detected an authorization confirmation on the page. Please go to that account\'s page and click Allow.' });
    }

    const loginInputs = document.querySelectorAll('input[type="password"], input[type="email"]');
    let hasLoginForm = false;
    for (const inp of loginInputs) { if (isVis(inp, 40, 18)) { hasLoginForm = true; break; } }

    const isUsableComposer = (el) => {
      if (!el || el.disabled || el.readOnly) return false;
      if (el.getAttribute('aria-disabled') === 'true') return false;
      if (el.getAttribute('contenteditable') === 'false') return false;
      const type = (el.getAttribute('type') || '').toLowerCase();
      if (type === 'hidden' || type === 'password' || type === 'email' || type === 'search') return false;
      const ph = ((el.getAttribute('placeholder') || el.getAttribute('aria-label') || '') + '').toLowerCase();
      if (/\b(search|filter)\b|搜索|筛选/.test(ph)) return false;
      return isVis(el, 80, 16);
    };

    let composer = null;
    for (const sel of (adapter.composerSelectors || [])) {
      if (!sel) continue;
      try {
        const matched = Array.from(document.querySelectorAll(sel)).filter(isUsableComposer);
        if (matched.length > 0) {
          matched.sort((a, b) => b.getBoundingClientRect().bottom - a.getBoundingClientRect().bottom);
          composer = matched[0];
          break;
        }
      } catch (_) {}
    }
    if (!composer) {
      const candidates = Array.from(document.querySelectorAll('textarea, [contenteditable="true"], [role="textbox"]'))
        .filter((el) => isUsableComposer(el) && isVis(el, 100, 16));
      candidates.sort((a, b) => {
        const score = (el) => {
          let s = el.getBoundingClientRect().bottom;
          if (el.closest('form')) s += 400;
          if (el.tagName === 'TEXTAREA' || el.id === 'prompt-textarea') s += 120;
          return s;
        };
        return score(b) - score(a);
      });
      composer = candidates[0] || null;
    }

    if (!composer) {
      if ((window.__museAuthCheck && window.__museAuthCheck.status === 'invalid') || hasLoginForm || /^\/(login|signin|signup|auth)\b/.test(path)) {
        return JSON.stringify({ ok: false, status: 'logged_out', error: 'This account\'s sign-in has expired. Please go and sign in again.' });
      }
      const bodyTxt = (document.body && document.body.innerText) || '';
      const hasRetryBtn = Array.from(document.querySelectorAll('button, a, [role="button"]')).some((el) => {
        if (!isVis(el, 16, 12)) return false;
        const label = ((el.innerText || el.getAttribute('aria-label') || '') + '').trim();
        return /^(?:重试|Try again|退出|Log out)$/i.test(label);
      });
      if (/^\/blocked\b/.test(path) || (/(?:^|\n)\s*(?:出错了|Something went wrong|Application Error|应用出错)\s*(?:\n|$)/.test(bodyTxt) && hasRetryBtn)) {
        return JSON.stringify({ ok: false, status: 'page_error', error: 'This account\'s page has an error. Please check the proxy, or clear and sign in again.' });
      }
      return JSON.stringify({ ok: false, status: 'no_composer', error: 'No chat input found on the current page. Please switch to that account\'s page to check its sign-in status.' });
    }

    const resolveChatColumn = (comp) => {
      const winH = window.innerHeight || document.documentElement.clientHeight || 800;
      if (comp && comp.isConnected) {
        let cur = comp.parentElement;
        while (cur && cur !== document.body && cur !== document.documentElement) {
          const r = cur.getBoundingClientRect();
          if (r.height >= winH * 0.5 && r.width >= 220) return cur;
          cur = cur.parentElement;
        }
      }
      return document.querySelector('main, [role="main"]') || document.body;
    };
    const resolveComposerBar = (comp, col) => {
      const winH = window.innerHeight || document.documentElement.clientHeight || 800;
      if (!comp || !comp.isConnected) return null;
      let bar = comp;
      let cur = comp.parentElement;
      while (cur && cur !== col && cur !== document.body) {
        const r = cur.getBoundingClientRect();
        if (r.height >= winH * 0.36) break;
        bar = cur;
        cur = cur.parentElement;
      }
      return bar;
    };

    const chatCol = resolveChatColumn(composer);
    const composerBar = resolveComposerBar(composer, chatCol);
    const colRect = chatCol.getBoundingClientRect();

    const adapterAsst = Array.isArray(adapter.assistantMessageSelectors) ? adapter.assistantMessageSelectors.filter(Boolean) : [];
    const baseMsgSelector = '[data-message-author-role], [data-role], [data-testid="message-bubble"], [data-testid="message-text"], [data-testid*="assistant" i], [data-testid*="response" i], [data-testid*="turn" i], article, [class*="markdown" i], [class*="prose" i]';
    const msgSelector = adapterAsst.length ? adapterAsst.join(', ') + ', ' + baseMsgSelector : baseMsgSelector;
    const isExcludedContainer = (el) => Boolean((composerBar && composerBar.contains(el)) || (el.closest && el.closest('nav, aside, header, footer, form')));
    const isMessageWrapper = (el) => {
      const tid = (el.getAttribute('data-testid') || '').toLowerCase();
      if (/list|container|scroll|wrapper|feed|history|timestamp|time|date|header|footer|avatar/.test(tid)) return true;
      const nested = el.querySelectorAll('[data-message-author-role], [data-role], [data-testid="message-bubble"], [data-testid="message-text"], article').length;
      return nested > 1;
    };
    const extractCleanText = (rootNode, skipChrome) => {
      if (!rootNode) return '';
      const skipSel = skipChrome
        ? 'nav, aside, header, footer, form, button, script, style, time, svg, noscript, template, [hidden], [aria-hidden="true"]'
        : 'script, style, time, svg, noscript, template, [hidden], [aria-hidden="true"]';
      const blockSel = 'p, div, li, tr, h1, h2, h3, h4, h5, h6, pre, blockquote, article, section';
      const parts = [];
      let lastBlk = null;
      try {
        const walker = document.createTreeWalker(rootNode, 4);
        let n;
        while ((n = walker.nextNode())) {
          const v = n.nodeValue;
          if (!v || !v.trim()) continue;
          const p = n.parentElement;
          if (!p || (skipChrome && composerBar && composerBar.contains(p)) || (p.closest && p.closest(skipSel))) continue;
          const blk = (p.closest && p.closest(blockSel)) || p;
          if (parts.length > 0 && blk !== lastBlk) parts.push('\n');
          parts.push(v.trim());
          lastBlk = blk;
        }
      } catch (_) {}
      return parts.join('').replace(/\n{3,}/g, '\n\n').trim();
    };
    const getNodeText = (el) => {
      if (!el) return '';
      const t = (el.innerText || '').trim();
      return t || extractCleanText(el, false);
    };
    const getSearchRoot = () => {
      for (const sel of (adapter.messageListSelectors || [])) {
        if (!sel || sel === 'main') continue;
        try {
          const el = chatCol.querySelector(sel);
          if (el && el.getBoundingClientRect().height > 10) return el;
        } catch (_) {}
      }
      return chatCol.querySelector('[data-testid="message-list"], [data-testid*="chat-messages" i], [data-testid*="message-feed" i]') || chatCol;
    };
    const collectBaseline = () => {
      const sRoot = getSearchRoot();
      const texts = [];
      const els = [];
      let list = [];
      try { list = sRoot.querySelectorAll(msgSelector); } catch (_) { list = sRoot.querySelectorAll(baseMsgSelector); }
      for (const el of list) {
        if (isExcludedContainer(el) || isMessageWrapper(el)) continue;
        if (!isVis(el, 20, 12)) continue;
        els.push(el);
        const txt = getNodeText(el);
        if (txt) texts.push(txt);
      }
      return { texts, els };
    };

    const baselineInfo = collectBaseline();
    const baselineBlocks = baselineInfo.texts;
    const baselineMainText = extractCleanText(getSearchRoot(), true);
    const normWs = (s) => (s || '').replace(/\s+/g, ' ').trim();
    const stripBaselineTail = (raw) => {
      let s = (raw || '').trim();
      for (let k = 0; k < 6; k++) {
        const next = s.replace(/(?:\r?\n|\s|^)(?:\d{1,2}:\d{2}|Muse|已阅读|已发送|已连接|空闲中|复制|Copy|消息|检查下载)$/i, '').trim();
        if (next === s) break;
        s = next;
      }
      return s;
    };
    const baselineCleanSet = new Set();
    for (const bt of baselineBlocks) { const c = stripBaselineTail(bt); if (c) baselineCleanSet.add(c); }
    for (const ln of baselineMainText.split(/\r?\n/)) { const c = stripBaselineTail(ln); if (c) baselineCleanSet.add(c); }
    const sRoot = getSearchRoot();
    const baselineDomEls = new WeakSet();
    try { for (const el of sRoot.querySelectorAll('*')) baselineDomEls.add(el); } catch (_) {}
    let lastBaselineEl = baselineInfo.els.length > 0 ? baselineInfo.els[baselineInfo.els.length - 1] : null;
    if (!lastBaselineEl && sRoot) {
      try {
        const allRootEls = Array.from(sRoot.querySelectorAll('*'));
        for (let i = allRootEls.length - 1; i >= 0; i--) {
          const el = allRootEls[i];
          if (!el || isExcludedContainer(el) || el.children.length > 0) continue;
          if (!isVis(el, 8, 8)) continue;
          if ((el.textContent || '').trim()) { lastBaselineEl = el; break; }
        }
      } catch (_) {}
    }
    const baselineMainNorm = normWs(baselineMainText);
    const baselineBlockNorms = baselineBlocks.map((bt) => normWs(stripBaselineTail(bt))).filter((s) => s.length >= 8);
    const lines = promptText.split('\n').map((l) => l.trim()).filter(Boolean);
    const isFooterLine = (l) => l.includes('do not repeat the bracketed headings above') || l.includes('不要复述上方方括号标题') || l.includes('不要重复上方协议标签') || l.includes('不要重复以上协议标签');
    const promptNeedle = (lines.length >= 2 && isFooterLine(lines[lines.length - 1]))
      ? lines[lines.length - 2]
      : (lines.length > 0 ? lines[lines.length - 1] : promptText.trim());
    const headCandidates = lines.filter((l) => !/^\[[^\]]{1,24}\]$/.test(l) && !isFooterLine(l));
    const headPick = headCandidates.find((l) => {
      const n40 = normWs(l).slice(0, 40);
      return n40 && (!baselineMainNorm || !baselineMainNorm.includes(n40));
    }) || headCandidates[0] || '';
    const promptHead = headPick.slice(0, 48);
    const endMarker = '(Please answer the "Current question" directly; do not repeat the bracketed headings above.)';
    const baselineMarkerCount = baselineMainText ? (baselineMainText.split(endMarker).length - 1) : 0;
    const baselineNeedleCount = (baselineMainText && promptNeedle) ? (baselineMainText.split(promptNeedle).length - 1) : 0;
    const baselineHeadCount = (baselineMainText && promptHead) ? (baselineMainText.split(promptHead).length - 1) : 0;
    const busyRe = /Researching\s+\w+|Searching\s+for\b|正在搜索|正在联网搜索|正在检索|正在读取|正在解析|正在加载|正在生成|正在处理|努力思考中|努力工作中/gi;
    const baselineBodyBusyCount = ((document.body && document.body.innerText) ? (document.body.innerText.match(busyRe) || []).length : 0);

    if (window.__museNet) { window.__museNet.esText = ''; window.__museNet.wsText = ''; }
    window.__museGroupJobs = window.__museGroupJobs || {};
    if (window.__museGroupJobs[jobId] && window.__museGroupJobs[jobId].observer) {
      try { window.__museGroupJobs[jobId].observer.disconnect(); } catch (_) {}
    }
    const jobRec = {
      jobId, host, composerEl: composer,
      chatColRect: { left: colRect.left, right: colRect.right, width: colRect.width },
      promptText, promptNeedle, promptHead,
      baselineCount: baselineBlocks.length,
      baselineSet: new Set(baselineBlocks.map((t) => t.slice(0, 220))),
      baselineExact: new Set(baselineBlocks),
      baselineCleanSet,
      baselineEls: new Set(baselineInfo.els),
      baselineDomEls,
      lastBaselineEl,
      baselineMainText, baselineMainNorm, baselineBlockNorms,
      baselineLines: new Set(baselineMainText.split(/\r?\n/).map((l) => l.trim()).filter(Boolean)),
      baselineMarkerCount, baselineNeedleCount, baselineHeadCount, baselineBodyBusyCount,
      netStartSeq: (window.__museNet && window.__museNet.seq) || 0,
      netStartAt: Date.now(), startedAt: Date.now(), lastDomMutAt: Date.now(),
      observer: null, lastText: '', lastChangedAt: Date.now()
    };
    try {
      if (typeof MutationObserver === 'function') {
        const obs = new MutationObserver(() => { jobRec.lastDomMutAt = Date.now(); });
        obs.observe(getSearchRoot(), { childList: true, subtree: true, characterData: true });
        jobRec.observer = obs;
      }
    } catch (_) {}
    window.__museGroupJobs[jobId] = jobRec;

    composer.focus();
    if (composer.tagName === 'TEXTAREA' || composer.tagName === 'INPUT') {
      const tracker = composer._valueTracker;
      if (tracker && typeof tracker.setValue === 'function') { try { tracker.setValue(''); } catch (_) {} }
      const proto = composer.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
      const desc = Object.getOwnPropertyDescriptor(proto, 'value');
      if (desc && typeof desc.set === 'function') desc.set.call(composer, promptText);
      else composer.value = promptText;
      try { composer.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: promptText })); } catch (_) {}
      composer.dispatchEvent(new Event('input', { bubbles: true }));
      composer.dispatchEvent(new Event('change', { bubbles: true }));
    } else {
      try {
        const sel = window.getSelection();
        if (sel) {
          sel.removeAllRanges();
          const range = document.createRange();
          range.selectNodeContents(composer);
          sel.addRange(range);
        }
        document.execCommand('insertText', false, promptText);
      } catch (_) {}
      if ((composer.innerText || '').trim() !== promptText.trim()) {
        composer.textContent = promptText;
        try { composer.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: promptText })); } catch (_) {}
        try { composer.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: promptText })); } catch (_) { composer.dispatchEvent(new Event('input', { bubbles: true })); }
      }
    }

    const isUsableSendBtn = (b) => {
      if (!b || b.disabled || b.getAttribute('aria-disabled') === 'true') return false;
      if (!isVis(b, 16, 16)) return false;
      const label = ((b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('title') || '') + ' ' + (b.getAttribute('data-testid') || '') + ' ' + (b.innerText || '')).trim().toLowerCase();
      if (/stop|停止|attach|upload|voice|mic|record|menu|上传|附件|附加|语音|录音|听写|dictat|模型/.test(label)) return false;
      return true;
    };
    const findSendBtn = (allowSvgFallback) => {
      const scopes = [];
      const form = composer.closest('form');
      if (form) scopes.push(form);
      let cur = composer.parentElement;
      for (let d = 0; cur && d < 6; d++) { if (!scopes.includes(cur)) scopes.push(cur); cur = cur.parentElement; }
      for (const sel of (adapter.sendButtonSelectors || [])) {
        if (!sel) continue;
        for (const scope of scopes) {
          try { for (const b of scope.querySelectorAll(sel)) { if (isUsableSendBtn(b)) return b; } } catch (_) {}
        }
        try { for (const b of document.querySelectorAll(sel)) { if (isUsableSendBtn(b)) return b; } } catch (_) {}
      }
      for (const scope of scopes) {
        for (const b of scope.querySelectorAll('button, [role="button"]')) {
          if (!isUsableSendBtn(b)) continue;
          const label = ((b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('title') || '') + ' ' + (b.getAttribute('data-testid') || '') + ' ' + (b.innerText || '')).trim().toLowerCase();
          if (b.getAttribute('type') === 'submit' || /send|submit|发送|提交|提问/.test(label)) return b;
        }
      }
      if (allowSvgFallback) {
        const near = composer.closest('form') || composer.parentElement?.parentElement || composer.parentElement;
        if (near) {
          const btns = Array.from(near.querySelectorAll('button, [role="button"]')).filter((b) => {
            if (!isUsableSendBtn(b)) return false;
            const label = ((b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('title') || '') + ' ' + (b.getAttribute('data-testid') || '') + ' ' + (b.innerText || '')).trim().toLowerCase();
            if (/plus|add|新建|历史/.test(label)) return false;
            return Boolean(b.querySelector('svg'));
          });
          if (btns.length > 0) return btns[btns.length - 1];
        }
      }
      return null;
    };
    const dispatchEnter = () => {
      try {
        composer.focus();
        ['keydown', 'keypress', 'keyup'].forEach((evType) => {
          composer.dispatchEvent(new KeyboardEvent(evType, { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true }));
        });
      } catch (_) {}
    };

    // rzbal: verify-and-repair submit. Some pages (heavy chats)
    // swallow the first insert/click: React never registers the
    // text, the send button stays disabled, and the prompt silently
    // never enters. Loop: ensure text present -> click enabled
    // send -> verify composer cleared -> re-insert + Enter -> click.
    const composerText = () => ((composer.value || composer.innerText || '') + '').trim();
    const ensureText = () => {
      if (composerText() === promptText.trim()) return;
      try {
        composer.focus();
        if (composer.tagName === 'TEXTAREA' || composer.tagName === 'INPUT') {
          const proto = composer.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
          const desc = Object.getOwnPropertyDescriptor(proto, 'value');
          if (desc && typeof desc.set === 'function') desc.set.call(composer, promptText);
          else composer.value = promptText;
          try { composer.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: promptText })); } catch (_) {}
        } else {
          const sel = window.getSelection();
          if (sel) { sel.removeAllRanges(); const r = document.createRange(); r.selectNodeContents(composer); sel.addRange(r); }
          document.execCommand('insertText', false, promptText);
          if (composerText() !== promptText.trim()) {
            composer.textContent = promptText;
            try { composer.dispatchEvent(new InputEvent('beforeinput', { bubbles: true, cancelable: true, inputType: 'insertText', data: promptText })); } catch (_) {}
            try { composer.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: promptText })); } catch (_) {}
          }
        }
      } catch (_) {}
    };
    const sentOk = () => {
      try {
        const curBlocks = collectBaseline().texts;
        if (curBlocks.length > baselineBlocks.length) return true;
        return composerText().length < Math.min(20, promptText.trim().length);
      } catch (_) { return false; }
    };
    let submitDone = false;
    const trySubmit = (attempt) => {
      try {
        if (submitDone) return;
        if (sentOk() && attempt > 0) { submitDone = true; return; }
        ensureText();
        const sendBtn = findSendBtn(attempt >= 3);
        if (sendBtn && !sendBtn.disabled && sendBtn.getAttribute('aria-disabled') !== 'true') {
          composer.focus();
          sendBtn.click();
        } else if (attempt % 2 === 1) {
          dispatchEnter();
        }
        if (attempt < 14) { setTimeout(() => trySubmit(attempt + 1), 350); return; }
        submitDone = true;
        dispatchEnter();
      } catch (_) {}
    };
    Promise.resolve().then(() => { setTimeout(() => trySubmit(0), 60); });
    return JSON.stringify({ ok: true, status: 'sent', error: '' });
  } catch (err) {
    return JSON.stringify({ ok: false, status: 'error', error: String(err && (err.message || err)) });
  }
})();
