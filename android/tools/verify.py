#!/usr/bin/env python3
"""Static verification without an Android SDK: XML/JSON parse, Kotlin
balance scan, manifest/dependency checks, JS syntax, and a Python mirror
of the pure logic (mentions, cookies, backup, JS-result decoding).
The mirror tests the ALGORITHMS as ported; CI compile is still the proof
for the Kotlin itself."""
import json, pathlib, re, subprocess, sys, xml.etree.ElementTree as ET
from datetime import datetime, timezone

ROOT = pathlib.Path(__file__).resolve().parent.parent
fails = []
def check(name, cond):
    print(("PASS " if cond else "FAIL ") + name)
    if not cond: fails.append(name)

# ---------- files / XML / JSON ----------
xmls = list(ROOT.rglob("*.xml"))
for x in xmls:
    try: ET.parse(x)
    except Exception as e: check(f"xml {x.name}: {e}", False)
check(f"{len(xmls)} XML files parse", True)
adapter = json.loads((ROOT/"app/src/main/assets/adapter.json").read_text())
check("adapter.json parses, 34 transient words", len(adapter["transientStatusWords"]) == 34)
man = (ROOT/"app/src/main/AndroidManifest.xml").read_text()
check("manifest: minimal permissions (INTERNET + opt-in background auto-approve + update install)",
      all(s in man for s in ("INTERNET", "FOREGROUND_SERVICE",
          "FOREGROUND_SERVICE_SPECIAL_USE", "POST_NOTIFICATIONS",
          "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
          "REQUEST_INSTALL_PACKAGES"))
      and man.count("uses-permission") == 6
      and ".AutoApproveService" in man
      and 'foregroundServiceType="specialUse"' in man)
check("manifest: launcher MainActivity, no backup", ".MainActivity" in man and 'allowBackup="false"' in man)
gradle = (ROOT/"app/build.gradle.kts").read_text()
check("universal APK: no abiFilters / ndk / splits",
      not re.search(r"abiFilters|ndk\s*\{|splits\s*\{", gradle))
check("version 1.7.9/40, min26 target35",
      all(s in gradle for s in ('versionName = "1.7.9"',"versionCode = 40","minSdk = 26","targetSdk = 35","compileSdk = 35")))
check("deps only webkit+coroutines", gradle.count("implementation(") == 2)

# ---------- JS syntax ----------
for js in sorted((ROOT/"app/src/main/assets").glob("*.js")):
    s = js.read_text()
    for k,v in {"__MUSE_ADAPTER_JSON__":json.dumps(adapter),"__MUSE_JOB_JSON__":'"job_1"',
                "__MUSE_PROMPT_JSON__":'"hi"',"__MUSE_ALIAS_JSON__":'"A"'}.items():
        s = s.replace(k,v)
    p = pathlib.Path("/tmp/_check.js"); p.write_text(s)
    r = subprocess.run(["node","--check",str(p)],capture_output=True,text=True)
    check(f"node --check {js.name}", r.returncode == 0)

# ---------- Kotlin balance scan ----------
def strip_kotlin(s):
    out=[]; i=0
    while i < len(s):
        if s.startswith("//",i): i = s.find("\n",i) if s.find("\n",i)>=0 else len(s)
        elif s.startswith("/*",i):
            d=1; i+=2
            while i<len(s) and d:
                if s.startswith("/*",i): d+=1; i+=2
                elif s.startswith("*/",i): d-=1; i+=2
                else: i+=1
        elif s.startswith('"""',i):
            j=s.find('"""',i+3); i = len(s) if j<0 else j+3
        elif s[i] in '"\'':
            q=s[i]; i+=1
            while i<len(s) and s[i]!=q:
                i += 2 if s[i]=="\\" else 1
            i+=1
        else: out.append(s[i]); i+=1
    return "".join(out)

kts = sorted(ROOT.rglob("*.kt")) + sorted(ROOT.rglob("*.kts"))
for k in kts:
    s = strip_kotlin(k.read_text())
    ok = all(s.count(a)==s.count(b) for a,b in [("{","}"),("(",")"),("[","]")])
    check(f"balance {k.name} ({s.count('{')} braces)", ok)
src = "\n".join(k.read_text() for k in kts if k.suffix==".kt")
check("no R.* references (programmatic UI)", not re.search(r"\bR\.(layout|id|string|drawable)\.", src))
check("no CookieManager.getInstance for accounts", "CookieManager.getInstance()" not in strip_kotlin(src))
check("no secrets / sample cookies", not re.search(r"(ghp_|github_pat_|-----BEGIN|sessionToken\s*=\s*\")", src))
for api in ["WebViewCompat.setProfile","ProfileStore.getInstance().getOrCreateProfile",
            "CookieManagerCompat.getCookieInfo","WebViewFeature.MULTI_PROFILE",
            "WebViewFeature.GET_COOKIE_INFO","addDocumentStartJavaScript","onRenderProcessGone",
            "deleteProfile","getCurrentWebViewPackage",
            "ProxyController.getInstance().setProxyOverride",
            "ProxyController.getInstance().clearProxyOverride",
            "WebViewFeature.PROXY_OVERRIDE","onReceivedHttpAuthRequest"]:
    check(f"API used: {api}", api in src)

# ---------- BUG 2: login stays in-app (host rule mirrors desktop verbatim) ----------
def is_in_app_host(h):
    h = (h or "").lower()
    if not h: return False
    return (h == "muse.ai" or h.endswith(".muse.ai")
        or h == "meta.com" or h.endswith(".meta.com")
        or h == "facebook.com" or h.endswith(".facebook.com")
        or "google.com" in h or "apple.com" in h)
for host, want in [
    ("muse.ai", True), ("www.muse.ai", True), ("accountscenter.meta.com", True),
    ("meta.com", True), ("facebook.com", True), ("www.facebook.com", True),
    ("accounts.google.com", True), ("appleid.apple.com", True),
    ("idmsa.apple.com", True), ("example.com", False), ("notmuse.ai", False),
    ("fakemeta.com", False), ("", False), (None, False),
    # desktop 'contains' rule, kept verbatim — do not 'fix' alone:
    ("evilgoogle.com", True), ("google.com.evil.com", True),
]:
    check(f"in-app host {host!r} -> {want}", is_in_app_host(host) == want)
check("WebViews: isInAppHost defined + used by shouldOverrideUrlLoading",
      "fun isInAppHost" in src and "isInAppHost(host)" in src)
check("WebViews: popups enabled + onCreateWindow + onCloseWindow",
      all(s in src for s in ("setSupportMultipleWindows(true)",
        "javaScriptCanOpenWindowsAutomatically = true",
        "override fun onCreateWindow", "override fun onCloseWindow",
        "WebView.WebViewTransport")))
check("setProfile call sites: account view + background service only",
      src.count("WebViewCompat.setProfile(") == 2)
check("WebViews: popup returns to muse.ai, non-auth ejected, popup closed",
      "popups[accountId] === view" in src and "closePopup(accountId)" in src)
check("MainActivity: popup overlay wired (layer + open/close callbacks)",
      all(s in src for s in ("popupLayer", "onPopupOpened", "onPopupClosed",
        "fun showPopup", "fun hidePopup")))

# ---------- Python mirror: mentions ----------
def is_alnum(c): return c is not None and ord(c)<128 and c.isalnum()
def parse_mentions(text, members):
    srt = sorted([m for m in members if m[1]], key=lambda m:-len(m[1]))
    ids=[]; chans=[]; all_=False; i=0
    while i < len(text):
        ch=text[i]
        if ch not in "@＠": i+=1; continue
        if i>0 and is_alnum(text[i-1]): i+=1; continue
        after=text[i+1:]; low=after.lower()
        if after.startswith(("全体成员","全体","所有人")) or (low.startswith("all") and not is_alnum(after[3] if len(after)>3 else None)):
            all_=True; i+=1; continue
        m=False
        for mid,name in srt:
            if low.startswith(name.lower()):
                if mid not in ids: ids.append(mid)
                i+=1+len(name); m=True; break
        if m: continue
        for c in ("muse","api","cli"):
            if low.startswith(c) and not is_alnum(after[len(c)] if len(after)>len(c) else None):
                if c not in chans: chans.append(c)
                i+=1+len(c); m=True; break
        if not m: i+=1
    return all_,ids,chans

M=[("1","Greg"),("2","Gregory Smith"),("3","Muse")]
check("mention @all", parse_mentions("@all hi",M)==(True,[],[]))
check("email is not a mention", parse_mentions("mail a@all.com",M)==(False,[],[]))
check("@alloy is a word", parse_mentions("@alloy",M)==(False,[],[]))
check("longest name with space wins", parse_mentions("@Gregory Smith look",M)[1]==["2"])
check("@Greg! reaches Greg", parse_mentions("@Greg! look",M)[1]==["1"])
check("member named Muse beats channel", parse_mentions("@Muse hi",M)==(False,["3"],[]))
check("@Muse channel when no such member", parse_mentions("@Muse hi",M[:2])==(False,[],["muse"]))
check("full-width ＠ + Mandarin all", parse_mentions("＠全体成员 hi",M)[0])
check("dedup + order", parse_mentions("@Greg @Gregory Smith @Greg",M)[1]==["1","2"])

def strip_mentions(text,names):
    aliases=sorted([n for n in names if n]+["全体成员","全体","所有人","all","muse","api","cli"],key=len,reverse=True)
    out=""; i=0
    while i<len(text):
        ch=text[i]
        if ch in "@＠" and not (i>0 and is_alnum(text[i-1])):
            after=text[i+1:]; low=after.lower()
            hit=next((a for a in aliases if low.startswith(a.lower())),None)
            if hit:
                i+=1+len(hit)
                while i<len(text) and text[i] in " \t、": i+=1
                continue
        out+=ch; i+=1
    c=out.strip(" \t\n\r，,、：:")
    return c or text.strip()
check("strip @all", strip_mentions("@all what is x?",["Greg"])=="what is x?")
check("strip keeps email", strip_mentions("mail a@all.com please",["Greg"])=="mail a@all.com please")
check("strip only-mention returns original", strip_mentions("@all",["Greg"])=="@all")
check("strip name+colon", strip_mentions("@Greg: hi",["Greg"])=="hi")

# ---------- mirror: cookies ----------
def parse_netscape(text):
    out=[]
    for raw in text.splitlines():
        line=raw.strip(); ho=False
        if line.startswith("#HttpOnly_"): ho=True; line=line[10:]
        if not line or line.startswith("#"): continue
        f=line.split()
        if len(f)<7: continue
        e=float(f[4]); e=e if e>0 else None
        out.append(dict(name=f[5],value=f[6],domain=f[0],path=f[2],expirationDate=e,
                        secure=f[3].upper()=="TRUE",httpOnly=ho,hostOnly=f[1].upper()!="TRUE",session=e is None))
    return out
ns=parse_netscape("# Netscape\n#HttpOnly_.muse.ai\tTRUE\t/\tTRUE\t1893456000\tsession\tEXAMPLE\nmuse.ai\tFALSE\t/api\tFALSE\t0\tpref\tx\n")
check("netscape HttpOnly kept", len(ns)==2 and ns[0]["httpOnly"] and ns[0]["secure"])
check("netscape 0 = session, hostOnly", ns[1]["session"] and ns[1]["hostOnly"] and ns[1]["expirationDate"] is None)
js=json.loads('[{"name":"a","value":"1","domain":".muse.ai","path":"/","secure":true,"httpOnly":true,"expirationDate":1893456000,"sameSite":"lax","hostOnly":false,"session":false}]')
check("json cookie shape", js[0]["sameSite"]=="lax")
def parse_raw(t):
    out=[]
    for p in t.split(";"):
        p=p.strip()
        if "=" in p and p.index("=")>0:
            n,v=p.split("=",1); out.append((n.strip(),v.strip()))
    return out
check("raw header, = in value", parse_raw("a=1; b=x=y")==[("a","1"),("b","x=y")])

def set_cookie(c):
    host_c=c["name"].startswith("__Host-"); ss=(c.get("sameSite") or "").lower()
    secure=c.get("secure") or host_c or c["name"].startswith("__Secure-") or ss=="none"
    path="/" if host_c else (c.get("path") or "/")
    host=c["domain"].lstrip(".") or "muse.ai"
    s=f'{c["name"]}={c["value"]}'
    if not host_c and c.get("hostOnly") is not True: s+=f'; Domain={c["domain"]}'
    s+=f'; Path={path}'
    if c.get("session") is not True and c.get("expirationDate"):
        s+="; Expires="+datetime.fromtimestamp(c["expirationDate"],timezone.utc).strftime("%a, %d %b %Y %H:%M:%S GMT")
    if secure: s+="; Secure"
    if c.get("httpOnly"): s+="; HttpOnly"
    if ss in ("lax","strict","none"): s+="; SameSite="+ss.capitalize()
    return f"https://{host}{path}",s
u,h=set_cookie(dict(name="__Host-auth",value="v",domain=".muse.ai",path="/api",secure=False,httpOnly=True,expirationDate=1893456000,sameSite="lax"))
check("__Host-: no Domain, Secure, Path=/", "Domain=" not in h and "; Secure" in h and "Path=/;" in h and u=="https://muse.ai/")
u,h=set_cookie(dict(name="s",value="v",domain=".muse.ai",path="/",secure=True,hostOnly=False,session=True))
check("domain cookie keeps Domain, session has no Expires", "Domain=.muse.ai" in h and "Expires" not in h)
u,h=set_cookie(dict(name="s",value="v",domain="muse.ai",path="/",hostOnly=True,session=True,sameSite="none"))
check("host-only no Domain; SameSite=None forces Secure", "Domain=" not in h and "; Secure" in h and "SameSite=None" in h)

def parse_set_cookie(header,host,now=1700000000.0):
    parts=[p.strip() for p in header.split(";") if p.strip()]
    n,v=parts[0].split("=",1); d=dict(name=n.strip(),value=v.strip(),domain=None,path="/",
        expirationDate=None,secure=False,httpOnly=False,sameSite=None)
    for a in parts[1:]:
        k,_,val=a.partition("="); k=k.strip().lower(); val=val.strip()
        if k=="domain": d["domain"]=val or None
        elif k=="path": d["path"]=val or "/"
        elif k=="secure": d["secure"]=True
        elif k=="httponly": d["httpOnly"]=True
        elif k=="samesite": d["sameSite"]=val.lower() or None
        elif k=="max-age": d["expirationDate"]=now+int(val)
        elif k=="expires" and d["expirationDate"] is None:
            d["expirationDate"]=datetime.strptime(val,"%a, %d %b %Y %H:%M:%S GMT").replace(tzinfo=timezone.utc).timestamp()
    d["hostOnly"]=d["domain"] is None; d["domain"]=d["domain"] or host; d["session"]=d["expirationDate"] is None
    return d
c=parse_set_cookie("__Host-auth=v; Path=/; Expires=Tue, 01 Jan 2030 00:00:00 GMT; Secure; HttpOnly; SameSite=Lax","muse.ai")
check("parse Set-Cookie round-trip", c["hostOnly"] and c["secure"] and c["httpOnly"] and c["sameSite"]=="lax" and c["expirationDate"]==1893456000)
c=parse_set_cookie("s=v; Domain=.muse.ai; Path=/api; Max-Age=3600","muse.ai")
check("parse Domain+Max-Age", not c["hostOnly"] and c["path"]=="/api" and c["expirationDate"]==1700003600)
# full build->parse round trip
orig=dict(name="session",value="EXAMPLE",domain=".muse.ai",path="/",secure=True,httpOnly=True,expirationDate=1893456000,sameSite="lax",hostOnly=False,session=False)
back=parse_set_cookie(set_cookie(orig)[1],"muse.ai")
check("build->parse identical fields", all(back[k]==orig[k] for k in orig))

# ---------- mirror: backup dedup + JS decode ----------
def import_backup(accounts,existing):
    names={a["name"].strip().lower() for a in existing}
    emails={a["email"].strip().lower() for a in existing if a.get("email")}
    added=[]; skipped=0
    for a in accounts:
        nk=a["name"].strip().lower(); ek=(a.get("email") or "").strip().lower() or None
        if nk in names or (ek and ek in emails): skipped+=1; continue
        names.add(nk);  emails.add(ek) if ek else None; added.append(a)
    return added,skipped
a,s=import_backup([{"name":" main "},{"name":"New","email":"X@Y.Z"},{"name":"Other","email":"x@y.z"},{"name":"Two"}],
                  [{"name":"Main","email":"m@x"}])
check("backup dedup name/email case+space", [x["name"] for x in a]==["New","Two"] and s==2)

def js_decode(raw):
    if raw is None: return None
    t=raw.strip()
    if t in ("","null","undefined"): return None
    try: return json.loads(t)
    except Exception: return None
check("evaluateJavascript string-in-string", js_decode(json.dumps('{"ok":true}'))=='{"ok":true}')
check("evaluateJavascript null/undefined", js_decode("null") is None and js_decode(None) is None)
check("evaluateJavascript boolean", js_decode("true") is True)
check("evaluateJavascript unicode+quotes", js_decode(json.dumps('a "b" 正在'))=='a "b" 正在')

# ---------- per-account proxy ----------
check("proxy: password encrypted via AndroidKeyStore, never plain in models",
      "ProxyPasswordCrypto" in src and "AndroidKeyStore" in src
      and "passwordCipher" in src)
cookie_logic = (ROOT/"app/src/main/java/com/fallahibagaskara/museswitcher/CookieLogic.kt").read_text()
check("proxy: plain cookie backup carries no proxy field",
      "proxy" not in cookie_logic.lower().split("exportbackup")[1].split("data class")[0])
check("proxy: auth answered only for the applied proxy host",
      "host.equals(settings.host, ignoreCase = true)" in src)
check("proxy: group permit serialises differing routes",
      "routeCompatible" in src and "prepareProxyFor(account)" in src)
check("proxy: no direct fallback rule added",
      "addDirect" not in src)

def valid_host(host):
    if ":" in host:
        return len(host) <= 45 and all(c in "0123456789abcdefABCDEF:." for c in host)
    if len(host) > 253: return False
    labels = host.split(".")
    for label in labels:
        if not label or len(label) > 63: return False
        if label.startswith("-") or label.endswith("-"): return False
        if not all(c.isalnum() and ord(c) < 128 or c in "-_" for c in label): return False
    if len(labels) == 4 and all(l.isdigit() for l in labels):
        return all(int(l) <= 255 for l in labels)
    return True

def parse_proxy(text):
    text = text.strip()
    if not text: return None
    if "://" in text:
        scheme, rest = text.split("://", 1)
        scheme = scheme.lower()
        typ = {"http": "http", "socks5": "socks5", "socks5h": "socks5", "socks": "socks5"}.get(scheme)
        if typ is None: return None
        rest = rest.split("/")[0].split("?")[0].split("#")[0]
        user = pw = None
        if "@" in rest:
            userinfo, rest = rest.rsplit("@", 1)
            if ":" not in userinfo: return None
            user, pw = userinfo.split(":", 1)
            user, pw = user or None, pw or None
            if (user is None) != (pw is None): return None
        if rest.startswith("["):
            close = rest.find("]")
            if close < 0 or not rest[close+1:].startswith(":"): return None
            host, port_s = rest[1:close], rest[close+2:]
        else:
            if ":" not in rest: return None
            host, port_s = rest.rsplit(":", 1)
        if not port_s.isdigit(): return None
        port = int(port_s)
        if not valid_host(host) or not (1 <= port <= 65535): return None
        return typ, host, port, user, pw
    if "@" in text:
        return parse_proxy("http://" + text)
    parts = text.split(":", 3)
    if len(parts) == 4 and parts[1].isdigit() and parts[2] and parts[3]:
        host, port = parts[0], int(parts[1])
        if not valid_host(host) or not (1 <= port <= 65535): return None
        return "http", host, port, parts[2], parts[3]
    return None

for raw, want in [
    ("http://user:pass@gate.example.com:8080", ("http","gate.example.com",8080,"user","pass")),
    ("socks5://gate.example.com:1080", ("socks5","gate.example.com",1080,None,None)),
    ("gate.example.com:8080:user:pass", ("http","gate.example.com",8080,"user","pass")),
    ("gate.example.com:8080:user:pa:ss", ("http","gate.example.com",8080,"user","pa:ss")),
    ("user:pass@203.0.113.10:3128", ("http","203.0.113.10",3128,"user","pass")),
    ("https://user:pass@gate.example.com:443", None),
    ("http://gate.example.com", None),
    ("http://gate.example.com:99999", None),
    ("http://999.1.1.1:8080", None),
    ("http://user@gate.example.com:8080", None),
    ("not a proxy", None),
    ("", None),
]:
    check(f"proxy parse {raw!r}", parse_proxy(raw) == want)
for host, want in [("gate.example.com",True),("203.0.113.10",True),("999.1.1.1",False),
                   ("-bad.com",False),("bad..com",False),("a_b.example.com",True),
                   ("::1",True),("host:8080",False),("http://x.com",False)]:
    check(f"proxy host {host!r} -> {want}", valid_host(host) == want)

# ---------- update check (GitHub Releases, once a day, silent) ----------
update_kt = (ROOT/"app/src/main/java/com/fallahibagaskara/museswitcher/UpdateCheck.kt").read_text()
check("update: public releases API, no token/cookies, direct connection",
      "https://api.github.com/repos/fallahibagaskara/muse-switcher/releases/latest" in update_kt
      and '"Authorization"' not in update_kt and '"Cookie"' not in update_kt
      and "openConnection() as HttpURLConnection" in update_kt
      and "ProxyController.getInstance" not in update_kt)
check("update: once-a-day cache + dismissed version + pending download in prefs",
      all(s in update_kt for s in ("KEY_LAST_CHECK", "CHECK_INTERVAL_MS",
          "KEY_DISMISSED_VERSION", "KEY_PENDING_DOWNLOAD_ID", "cachedInfo")))
check("update: install permission gate + settings + installer intent",
      all(s in src for s in ("canRequestPackageInstalls",
          "ACTION_MANAGE_UNKNOWN_APP_SOURCES", "getUriForDownloadedFile",
          "ACTION_DOWNLOAD_COMPLETE", "FLAG_GRANT_READ_URI_PERMISSION",
          "application/vnd.android.package-archive",
          "Update v${info.version} available")))
check("update: log carries tag + verdict", "decision=update-check tag=v" in update_kt)
# Manual "Check for updates": bypasses the daily throttle, reports
# up-to-date/failure, resurfaces a dismissed version for that tap
# only (dismissal kept in prefs), anti double-tap via checking flag.
main_kt = (ROOT/"app/src/main/java/com/fallahibagaskara/museswitcher/MainActivity.kt").read_text()
check_now = update_kt.split("suspend fun checkNow",1)[1].split("private fun fetchLatest",1)[0]
check("update manual: checkNow exists, no throttle gate inside",
      "sealed class ManualResult" in update_kt
      and "CHECK_INTERVAL_MS" not in check_now
      and "KEY_LAST_CHECK" in check_now  # success refreshes throttle
      and "storeCached(context, info)" in check_now
      and "ManualResult.Busy" in check_now
      and "ManualResult.Failed" in check_now)
check("update manual: dashboard row + installed version + result messages",
      all(s in main_kt for s in ('"Check for updates"', '"Checking…"',
          "Installed version v", "You're on the latest version (v",
          "Couldn't check for updates", "manualCheckForUpdate()",
          "UpdateCheck.checkNow(this@MainActivity)")))
check("update manual: loading/anti-spam + dismissed override kept in memory",
      all(s in main_kt for s in ("if (updateChecking) return",
          "button.isEnabled = !updateChecking", "manualUpdateOverride",
          "if (manualUpdateOverride == info.version) manualUpdateOverride = null"))
      and "remove(KEY_DISMISSED_VERSION)" not in update_kt)

# Python mirror of UpdateCheck.parseVersion / isNewer / pickApkAsset.
def parse_version(raw):
    if raw is None: return None
    m = re.fullmatch(r"[vV]?(\d+(?:\.\d+)*)", raw.strip())
    if not m: return None
    parts = m.group(1).split(".")
    if len(parts) > 6 or any(len(p) > 9 for p in parts): return None
    return [int(p) for p in parts]
def is_newer(candidate, current):
    a, b = parse_version(candidate), parse_version(current)
    if a is None or b is None: return False
    n = max(len(a), len(b))
    a += [0] * (n - len(a)); b += [0] * (n - len(b))
    return a > b
for cand, cur, want in [
    ("v1.7.5", "1.7.6", False),   # negative test: latest below installed, no banner
    ("v1.7.6", "1.7.6", False),
    ("v1.7.7", "1.7.6", True),
    ("v1.7.10", "1.7.6", True),   # numeric order, not string order
    ("v1.7.10", "1.7.9", True),
    ("v1.8", "1.7.99", True),
    ("v2.0.0", "1.9.9", True),
    ("1.7.7", "1.7.6", True),
    ("v1.7", "1.7.0", False),
    ("v1.7.0.1", "1.7.0", True),
    ("release-1.7.7", "1.7.6", False),
    ("v1.7.7-beta", "1.7.6", False),
    ("v1..7", "1.7.6", False),
    ("", "1.7.6", False), (None, "1.7.6", False), ("v", "1.7.6", False),
    ("v1.7.x", "1.7.6", False),
    ("v1.7.7", "not-a-version", False),
]:
    check(f"update is_newer {cand!r} vs {cur!r} -> {want}", is_newer(cand, cur) == want)

APK_PREFIX = "https://github.com/fallahibagaskara/muse-switcher/releases/download/"
def pick_apk(assets, version):
    best, best_score = None, -1
    for a in assets or []:
        name, url = a.get("name", ""), a.get("browser_download_url", "")
        lower = name.lower()
        if not lower.endswith(".apk") or not url.startswith(APK_PREFIX): continue
        score = (2 if ("museswitcher" in lower or "muse-switcher" in lower) else 0) \
              + (1 if version in name else 0)
        if score > best_score: best, best_score = (name, url), score
    return best
def asset(name):
    return {"name": name, "browser_download_url": APK_PREFIX + "v1.7.7/" + name}
rel_assets = [asset("MuseSwitcher-1.7.7.dmg"), asset("MuseSwitcher-1.7.7.exe"),
              asset("MuseSwitcher-1.7.7.ipa"), asset("other-1.7.7.apk"),
              asset("MuseSwitcher-1.7.7.apk.sha256"), asset("MuseSwitcher-1.7.7.apk")]
check("update asset: MuseSwitcher+version .apk wins, sha256/ipa/exe ignored",
      pick_apk(rel_assets, "1.7.7")[0] == "MuseSwitcher-1.7.7.apk")
check("update asset: any .apk fallback",
      pick_apk([asset("x.ipa"), asset("plain.apk")], "1.7.7")[0] == "plain.apk")
check("update asset: no .apk -> None (release page fallback)",
      pick_apk([asset("x.ipa"), asset("x.exe")], "1.7.7") is None)
check("update asset: off-repo .apk URL rejected",
      pick_apk([{"name": "MuseSwitcher-1.7.7.apk",
                 "browser_download_url": "https://example.com/MuseSwitcher-1.7.7.apk"}],
               "1.7.7") is None)

# ---------- dashboard layout order ----------
# Fixed order: summary, Check for updates, Group Chats, search,
# swipeable account cards, Backup, Auto-approve last. Feature
# sections are static full-width cards (no feature carousel);
# only account cards swipe, under the search bar, with the filter
# toggling visibility in place (focus/keyboard untouched).
check("dashboard: Updates full-width outside swipe rows",
      "addUpdatesSection(col)" in main_kt
      and "updatesCol" not in main_kt
      and "carouselColumn" not in main_kt)
check("dashboard: feature cards static, titles inside cards",
      all(x in main_kt for x in (
          "col.addView(ui.cardView(groupChatsInner) { show(Screen.Groups) })",
          "col.addView(ui.cardView(backupInner) { backupMenu() })",
          "col.addView(ui.cardView(autoApproveInner))",
          'aaInner.addView(ui.label("Auto-approve"',
          'groupChatsInner.addView(ui.label("Group Chats"',
          'bkInner.addView(ui.label("Backup"'))
      and "cardsCarousel" not in main_kt
      and "carouselRow" not in main_kt
      and "carouselCard(" not in main_kt)
_dashboard_order = (
    "col.addView(ui.heroCard(heroInner))",
    "addUpdatesSection(col)",
    "col.addView(ui.cardView(groupChatsInner) { show(Screen.Groups) })",
    "col.addView(searchRow)",
    "col.addView(accountsCarousel)",
    "col.addView(ui.cardView(backupInner) { backupMenu() })",
    "col.addView(ui.cardView(autoApproveInner))",
)
_dashboard_pos = [main_kt.find(x) for x in _dashboard_order]
check("dashboard: order summary/updates/group/search/accounts/backup/auto-approve",
      all(pos >= 0 for pos in _dashboard_pos)
      and _dashboard_pos == sorted(_dashboard_pos))
check("dashboard: account cards swipe under search, in-place filter",
      all(x in main_kt for x in (
          "val accountsCarousel = HorizontalScrollView(this)",
          "accountsRow.addView(accountCard)",
          "col.addView(accountsCarousel)",
          "card.visibility = if (match) View.VISIBLE else View.GONE",
          "accountsCarousel.scrollTo(0, 0)",
          "No accounts match")))
check("dashboard: tap opens account, long-press opens Manage",
      "ui.cardView(inner) { show(Screen.Account(acc.id)) }" in main_kt
      and main_kt.count("setOnLongClickListener") >= 2)
check("dashboard: card width from window width, rebuilt on change",
      "resources.configuration.screenWidthDp" in main_kt
      and "override fun onConfigurationChanged" in main_kt)

print(f"\n{len(fails)} failure(s)")
sys.exit(1 if fails else 0)
