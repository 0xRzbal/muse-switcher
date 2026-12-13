// Auto-approve watcher, per-account opt-in (default OFF).
// Native code replaces __MUSE_AUTO_APPROVE_INITIAL__ with this account's
// setting and can flip window.__museAutoApprove live when the user
// toggles it. Same vetting rules as desktop; see comments inside.
(() => {
  try {
    if (location.protocol !== 'https:') return;
    if (window !== window.top) return;
    const host = (location.hostname || '').toLowerCase();
    if (host !== 'muse.ai' && !host.endsWith('.muse.ai')) return;
    if (window.__museAutoApproveInstalled) {
      window.__museAutoApprove = __MUSE_AUTO_APPROVE_INITIAL__;
      return;
    }
    window.__museAutoApproveInstalled = true;
    window.__museAutoApprove = __MUSE_AUTO_APPROVE_INITIAL__;
    // Auto-approve watcher (per-account opt-in, default OFF).
    // Native code sets window.__museAutoApprove for THIS account's page
    // only; every other account's page keeps it false and nothing here
    // ever clicks. The click rule is deliberately narrow — when in
    // doubt, do nothing and let the human decide:
    // - muse.ai top frame only;
    // - the button label is exactly a one-time "Allow" / "Approve"
    //   (never "Always allow", "Confirm", "Continue", "Authorize"...);
    // - it sits in a standard approval scope (dialog / permission /
    //   approval card, or a small inline tool-approval card) that also
    //   offers a Deny/Reject/Cancel button and reads like an approval
    //   request;
    // - the card text matches no danger rule (payment/purchase,
    //   sending mail/messages to people, deleting data, passwords /
    //   credentials / security changes, sign-out, invites, publishing,
    //   destructive shell commands, any currency amount...);
    // - the card contains no form fields (nothing to type into);
    // - rate caps: per-button cooldown plus at most 12 clicks/minute.
    // Every click is queued in __museAutoApproveLog as {at, label}
    // only — never card text — for the native audit log to drain.
    const BASE_DANGER_RE = /删除|移除|清空|注销|退出登录|退出账户|确认退出|支付|付款|购买|订阅|充值|转账|密码|更改邮箱|发送邮件|发送消息|邀请|发布|停用|封禁|格式化|覆盖|\bdelete\b|\bremove\b|\berase\b|\bwipe\b|\btrash\b|\bformat\b|\boverwrite\b|\blog ?out\b|\bsign ?out\b|\bdeactivate\b|\bpassword\b|\bpasscode\b|\bcredential|\bapi[ _-]?key\b|\bsecret\b|\baccess token\b|\btwo-factor\b|\b2fa\b|security settings|change (?:your )?email|\bpayment\b|\bpay now\b|\bpurchase\b|\bbuy\b|\bcheckout\b|\bbilling\b|\bsubscribe\b|\bsubscription\b|\bcharge\b|\bbank\b|credit card|debit card|send money|transfer money|\binvite\b|share with|\bpublish\b|post publicly|send (?:an? )?(?:email|message|sms|text message)\b|\bemail to\b|\bmessage to\b|\bwhatsapp\b|\btelegram\b|\brm\s+-|\bsudo\b|\bmkfs\b|\bdd\s+if=|[$€£¥]|\bRp\.?\s?\d|\b\d+(?:\.\d+)?\s?(?:usd|eur|idr)\b/i;
    const PROMPT_RE = /授权|审批|权限|批准|请求允许|请求执行|需要你的允许|需要您的允许|需要确认|等待确认|待确认|待批准|是否(?:允许|批准|授权|同意|继续)|要允许|你的助手想要|助手想要|approve|approval|authorize|permission|wants to|would like to|needs approval|waiting for (?:your )?(?:approval|confirmation)|confirm|allow\s+.{0,32}\bto\b/i;
    // Clickable labels: one-time allow/approve ONLY, exact match.
    const SINGLE_APPROVE_BTN_RE = /^(?:allow|allow once|allow this time|approve|approve once|允许|允许一次|仅允许一次|本次允许|批准)$/i;
    // Detection-only labels (pending-approval badge): broader on purpose.
    // Nothing in this list is ever auto-clicked unless it also matches
    // SINGLE_APPROVE_BTN_RE above.
    const APPROVE_BTN_RE = /^(?:(?:允许|本次允许|仅允许一次|始终允许|总是允许|批准|始终批准|确认)[^，。！？]{0,18}|同意(?:并继续)?|确认授权|确认允许|继续执行|(?:allow|always\s+allow|approve|always\s+approve|authorize|grant|confirm)(?:\s+[\w\s'-]{1,28})?)$/i;
    const REJECT_BTN_RE = /^(?:拒绝|不允许|不批准|取消|暂不|以后再说|deny|decline|reject|don't allow|do not allow|cancel|never)$/i;
    const clickedAt = new WeakMap();
    const clickTimes = [];
    const getLbl = (b) => ((b.innerText || b.textContent || b.getAttribute('aria-label') || '') + '').replace(/\s+/g, ' ').trim();
    const isDanger = (txt) => {
      if (BASE_DANGER_RE.test(txt)) return true;
      const extra = window.__museAutoApproveExtraDanger || '';
      return extra ? extra.split(/[,，\n]+/).map((w) => w.trim()).filter(Boolean).some((w) => txt.toLowerCase().includes(w.toLowerCase())) : false;
    };
    const isNotHidden = (el) => {
      if (!el || !el.isConnected) return false;
      try {
        const st = getComputedStyle(el);
        if (st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
      } catch (_) {}
      return true;
    };
    const isClickable = (b) => {
      if (!b || b.disabled || b.getAttribute('aria-disabled') === 'true' || !isNotHidden(b)) return false;
      const r = b.getBoundingClientRect();
      return r.width >= 20 && r.height >= 14;
    };
    // One approval scope -> the single vetted button, or null.
    const vetApprovalScope = (box, maxText) => {
      const txt = (box.innerText || box.textContent || '').trim();
      if (!txt || txt.length > maxText || !PROMPT_RE.test(txt) || isDanger(txt)) return null;
      // A card with fields is a form (credentials, amounts, recipients),
      // never a plain tool approval.
      if (box.querySelector('input, textarea, select, [contenteditable="true"]')) return null;
      const btns = Array.from(box.querySelectorAll('button, [role="button"]')).filter(isClickable);
      if (btns.length < 2 || btns.length > 6) return null;
      if (!btns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) return null;
      const singles = btns.filter((b) => SINGLE_APPROVE_BTN_RE.test(getLbl(b)));
      if (singles.length !== 1) return null;
      return singles[0];
    };
    const findApprovalTarget = () => {
      const host = (location.hostname || '').toLowerCase();
      if (location.protocol !== 'https:' || window !== window.top) return null;
      if (host !== 'muse.ai' && !host.endsWith('.muse.ai')) return null;
      const scopes = Array.from(document.querySelectorAll('[role="dialog"], [role="alertdialog"], [aria-modal="true"], dialog, [class*="permission" i], [class*="approval" i], [data-testid*="approval" i], [data-testid*="permission" i]'));
      for (const box of scopes) {
        const r = box.getBoundingClientRect();
        if (r.width < 120 || r.height < 40 || !isNotHidden(box)) continue;
        const hit = vetApprovalScope(box, 2500);
        if (hit) return hit;
      }
      // Inline tool-approval card in the chat stream: start from an
      // exact one-time Allow/Approve button and walk up to the smallest
      // ancestor that also holds a reject button. The ancestor must
      // still pass every vetting rule above, text cap included, so a
      // whole message quoting an approval can never qualify.
      const mainEl = document.querySelector('main, [role="main"]') || document.body;
      if (mainEl) {
        const singles = Array.from(mainEl.querySelectorAll('button, [role="button"]'))
          .filter((b) => isClickable(b) && SINGLE_APPROVE_BTN_RE.test(getLbl(b)));
        for (const btn of singles) {
          let parent = btn.parentElement;
          for (let depth = 0; depth < 5 && parent && parent !== mainEl && parent !== document.body; depth++) {
            const hit = vetApprovalScope(parent, 1500);
            if (hit === btn) return btn;
            if (hit) break;
            parent = parent.parentElement;
          }
        }
      }
      return null;
    };
    // Broader read-only detector for sidebar / macOS alerts: detects BOTH dialogs AND inline chat approval cards,
    // including sensitive/dangerous confirmations and background-hidden WebViews.
    const hasPendingApproval = () => {
      if (findApprovalTarget()) return true;
      const scopes = Array.from(document.querySelectorAll('[role="dialog"], [role="alertdialog"], [aria-modal="true"], dialog, [class*="permission" i], [class*="approval" i], [class*="confirm" i], [data-testid*="approval" i], [data-testid*="permission" i]'));
      for (const box of scopes) {
        if (!isNotHidden(box)) continue;
        const txt = (box.innerText || box.textContent || '').trim();
        if (!txt || txt.length > 3000 || !PROMPT_RE.test(txt)) continue;
        const btns = Array.from(box.querySelectorAll('button, [role="button"]')).filter((b) => !b.disabled && isNotHidden(b));
        if (btns.some((b) => APPROVE_BTN_RE.test(getLbl(b))) && btns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) {
          return true;
        }
      }
      // Inline approval card fallback inside main chat stream (e.g. tool call Allow/Deny buttons)
      const mainEl = document.querySelector('main, [role="main"]');
      if (mainEl) {
        const approveBtns = Array.from(mainEl.querySelectorAll('button, [role="button"]'))
          .filter((b) => !b.disabled && isNotHidden(b) && APPROVE_BTN_RE.test(getLbl(b)));
        for (const ab of approveBtns) {
          let parent = ab.parentElement;
          for (let depth = 0; depth < 4 && parent && parent !== mainEl; depth++) {
            const siblingBtns = Array.from(parent.querySelectorAll('button, [role="button"]')).filter((b) => !b.disabled && isNotHidden(b));
            if (siblingBtns.length <= 8 && siblingBtns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) {
              const ctxTxt = (parent.innerText || parent.textContent || '').trim();
              if (ctxTxt.length > 0 && ctxTxt.length <= 2200 && PROMPT_RE.test(ctxTxt)) {
                return true;
              }
            }
            parent = parent.parentElement;
          }
        }
      }
      return false;
    };
    window.__museFindAuthPrompt = findApprovalTarget;
    window.__museHasPendingApproval = hasPendingApproval;
    if (!Array.isArray(window.__museAutoApproveLog)) window.__museAutoApproveLog = [];
    window.__museAutoApproveDrainLog = () => window.__museAutoApproveLog.splice(0, window.__museAutoApproveLog.length);
    window.__museScanAutoApprove = () => {
      if (window.__museAutoApprove !== true) return false;
      const btn = findApprovalTarget();
      if (!btn) return false;
      const now = Date.now();
      const cd = Math.max(1500, Number(window.__museAutoApproveCooldownMs) || 4000);
      if (now - (clickedAt.get(btn) || 0) < cd) return false;
      while (clickTimes.length && now - clickTimes[0] > 60000) clickTimes.shift();
      if (clickTimes.length >= 12) return false;
      clickedAt.set(btn, now);
      clickTimes.push(now);
      btn.click();
      window.__museAutoApproveLog.push({ at: now, label: getLbl(btn) });
      if (window.__museAutoApproveLog.length > 100) window.__museAutoApproveLog.splice(0, window.__museAutoApproveLog.length - 100);
      return true;
    };
    setInterval(() => { try { if (window.__museAutoApprove === true) window.__museScanAutoApprove(); } catch (_) {} }, 1400);
  } catch (_) {}
})();
