// Auto-approve watcher, per-account opt-in (default OFF), three modes:
// OFF / Filtered / Full. Native code replaces the two placeholders with
// this account's setting and can flip window.__museAutoApprove /
// window.__museAutoApproveFull live when the user changes the mode.
// Identical script on iOS (embedded in WebViewManager.swift) and
// Android (assets/auto-approve.js); keep the two copies in sync.
(() => {
  try {
    if (location.protocol !== 'https:') return;
    if (window !== window.top) return;
    const host = (location.hostname || '').toLowerCase();
    if (host !== 'muse.ai' && !host.endsWith('.muse.ai')) return;
    if (window.__museAutoApproveInstalled) {
      window.__museAutoApprove = __MUSE_AUTO_APPROVE_INITIAL__;
      window.__museAutoApproveFull = __MUSE_AUTO_APPROVE_FULL__;
      return;
    }
    window.__museAutoApproveInstalled = true;
    window.__museAutoApprove = __MUSE_AUTO_APPROVE_INITIAL__;
    window.__museAutoApproveFull = __MUSE_AUTO_APPROVE_FULL__;
    // The click rule is deliberately narrow — when in doubt, do nothing
    // and let the human decide. Both modes:
    // - muse.ai top frame only;
    // - the button label is exactly a one-time "Allow" / "Approve", or
    //   exactly a publish action ("Post photo", "Post carousel",
    //   "Publish now", "Share", "Upload", 发布/发帖/上传/分享...) or an
    //   archive action ("Archive", "Archive items", 归档/封存...) on a
    //   card that clearly asks approval for that action (paired
    //   "Don't post"/"Don't archive"-style negative, approval wording,
    //   action context in the card text beyond the buttons themselves
    //   — see vetApprovalScope). Archive is reversible (unarchive),
    //   so it is Filtered-eligible like publishing; any actual delete
    //   wording on the card still blocks Filtered (see isDanger).
    //   An ordinary Post/Publish/Share button in a composer or page UI
    //   has none of that pairing and is never clicked, and neither is
    //   "Send". Never "Always allow" — a permanent grant is never
    //   auto-clicked, not even in Full — and never "Confirm",
    //   "Continue", "Authorize"...;
    // - it sits in a standard approval scope (dialog / permission /
    //   approval card, a "Needs review" sheet, or a small inline
    //   tool-approval card anywhere in the document, portals included)
    //   that also offers a Deny/Reject/Cancel button and reads like an
    //   approval request;
    // - the card contains no form fields (nothing to type into);
    // - rate caps: per-button cooldown plus at most 12 clicks/minute;
    // - every click is queued in __museAutoApproveLog as {at, label}
    //   only — never card text — for the native audit log to drain.
    // Filtered additionally refuses danger cards (see isDanger below):
    // payment/purchase, passwords/credentials/security, sign-out,
    // invites, sharing with people, sending email/messages to a person,
    // destructive shell commands, currency amounts, and cards whose
    // MAIN purpose is deleting. Publishing / posting / uploading /
    // scheduling content is NOT danger, and a delete/remove word in the
    // task description does not block a publish/upload card (the
    // WoopSocial media-upload card that says "then remove the content
    // folder" is exactly that case).
    // Full skips the danger check entirely: every standard one-time
    // Allow/Approve (or vetted publish-action) card is clicked
    // whatever the task — payment,
    // deleting and password cards included. The user picks Full
    // explicitly per account, with a warning; it is never the default
    // and an account that was simply ON before modes existed stays
    // Filtered.
    // Native code sets window.__museAutoApproveHidden = true only for a
    // page the user is NOT looking at (hidden watcher web view /
    // background service). Only then may the watcher open the global
    // Approvals panel / "Needs review" entry itself when no card is on
    // screen yet; a page on screen is never navigated or rearranged.
    const HARD_DANGER_RE = /注销|退出登录|退出账户|确认退出|支付|付款|购买|订阅|充值|转账|密码|更改邮箱|邀请|停用|封禁|格式化|覆盖|\bformat\b|\boverwrite\b|\blog ?out\b|\bsign ?out\b|\bdeactivate\b|\bpassword\b|\bpasscode\b|\bcredential|\bapi[ _-]?key\b|\bsecret\b|\baccess token\b|\btwo-factor\b|\b2fa\b|security settings|change (?:your )?email|\bpayment\b|\bpay now\b|\bpurchase\b|\bbuy\b|\bcheckout\b|\bbilling\b|\bsubscribe\b|\bsubscription\b|\bcharge\b|\bbank\b|credit card|debit card|send money|transfer money|\binvite\b|share with|\brm\s+-|\bsudo\b|\bmkfs\b|\bdd\s+if=|[$€£¥]|\bRp\.?\s?\d|\b\d+(?:\.\d+)?\s?(?:usd|eur|idr)\b/i;
    // Sending to a PERSON stays manual in Filtered, even inside a
    // publish task description.
    const SEND_PERSON_RE = /发送邮件|发送消息|send (?:an? )?(?:email|message|sms|text message|dm|direct message)\b|\bemail to\b|\bmessage to\b|\bdirect message\b/i;
    // Messaging platforms: a card about them is manual unless it is
    // publishing/posting content there (channel post etc.).
    const PLATFORM_SEND_RE = /\bwhatsapp\b|\btelegram\b/i;
    const DELETE_RE = /删除|移除|清空|\bdelete\b|\bremove\b|\berase\b|\bwipe\b|\btrash\b|\bpurge\b|\bdestroy\b/i;
    // Content publishing is the job these accounts run; never danger.
    const PUBLISH_RE = /发布|上传|帖子|发帖|\bpublish(?:ing|ed)?\b|\bpost(?:ing|ed)?\b|\bposts\b|\bupload(?:ing|ed|s)?\b|\bschedul(?:e|ing|ed)\b|media[_ ]uploads?|posts[_ ]create/i;
    // Publish-action approval cards ("Allow Strider to post this photo
    // on Instagram?" [Post photo] [Don't post]) label the affirmative
    // with the action, not "Allow". A publish label is only clickable
    // when the card text AROUND the buttons (button-label lines are
    // stripped before testing, so a button can never supply its own
    // justification) is publish/post/share/upload context — PUBLISH_RE
    // above deliberately stays share-free for the danger check, so
    // this context test has its own regex including share/分享.
    const PUBLISH_CONTEXT_RE = /发布|发帖|上传|分享|帖子|\bpublish(?:ing|ed)?\b|\bpost(?:ing|ed|s)?\b|\bupload(?:ing|ed|s)?\b|\bshar(?:e|ing|ed)\b/i;
    const ALLOW_TO_PUBLISH_RE = /\ballow\s+.{0,40}?\bto\s+(?:post|publish|share|upload)\b/i;
    // Archive-action cards ("Allow X to archive these items?"
    // [Archive Items] [Don't archive]) get the same treatment with
    // archive context. The prompt is stricter than publish: mere
    // archive-question phrasing ("Archive this post?", 确认归档)
    // does NOT qualify, so a regular in-app archive confirmation
    // dialog (Archive/Cancel, no approval wording) stays manual.
    const ARCHIVE_CONTEXT_RE = /归档|封存|\barchiv(?:e|es|ed|ing)\b/i;
    const ARCHIVE_PROMPT_RE = /授权|审批|权限|批准|请求允许|请求执行|允许[^，。！？]{0,24}(?:归档|封存)|需要你的允许|需要您的允许|等待确认|待确认|待批准|是否(?:允许|批准|授权|同意)|要允许|你的助手想要|助手想要|approve|approval|authorize|permission|needs review|pending approval|wants to|would like to|needs approval|waiting for (?:your )?(?:approval|confirmation)|allow\s+.{0,32}\bto\b/i;
    // A card whose main purpose is deleting: the request itself says
    // "allow X to delete/remove ...", or the MCP tool name is a delete
    // tool (files_delete, delete_file, ...). A delete word buried in a
    // publish/upload task description matches neither.
    const DELETE_PRIMARY_RE = /\ballow\s+.{0,40}?\bto\s+(?:delete|remove|erase|wipe|trash|purge|destroy)\b|(?:^|[\s:：])(?:delete|remove|erase|wipe|trash|purge)_[a-z]|[a-z]_(?:delete|remove|erase|wipe|trash|purge)(?:\b|_)/i;
    const PROMPT_RE = /授权|审批|权限|批准|请求允许|请求执行|需要你的允许|需要您的允许|需要确认|等待确认|待确认|待批准|是否(?:允许|批准|授权|同意|继续)|要允许|你的助手想要|助手想要|approve|approval|authorize|permission|needs review|pending approval|wants to|would like to|needs approval|waiting for (?:your )?(?:approval|confirmation)|confirm|allow\s+.{0,32}\bto\b/i;
    // Publish cards use a stricter prompt: bare "confirm" does not
    // qualify, so a regular "Confirm share?" dialog stays manual.
    const PUBLISH_PROMPT_RE = /授权|审批|权限|批准|请求允许|请求执行|允许[^，。！？]{0,24}(?:发布|发帖|上传|分享)|需要你的允许|需要您的允许|需要确认(?:发布|分享|上传|发帖)|等待确认|待确认|待批准|是否(?:允许|批准|授权|同意|继续|发布|分享|上传|发帖)|确认(?:发布|分享|上传|发帖)|要允许|你的助手想要|助手想要|approve|approval|authorize|permission|needs review|pending approval|wants to|would like to|needs approval|waiting for (?:your )?(?:approval|confirmation)|allow\s+.{0,32}\bto\b/i;
    // Clickable labels, exact match only: one-time allow/approve, plus
    // publish actions (clickable ONLY inside a vetted publish-approval
    // card, see vetApprovalScope). "Always allow" is absent on purpose
    // and stays manual in Full too; "Send" is absent too.
    const SINGLE_APPROVE_BTN_RE = /^(?:allow|allow once|allow this time|approve|approve once|允许|允许一次|仅允许一次|本次允许|批准)$/i;
    // Closed verb x noun set, exact match: Post/Publish/Share/Upload
    // + carousel/story/reel/thread/tweet/photo(s)/video(s)/image(s),
    // plus the bare/now forms and Mandarin equivalents. No substring
    // or platform-suffix forms ("Post to Instagram" stays manual).
    const PUBLISH_BTN_RE = /^(?:post|post now|publish|publish now|publish post|share|share now|upload|upload now|(?:post|publish|share|upload) (?:carousel|story|reel|thread|tweet|photo|photos|video|videos|image|images)|发布|立即发布|发帖|上传|分享|(?:发布|上传|分享)(?:轮播图|轮播|快拍|故事|短视频|推文|图片|照片|视频)|发(?:推文|快拍|轮播图))$/i;
    // Archive labels, exact match only, clickable ONLY inside a
    // vetted archive-approval card (see vetApprovalScope); a bare
    // Archive button in the regular UI never qualifies.
    const ARCHIVE_BTN_RE = /^(?:archive(?: (?:item|items|post|posts|photo|photos|video|videos|story|stories|reel|reels|carousel|thread|tweet|image|images|media))?|(?:归档|封存)(?:帖子|图片|照片|视频|项目|内容|快拍|短视频|轮播图)?)$/i;
    // Detection-only labels (pending-approval badge): broader on purpose.
    // Nothing in this list is ever auto-clicked unless it also matches
    // SINGLE_APPROVE_BTN_RE above (publish labels are detected via
    // PUBLISH_BTN_RE + publish context instead, never via this list).
    const APPROVE_BTN_RE = /^(?:(?:允许|本次允许|仅允许一次|始终允许|总是允许|批准|始终批准|确认)[^，。！？]{0,18}|同意(?:并继续)?|确认授权|确认允许|继续执行|(?:allow|always\s+allow|approve|always\s+approve|authorize|grant|confirm)(?:\s+[\w\s'-]{1,28})?)$/i;
    // Paired negatives, including the publish-card forms ("Don't post"
    // and friends). A negative alone never clicks anything; it only
    // completes the approval-card shape vetApprovalScope requires.
    const REJECT_BTN_RE = /^(?:拒绝|不允许|不批准|取消|暂不|以后再说|不发布|不要发布|不发帖|不要发帖|不上传|不要上传|不分享|不要分享|不归档|不要归档|不封存|不要封存|deny|decline|reject|don['’]t allow|do not allow|don['’]t post|do not post|don['’]t publish|do not publish|don['’]t share|do not share|don['’]t upload|do not upload|don['’]t archive|do not archive|keep|keep item|keep items|keep post|keep posts|not now|cancel|never)$/i;
    const clickedAt = new WeakMap();
    const clickTimes = [];
    let lastPanelOpenAt = 0;
    const getLbl = (b) => ((b.textContent || b.getAttribute('aria-label') || '') + '').replace(/\s+/g, ' ').trim();
    // Publish context in the card text with button-label lines removed:
    // "Allow X to post this photo on Instagram?" qualifies from its
    // title, while a bare composer whose only publish words are its
    // own Post/Cancel buttons does not.
    const cardContext = (txt, btns) => {
      const labels = new Set((btns || []).map((b) => getLbl(b).toLowerCase()));
      return txt.split(/\n+/).map((line) => line.trim())
        .filter((line) => line && !labels.has(line.toLowerCase())).join('\n');
    };
    const hasPublishContext = (txt, btns) => {
      const ctx = cardContext(txt, btns);
      return PUBLISH_CONTEXT_RE.test(ctx) || ALLOW_TO_PUBLISH_RE.test(ctx);
    };
    const hasArchiveContext = (txt, btns) => ARCHIVE_CONTEXT_RE.test(cardContext(txt, btns));
    const isDanger = (txt, kind) => {
      // Full mode: no danger check at all (the exact-label, scope,
      // no-form, cooldown and rate-cap rules still apply).
      if (window.__museAutoApproveFull === true) return false;
      const extra = window.__museAutoApproveExtraDanger || '';
      if (extra && extra.split(/[,，\n]+/).map((w) => w.trim()).filter(Boolean)
          .some((w) => txt.toLowerCase().includes(w.toLowerCase()))) return true;
      if (HARD_DANGER_RE.test(txt)) return true;
      if (SEND_PERSON_RE.test(txt)) return true;
      if (kind === 'archive') {
        // Archiving hides content but is reversible (unarchive), so
        // it is Filtered-eligible like publishing, and a remove/移除
        // mention ("removed from your profile") is the hide mechanism
        // itself, not a veto. Any actual delete wording anywhere on
        // the card still blocks Filtered: pure-delete stays manual,
        // and an archive card that also deletes is not auto-clicked.
        if (/删除|清空|\bdelete[ds]?\b|\berase[ds]?\b|\bwipe[ds]?\b|\bpurge[ds]?\b|\bdestroy(?:s|ed)?\b|\btrash(?:es|ed)?\b/i.test(txt)) return true;
        if (PLATFORM_SEND_RE.test(txt)) return true;
        return false;
      }
      const publishing = PUBLISH_RE.test(txt);
      if (PLATFORM_SEND_RE.test(txt) && !publishing) return true;
      if (DELETE_RE.test(txt)) {
        if (DELETE_PRIMARY_RE.test(txt)) return true;
        // Delete word in the headline request (first sentence) with no
        // publish/upload in that same headline: deleting is the job.
        const head = txt.split(/[.!?。！？\n]/)[0].slice(0, 220);
        if (DELETE_RE.test(head) && !PUBLISH_RE.test(head)) return true;
        // Otherwise a delete/remove mention inside a publish/upload
        // task description does not block the card; with no publish
        // context at all it stays manual, as before.
        if (!publishing) return true;
      }
      return false;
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
      const txt = (box.textContent || '').trim();
      if (!txt || txt.length > maxText) return null;
      // A card with fields is a form (credentials, amounts, recipients),
      // never a plain tool approval — in Full mode too.
      if (box.querySelector('input, textarea, select, [contenteditable="true"]')) return null;
      const btns = Array.from(box.querySelectorAll('button, [role="button"]')).filter(isClickable);
      if (btns.length < 2 || btns.length > 8) return null;
      if (!btns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) return null;
      const singles = btns.filter((b) => SINGLE_APPROVE_BTN_RE.test(getLbl(b)));
      const publishes = btns.filter((b) => PUBLISH_BTN_RE.test(getLbl(b)));
      const archives = btns.filter((b) => ARCHIVE_BTN_RE.test(getLbl(b)));
      // Exactly one affirmative in total: Allow/Approve XOR one publish
      // action XOR one archive action. Two affirmatives (Allow + Post
      // photo, Post + Share, Archive + Allow...) are ambiguous and
      // stay manual.
      if (singles.length + publishes.length + archives.length !== 1) return null;
      // An Allow/Approve card whose request is archiving gets the same
      // Filtered danger rules as an Archive-labelled card, so the
      // label form is never stricter/looser than the Allow form.
      const kind = publishes.length === 1 ? 'publish' : archives.length === 1 ? 'archive'
        : (ARCHIVE_CONTEXT_RE.test(txt) && /\ballow\s+.{0,40}?\bto\s+archive\b/i.test(txt) ? 'archive' : 'single');
      if (isDanger(txt, kind)) return null;
      // A publish label additionally needs BOTH approval wording and
      // publish context in the card text around the buttons — not in
      // button labels, so an unrelated "Approvals" nav button caught
      // in a wide ancestor scope can never turn a composer Post/Cancel
      // pair into an approval card. (Paired negative + no form fields
      // were already required above for every card.)
      if (publishes.length === 1) {
        const ctx = cardContext(txt, btns);
        if (!PUBLISH_PROMPT_RE.test(ctx)) return null;
        if (!PUBLISH_CONTEXT_RE.test(ctx) && !ALLOW_TO_PUBLISH_RE.test(ctx)) return null;
      } else if (archives.length === 1) {
        // Same guards as publish: approval wording AND archive
        // context in the card text around the buttons (paired
        // negative + no form fields were required above), so a bare
        // Archive/Cancel pair in the regular UI never qualifies.
        const ctx = cardContext(txt, btns);
        if (!ARCHIVE_PROMPT_RE.test(ctx)) return null;
        if (!ARCHIVE_CONTEXT_RE.test(ctx)) return null;
      } else if (!PROMPT_RE.test(txt)) return null;
      return singles[0] || publishes[0] || archives[0];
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
      // Inline tool-approval card or "Needs review" sheet: start from an
      // exact one-time Allow/Approve (or publish-action) button
      // anywhere in the document
      // (chat stream, global Approvals panel, portal sheet at the end
      // of body — the old scan only looked inside <main>, so a sheet
      // rendered outside it was never even seen) and walk up to the
      // smallest ancestor that also holds a reject button. The ancestor
      // must still pass every vetting rule above, text cap included, so
      // a whole message quoting an approval can never qualify.
      const affirmatives = Array.from(document.querySelectorAll('button, [role="button"]'))
        .filter((b) => (SINGLE_APPROVE_BTN_RE.test(getLbl(b)) || PUBLISH_BTN_RE.test(getLbl(b)) || ARCHIVE_BTN_RE.test(getLbl(b)))
          && isClickable(b));
      for (const btn of affirmatives) {
        let parent = btn.parentElement;
        for (let depth = 0; depth < 8 && parent && parent !== document.body; depth++) {
          const hit = vetApprovalScope(parent, 2500);
          if (hit === btn) return btn;
          if (hit) break;
          parent = parent.parentElement;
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
        const txt = (box.textContent || '').trim();
        if (!txt || txt.length > 3000 || !PROMPT_RE.test(txt)) continue;
        const btns = Array.from(box.querySelectorAll('button, [role="button"]')).filter((b) => !b.disabled && isNotHidden(b));
        // A waiting publish card counts as pending too (same publish-
        // context guard as clicking, so a composer Post/Cancel pair in
        // a dialog-shaped box is not mistaken for an approval).
          const isApprove = (b) => APPROVE_BTN_RE.test(getLbl(b))
            || (PUBLISH_BTN_RE.test(getLbl(b)) && hasPublishContext(txt, btns))
          || (ARCHIVE_BTN_RE.test(getLbl(b)) && hasArchiveContext(txt, btns));
        if (btns.some(isApprove) && btns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) {
          return true;
        }
      }
      // Inline approval card fallback inside main chat stream (e.g. tool call Allow/Deny buttons)
      const mainEl = document.querySelector('main, [role="main"]');
      if (mainEl) {
        const approveBtns = Array.from(mainEl.querySelectorAll('button, [role="button"]'))
          .filter((b) => !b.disabled && isNotHidden(b)
            && (APPROVE_BTN_RE.test(getLbl(b)) || PUBLISH_BTN_RE.test(getLbl(b)) || ARCHIVE_BTN_RE.test(getLbl(b))));
        for (const ab of approveBtns) {
          let parent = ab.parentElement;
          for (let depth = 0; depth < 4 && parent && parent !== mainEl; depth++) {
            const siblingBtns = Array.from(parent.querySelectorAll('button, [role="button"]')).filter((b) => !b.disabled && isNotHidden(b));
            if (siblingBtns.length <= 8 && siblingBtns.some((b) => REJECT_BTN_RE.test(getLbl(b)))) {
              const ctxTxt = (parent.textContent || '').trim();
              const abLbl = getLbl(ab);
              const promptOk = ARCHIVE_BTN_RE.test(abLbl) ? ARCHIVE_PROMPT_RE.test(ctxTxt) : PROMPT_RE.test(ctxTxt);
              const ctxOk = PUBLISH_BTN_RE.test(abLbl) ? hasPublishContext(ctxTxt, siblingBtns)
                : ARCHIVE_BTN_RE.test(abLbl) ? hasArchiveContext(ctxTxt, siblingBtns) : true;
              if (ctxTxt.length > 0 && ctxTxt.length <= 2200 && promptOk && ctxOk) {
                return true;
              }
            }
            parent = parent.parentElement;
          }
        }
      }
      return false;
    };
    // Hidden watcher page only (native sets __museAutoApproveHidden):
    // when no vetted card is on screen and no (blocked/manual) card is
    // already showing, open the global Approvals panel / "Needs review"
    // entry so the pending card renders. At most once per 15s, and
    // never on a page the user is looking at.
    const maybeOpenApprovalsPanel = () => {
      const now = Date.now();
      if (now - lastPanelOpenAt < 15000) return false;
      if (hasPendingApproval()) return false;
      const cands = Array.from(document.querySelectorAll('button, [role="button"], a'))
        .filter((b) => isClickable(b));
      const target = cands.find((b) => {
        const lbl = getLbl(b);
        const aria = b.getAttribute('aria-label') || '';
        if (SINGLE_APPROVE_BTN_RE.test(lbl) || PUBLISH_BTN_RE.test(lbl) || ARCHIVE_BTN_RE.test(lbl) || REJECT_BTN_RE.test(lbl)) return false;
        if (/^(?:approvals?|needs review|pending approvals?|review approvals?)\b/i.test(lbl)
          || /\bapprovals?\b/i.test(aria)) return true;
        // rzbal (1.12.73): muse.ai's inline approval entry is a plain
        // "Review" button; the Allow card only renders after it is
        // clicked. On visible pages the panel opener used to be
        // disabled, so bal had to click Review by hand before
        // auto-approve could act. Click Review only when approval
        // wording surrounds it.
        if (/^review\b/i.test(lbl)) {
          let node = b;
          for (let i = 0; i < 5 && node; i++) {
            const t = (node.textContent || '').replace(/\s+/g, ' ');
            if (PROMPT_RE.test(t)) return true;
            node = node.parentElement;
          }
        }
        return false;
      });
      if (!target) return false;
      lastPanelOpenAt = now;
      target.click();
      return true;
    };
    window.__museFindAuthPrompt = findApprovalTarget;
    window.__museHasPendingApproval = hasPendingApproval;
    if (!Array.isArray(window.__museAutoApproveLog)) window.__museAutoApproveLog = [];
    window.__museAutoApproveDrainLog = () => window.__museAutoApproveLog.splice(0, window.__museAutoApproveLog.length);
    // Cheap gate (rzbal perf pass): label-only sweep first. The full
    // vetting reads layout (computed style / rects) and used to run
    // every 1.4s over the whole chat DOM — that was the visible lag.
    const quickGate = () => {
      const btns = document.querySelectorAll('button, [role="button"]');
      for (const b of btns) {
        const l = getLbl(b);
        if (SINGLE_APPROVE_BTN_RE.test(l) || PUBLISH_BTN_RE.test(l) || ARCHIVE_BTN_RE.test(l)) return true;
        if (/^(?:review|needs review|pending approvals?|review approvals?|approvals?)\b/i.test(l)) return true;
      }
      return false;
    };
    window.__museScanAutoApprove = () => {
      if (window.__museAutoApprove !== true) return false;
      if (!quickGate()) {
        try { maybeOpenApprovalsPanel(); } catch (_) {}
        return false;
      }
      const btn = findApprovalTarget();
      if (!btn) {
        try { maybeOpenApprovalsPanel(); } catch (_) {}
        return false;
      }
      const now = Date.now();
      const cd = Math.max(1500, Number(window.__museAutoApproveCooldownMs) || 4000);
      if (now - (clickedAt.get(btn) || 0) < cd) return false;
      while (clickTimes.length && now - clickTimes[0] > 60000) clickTimes.shift();
      if (clickTimes.length >= 12) return false;
      clickedAt.set(btn, now);
      clickTimes.push(now);
      btn.click();
      window.__museAutoApproveLog.push({
        at: now,
        label: getLbl(btn) + (window.__museAutoApproveFull === true ? ' (Full)' : ' (Filtered)')
      });
      if (window.__museAutoApproveLog.length > 100) window.__museAutoApproveLog.splice(0, window.__museAutoApproveLog.length - 100);
      return true;
    };
    setInterval(() => { try { if (window.__museAutoApprove === true) window.__museScanAutoApprove(); } catch (_) {} }, 3000);
  } catch (_) {}
})();
