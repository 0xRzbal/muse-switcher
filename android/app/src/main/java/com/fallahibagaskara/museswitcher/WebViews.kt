package com.fallahibagaskara.museswitcher

import android.annotation.SuppressLint
import android.content.Context
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Message
import android.util.Log
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.CookieManagerCompat
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Per-account isolation on Android: the AndroidX WebKit Multi-Profile API.
 * One profile named by the account UUID per account, set on the WebView
 * before anything else happens to it; one WebView instance belongs to one
 * account for its whole life and is never recycled across accounts. The
 * default profile and CookieManager.getInstance() are never used for
 * accounts, and there is deliberately no cookie-swapping fallback — if
 * MULTI_PROFILE is missing the app shows a blocking screen instead
 * (MainActivity), because a silent fallback would mix logins.
 */
class WebViewManager(
    private val context: Context,
    private val store: AppStore,
    val scripts: Scripts,
    private val scope: CoroutineScope
) {
    companion object {
        const val MUSE_URL = "https://muse.ai"
        // Same desktop UA as iOS, so muse.ai serves the real desktop UI.
        // User-Agent Client Hints metadata (WebSettingsCompat
        // .setUserAgentMetadata) is deliberately NOT set: its builder
        // surface could not be verified signature-exact for this build,
        // and a mismatched UA-CH set is worse than Chromium's default.
        const val DESKTOP_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.2 Safari/605.1.15"
        /** Diagnostic log tag: host + decision only, never a full URL. */
        const val NAV_TAG = "MuseSwitcherNav"

        fun isMuseHost(host: String?): Boolean {
            val h = host?.lowercase(Locale.ROOT).orEmpty()
            return h == "muse.ai" || h.endsWith(".muse.ai")
        }

        /**
         * Hosts that may START an in-app navigation from the account's main
         * view. Base rule is the desktop macOS popup rule verbatim
         * (AppController.createWebViewWith): muse.ai, meta.com, facebook.com
         * (exact + subdomains) and any host CONTAINING google.com / apple.com
         * (desktop uses contains, not a suffix — kept exactly, not loosened:
         * accounts.google.com, appleid.apple.com, idmsa.apple.com, and the
         * same contains() quirk desktop has, e.g. a host like
         * google.com.evil.com also matches there).
         *
         * Added on evidence, not guesswork: meta.ai, instagram.com, fb.com
         * (exact + subdomains) are in the desktop app's own Muse session
         * domain list (MUSE_ALLOWED_COOKIE_DOMAINS, CookieAndCrypto.swift)
         * alongside meta.com/facebook.com — i.e. desktop already treats them
         * as part of the Muse login/session ecosystem, but its popup gate
         * never needed them because desktop NEVER ejects a main-frame
         * navigation (decidePolicyFor always allows; only window.open is
         * gated). Android/iOS ejecting every non-listed main-frame hop is
         * stricter than desktop and is what threw sign-in to the browser.
         * The CDN/user-content domains from that same list (fbcdn.net,
         * fbsbx.com, metaaiusercontent.com, ecto1usercontent.com,
         * meta-agents-apps.workers.dev, cdninstagram.com) are deliberately
         * NOT added: they serve content, not login pages, and the auth-flow
         * containment below already keeps them in-app if a login reaches
         * them mid-flow.
         */
        fun isInAppHost(host: String?): Boolean {
            val h = host?.lowercase(Locale.ROOT).orEmpty()
            if (h.isEmpty()) return false
            return isMuseHost(h)
                || h == "meta.com" || h.endsWith(".meta.com")
                || h == "meta.ai" || h.endsWith(".meta.ai")
                || h == "facebook.com" || h.endsWith(".facebook.com")
                || h == "fb.com" || h.endsWith(".fb.com")
                || h == "instagram.com" || h.endsWith(".instagram.com")
                || h.contains("google.com") || h.contains("apple.com")
        }
        /** Extensions that are files, not pages (same list as iOS). */
        val DOWNLOAD_EXTENSIONS = setOf(
            "zip", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "csv", "txt", "md", "json", "xml", "ics",
            "png", "jpg", "jpeg", "gif", "webp", "heic", "svg",
            "mp3", "wav", "m4a", "mp4", "mov", "m4v",
            "dmg", "pkg", "ipa", "apk", "exe", "msi"
        )
        fun isDownloadUrl(url: Uri): Boolean {
            val path = url.path?.lowercase(Locale.ROOT) ?: return false
            val ext = path.substringAfterLast('.', "")
            return ext in DOWNLOAD_EXTENSIONS
        }
        /** Live manual-switch WebViews kept at most; group waves are protected. */
        const val MAX_CACHED = 4
        /**
         * URLs queried for cookie export. getCookieInfo answers per URL, so
         * this is every muse.ai host/path the Mac/iOS code knows: home,
         * the API base and logout, settings, spaces, and the thread URL
         * patterns from the site adapter (/c/ /chat/ /thread/ /s/).
         * Mirror-derived host/path URLs are added at export time.
         */
        val COOKIE_EXPORT_URLS = listOf(
            "https://muse.ai/",
            "https://muse.ai/api/",
            "https://muse.ai/api/logout",
            "https://muse.ai/settings",
            "https://muse.ai/spaces",
            "https://muse.ai/c/",
            "https://muse.ai/chat/",
            "https://muse.ai/thread/",
            "https://muse.ai/s/"
        )
    }

    lateinit var quota: QuotaService
    /** Set by MainActivity so muse.ai file uploads can open a picker. */
    var fileChooserHandler: ((ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Boolean)? = null
    /** Accounts whose WebView must not be evicted (on screen / in a group wave). */
    var protectedIds: () -> Set<String> = { emptySet() }
    var onRendererGone: ((String) -> Unit)? = null
    /**
     * MainActivity shows the current host in the account bar and the popup
     * bar (anti-phishing: containment keeps unknown hosts in-app, so the
     * user must always be able to see WHICH host they are typing a
     * password into). Host only — never a full URL.
     */
    var onHostChanged: ((String, WebView, String?) -> Unit)? = null

    /**
     * Accounts with an explicitly armed sign-in flow (auth-flow
     * containment): the user asked to sign in (add-account), a login popup
     * opened, or the main view already visited an auth host. While armed —
     * or while the account has no session cookies in the mirror at all
     * (fresh / logged-out account, the reported direct-sign-in case) — a
     * main-frame http(s) navigation that starts on muse.ai stays in-app
     * even to a host nobody listed, because that first hop IS the login
     * leaving for its IdP. Once off muse.ai, containment keeps every
     * further hop in-app until the flow lands back on muse.ai; ordinary
     * external links from a logged-in muse.ai page still go to the real
     * browser. Disarmed when a live session syncs into the mirror.
     */
    private val authArmed = mutableSetOf<String>()

    fun armAuthFlow(accountId: String) {
        authArmed.add(accountId)
        Log.d(NAV_TAG, "decision=auth-armed")
    }

    private fun isAuthArmed(accountId: String): Boolean =
        accountId in authArmed || store.account(accountId)?.cookies.isNullOrEmpty()

    private val webViews = mutableMapOf<String, WebView>()
    private val lastUsed = mutableMapOf<String, Long>()
    private val ready = mutableSetOf<String>()

    fun profile(accountId: String): Profile =
        ProfileStore.getInstance().getOrCreateProfile(accountId)

    fun existing(accountId: String): WebView? = webViews[accountId]
    fun liveIds(): List<String> = webViews.keys.toList()

    @SuppressLint("SetJavaScriptEnabled")
    fun webView(account: MuseAccount): WebView {
        webViews[account.id]?.let {
            lastUsed[account.id] = System.currentTimeMillis()
            return it
        }
        val view = newAccountWebView(account.id)
        webViews[account.id] = view
        lastUsed[account.id] = System.currentTimeMillis()
        evictIfNeeded(keep = account.id)
        scope.launch {
            // Seed only cookies MISSING from the profile (a live, possibly
            // rotated session is never overwritten by the mirror), then load.
            val live = readProfileCookies(account.id, includeMirrorUrls = true)
                .map { CookieLogic.cookieKey(it) }.toSet()
            val missing = account.cookies.filter {
                !CookieLogic.isExpired(it) && CookieLogic.cookieKey(it) !in live
            }
            if (missing.isNotEmpty()) importCookies(account.id, missing)
            if (webViews[account.id] === view) {
                ready.add(account.id)
                if (view.url == null) view.loadUrl(MUSE_URL)
            }
        }
        return view
    }

    /**
     * Builds a WebView bound to one account's profile — the SINGLE construction
     * path for both the account's main view and any login popup (window.open).
     * The profile is bound FIRST, before settings/clients/scripts/any load,
     * and the accountId comes from the caller (the Client/Chrome that owns
     * this view), never from a URL or a "current account" global — so a popup
     * can only ever share the profile of the account that opened it.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun newAccountWebView(accountId: String): WebView {
        val profile = profile(accountId)
        val view = WebView(context)
        // Before settings, clients, scripts or any load: bind the profile.
        WebViewCompat.setProfile(view, accountId)
        val s = view.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.userAgentString = DESKTOP_UA
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = false
        // Popups on: Muse login opens the IdP in a new window (window.open /
        // target=_blank). With these off, onCreateWindow never fires and the
        // login tap silently does nothing.
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = true
        profile.cookieManager.setAcceptCookie(true)
        profile.cookieManager.setAcceptThirdPartyCookies(view, true)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Quota runtime at document start, like the WKUserScript on iOS.
            // The script itself also refuses non-muse.ai / non-https pages.
            WebViewCompat.addDocumentStartJavaScript(
                view, scripts.quota,
                setOf("https://muse.ai", "https://*.muse.ai")
            )
        }
        view.webViewClient = Client(accountId)
        view.webChromeClient = Chrome(accountId)
        // Downloads: WebView has no built-in handling, so tapping a ZIP
        // attachment in a chat used to do nothing at all. The system
        // DownloadManager saves to the public Download folder (no storage
        // permission needed on Android 10+; minSdk is 26 but the public
        // Downloads collection via DownloadManager is permission-free
        // there too) and posts its own progress/completion notification.
        // The account's own profile cookies ride along so muse.ai
        // attachment URLs that need the login still work — the cookie
        // string comes from THIS account's profile CookieManager, never
        // the global one. Set here so main view and popup both get it.
        view.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            startDownload(accountId, url, userAgent, contentDisposition, mimeType)
        }
        return view
    }

    private fun startDownload(
        accountId: String,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        fun toast(message: String) =
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
        if (url.isNullOrEmpty()) {
            toast("Download failed: empty URL")
            return
        }
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: ""
        if (scheme == "blob" || scheme == "data") {
            // DownloadManager cannot fetch blob:/data: URLs (they live
            // inside the page). Say so instead of failing silently;
            // signed https attachment links are the normal path.
            Log.d(NAV_TAG, "decision=download-unsupported scheme=$scheme")
            toast("This file can't be downloaded in-app (blob/data link). Open the chat on desktop to save it.")
            return
        }
        if (scheme != "http" && scheme != "https") {
            toast("Download failed: unsupported link")
            return
        }
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        try {
            val request = DownloadManager.Request(uri)
                .setTitle(fileName)
                .setDescription("Muse Switcher")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName)
                .setMimeType(mimeType)
            if (!userAgent.isNullOrEmpty()) request.addRequestHeader("User-Agent", userAgent)
            // This account's profile cookies only (see listener comment).
            val cookies = try {
                profile(accountId).cookieManager.getCookie(url)
            } catch (e: Exception) { null }
            if (!cookies.isNullOrEmpty()) request.addRequestHeader("Cookie", cookies)
            val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            manager.enqueue(request)
            Log.d(NAV_TAG, "decision=download-started host=${uri.host ?: ""}")
            toast("Downloading $fileName…")
        } catch (e: Exception) {
            Log.d(NAV_TAG, "decision=download-failed host=${uri.host ?: ""}")
            toast("Download failed: ${e.message ?: "unknown error"}")
        }
    }

    /** Active login popup per account (at most one — a second window.open replaces it). */
    private val popups = mutableMapOf<String, WebView>()
    /** MainActivity shows/hides the popup overlay; null until it wires up. */
    var onPopupOpened: ((String, WebView) -> Unit)? = null
    var onPopupClosed: ((String, WebView) -> Unit)? = null

    /** The account's live login popup, if one is open. */
    fun popupFor(accountId: String): WebView? = popups[accountId]

    /**
     * Creates the login popup for [accountId] on the SAME profile as the
     * account's main view: newAccountWebView binds setProfile with the
     * identical accountId string before anything loads, so the popup's
     * cookies land in this account's profile — never the default / global
     * profile (which this app never uses for accounts) and never another
     * account's. Proof is structural: there is exactly one setProfile call
     * site (newAccountWebView) and both callers pass the accountId captured
     * by their owning Client/Chrome — no URL, no global, no parameter the
     * page can influence.
     */
    private fun createPopup(accountId: String): WebView {
        closePopup(accountId) // at most one popup per account; replace, don't stack
        val popup = newAccountWebView(accountId)
        popups[accountId] = popup
        return popup
    }

    /** Closes and destroys the account's popup; the profile (the login) is untouched. */
    fun closePopup(accountId: String) {
        val popup = popups.remove(accountId) ?: return
        onPopupClosed?.invoke(accountId, popup)
        try {
            popup.stopLoading()
            (popup.parent as? android.view.ViewGroup)?.removeView(popup)
            popup.destroy()
        } catch (e: Exception) { /* already gone */ }
    }

    private fun evictIfNeeded(keep: String) {
        val protectedSet = protectedIds() + keep
        while (webViews.size > MAX_CACHED) {
            val victim = webViews.keys.filter { it !in protectedSet }
                .minByOrNull { lastUsed[it] ?: 0L } ?: return
            discard(victim)
        }
    }

    /** Drops the WebView from memory; the profile (the login) is untouched. */
    fun discard(accountId: String) {
        closePopup(accountId) // a popup must never outlive its account's view
        val view = webViews.remove(accountId) ?: return
        ready.remove(accountId)
        lastUsed.remove(accountId)
        try {
            view.stopLoading()
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.destroy()
        } catch (e: Exception) { /* already gone */ }
    }

    /**
     * Account deletion, step one (this process): destroy the WebView, wipe
     * cookies and web storage now, and record the UUID for
     * ProfileStore.deleteProfile at next startup — deleteProfile is only
     * clean when the profile has not been touched this process. UUIDs are
     * never reused, so nothing can inherit the remains.
     */
    fun purgeAccount(accountId: String) {
        authArmed.remove(accountId)
        discard(accountId)
        try {
            val p = ProfileStore.getInstance().getProfile(accountId)
            p?.cookieManager?.removeAllCookies(null)
            p?.cookieManager?.flush()
            p?.webStorage?.deleteAllData()
        } catch (e: Exception) { /* recorded below either way */ }
        store.addPendingProfileDeletions(listOf(accountId))
    }

    // ---- Cookies in / out of a profile ----

    data class ImportReport(val accepted: Int, val rejected: List<String>, val expired: List<String>) {
        fun summary(): String {
            val bits = mutableListOf("$accepted cookies accepted")
            if (expired.isNotEmpty()) bits.add("${expired.size} already expired (${expired.joinToString(", ")})")
            if (rejected.isNotEmpty()) bits.add("${rejected.size} rejected by WebView (${rejected.joinToString(", ")})")
            return bits.joinToString("; ") + "."
        }
    }

    suspend fun importCookies(accountId: String, cookies: List<StoredCookie>): ImportReport {
        val cm: CookieManager = profile(accountId).cookieManager
        var accepted = 0
        val rejected = mutableListOf<String>()
        val expired = mutableListOf<String>()
        for (c in cookies) {
            // Chromium ignores expired cookies silently; report them ourselves.
            if (CookieLogic.isExpired(c)) { expired.add(c.name); continue }
            val (url, header) = CookieLogic.setCookiePair(c)
            val ok = suspendCancellableCoroutine<Boolean> { cont ->
                try {
                    cm.setCookie(url, header) { value -> if (cont.isActive) cont.resume(value == true) }
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(false)
                }
            }
            if (ok) accepted++ else rejected.add(c.name)
        }
        cm.flush()
        return ImportReport(accepted, rejected, expired)
    }

    /**
     * Live cookies out of the profile via getCookieInfo over the known
     * muse.ai URLs (plus any host/path the mirror knows), deduplicated by
     * (name, domain, path). Empty when GET_COOKIE_INFO is unsupported —
     * callers then fall back to the mirror and say so.
     */
    fun readProfileCookies(accountId: String, includeMirrorUrls: Boolean = false): List<StoredCookie> {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)) return emptyList()
        val cm = profile(accountId).cookieManager
        val urls = COOKIE_EXPORT_URLS.toMutableList()
        if (includeMirrorUrls) {
            store.account(accountId)?.cookies?.forEach { c ->
                val host = c.domain.trimStart('.')
                if (host.isNotEmpty()) urls.add("https://$host${c.path.ifEmpty { "/" }}")
            }
        }
        val byKey = linkedMapOf<String, StoredCookie>()
        for (url in urls.distinct()) {
            val host = Uri.parse(url).host ?: "muse.ai"
            val infos = try {
                CookieManagerCompat.getCookieInfo(cm, url)
            } catch (e: Exception) { emptyList() }
            for (info in infos) {
                val c = CookieLogic.parseSetCookie(info, host) ?: continue
                byKey.putIfAbsent(CookieLogic.cookieKey(c), c)
            }
        }
        return byKey.values.toList()
    }

    /** Refreshes the guarded mirror from the profile; true when live data was read. */
    fun syncMirror(accountId: String): Boolean {
        val live = readProfileCookies(accountId, includeMirrorUrls = true)
        if (live.isEmpty()) return false
        store.updateCookieMirror(accountId, live)
        // A live session exists now: the sign-in flow is over, so ordinary
        // external links from muse.ai go back to the real browser.
        if (authArmed.remove(accountId)) Log.d(NAV_TAG, "decision=auth-disarmed")
        return true
    }

    private inner class Chrome(private val accountId: String) : WebChromeClient() {
        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            val handler = fileChooserHandler
            return if (handler != null && filePathCallback != null && fileChooserParams != null) {
                handler(filePathCallback, fileChooserParams)
            } else false
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
        ): Boolean {
            // Android hands us NO target URL here (unlike macOS
            // createWebViewWith, which gets navigationAction.request.url),
            // so the popup cannot be pre-gated by host. It is created
            // unconditionally on this account's profile and contained:
            // every http(s) navigation inside it stays in-app until it
            // lands back on muse.ai or the user closes it (host shown in
            // the popup bar). Ejecting a popup hop to the browser — the
            // old behaviour — is exactly what broke direct sign-in when
            // the IdP chain crossed a host nobody had listed.
            val msg = resultMsg ?: run {
                Log.d(NAV_TAG, "decision=popup-refused reason=no-message")
                return false
            }
            val transport = msg.obj as? WebView.WebViewTransport ?: run {
                Log.d(NAV_TAG, "decision=popup-refused reason=no-transport")
                return false
            }
            armAuthFlow(accountId)
            Log.d(NAV_TAG, "decision=popup-open gesture=$isUserGesture")
            val popup = createPopup(accountId)
            transport.webView = popup
            msg.sendToTarget()
            onPopupOpened?.invoke(accountId, popup)
            return true
        }

        override fun onCloseWindow(view: WebView?) {
            // JS window.close() from the popup (e.g. the IdP closing itself
            // after redirecting back). Only ever closes this account's popup.
            if (view != null && popups[accountId] === view) closePopup(accountId)
        }
    }

    private inner class Client(private val accountId: String) : WebViewClient() {
        /**
         * Auth-flow containment. Desktop never ejects a main-frame
         * navigation at all (decidePolicyFor always allows; only
         * window.open to a non-auth host is sent outside), which is why
         * desktop sign-in survives whatever IdP host chain muse.ai uses.
         * Android keeps the ordinary-link-to-browser behaviour, but only
         * for a plain external link on a logged-in muse.ai page:
         *
         * - subframes NEVER eject (an IdP/captcha iframe navigating is
         *   not the user leaving; the old code threw those to the browser
         *   too, since it never checked isForMainFrame);
         * - inside the login popup every http(s) host stays in-app until
         *   muse.ai or Close (host shown in the popup bar);
         * - in the main view, a hop to a known auth host, a hop while a
         *   sign-in is armed / the account has no session yet, and any
         *   hop while already off muse.ai (mid-flow, e.g. arrived via a
         *   server redirect, which Android never reports here) all stay
         *   in-app;
         * - non-http(s) schemes (intent://, fb://, market://) are
         *   blocked, never handed to another app mid-login: an IdP
         *   "open in app" bounce would strand the flow outside the
         *   account's profile. about:/blob:/data: load as before.
         *
         * Server-side redirects and POST form submits never reach this
         * callback on Android, so they already stayed in-app; an ejection
         * to the browser could only ever come from a client-side GET
         * navigation (link, JS location, GET form, meta refresh) or the
         * old popup onPageStarted backstop. Both are contained above.
         * Logging is host + decision only, never path/query/token.
         */
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val url = request?.url ?: return false
            val host = url.host?.lowercase(Locale.ROOT) ?: ""
            val scheme = url.scheme?.lowercase(Locale.ROOT) ?: ""
            if (request.isForMainFrame == false) {
                Log.d(NAV_TAG, "decision=in-app-subframe host=$host")
                return false
            }
            if (scheme == "about" || scheme == "blob" || scheme == "data") return false
            if (scheme != "http" && scheme != "https") {
                Log.d(NAV_TAG, "decision=blocked-scheme scheme=$scheme host=$host")
                return true
            }
            val inPopup = view != null && popups[accountId] === view
            if (inPopup) {
                Log.d(NAV_TAG, "decision=in-app-popup host=$host")
                return false
            }
            if (isInAppHost(host)) {
                if (!isMuseHost(host)) armAuthFlow(accountId)
                Log.d(NAV_TAG, "decision=in-app-auth host=$host")
                return false
            }
            val currentHost = view?.url?.let { Uri.parse(it).host }
                ?.lowercase(Locale.ROOT) ?: ""
            if (currentHost.isNotEmpty() && !isMuseHost(currentHost)) {
                // Already off muse.ai: mid auth-flow (however we got here,
                // including a server redirect this callback never saw).
                // Contain until the flow lands back on muse.ai.
                Log.d(NAV_TAG, "decision=in-app-containment from=$currentHost host=$host")
                return false
            }
            if (isAuthArmed(accountId)) {
                // First hop of a sign-in the user asked for (or a fresh /
                // logged-out account): this IS the login leaving for its
                // IdP, whatever host that is this month.
                Log.d(NAV_TAG, "decision=in-app-armed host=$host")
                return false
            }
            if (isDownloadUrl(url)) {
                // A file, not a page: let WebView load it so the
                // DownloadListener fires and DownloadManager saves it,
                // instead of ejecting it to the browser.
                Log.d(NAV_TAG, "decision=in-app-download-link host=$host")
                return false
            }
            // Ordinary external link on a logged-in muse.ai page.
            Log.d(NAV_TAG, "decision=external host=$host")
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, url)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) { /* no browser */ }
            return true
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            // No ejection backstop any more: the popup's first
            // window.open() URL may bypass shouldOverrideUrlLoading, and
            // under containment that is fine: it loads in the popup,
            // whose bar shows the host. This callback now only reports
            // the host (bar + log) so a contained page is never anonymous.
            if (view == null || url == null) return
            val host = Uri.parse(url).host?.lowercase(Locale.ROOT)
            val where = if (popups[accountId] === view) "popup" else "main"
            Log.d(NAV_TAG, "decision=page-started where=$where host=${host ?: ""}")
            onHostChanged?.invoke(accountId, view, host)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (view != null && popups[accountId] === view) {
                // Login popup landed back on muse.ai: the OAuth round-trip is
                // done and the session cookies are already in this account's
                // profile (popup and main view share it). Close the popup and
                // bring the main view to the same place so the login shows
                // there. Posted so the popup is not destroyed inside its own
                // callback. A plain "/" landing keeps the main view where it
                // was (reload); any other muse.ai path loads there instead.
                val host = url?.let { Uri.parse(it).host }.orEmpty()
                if (host == "muse.ai" || host.endsWith(".muse.ai")) {
                    view.post {
                        val main = webViews[accountId]
                        closePopup(accountId)
                        if (main != null && webViews[accountId] === main) {
                            val dest = url ?: MUSE_URL
                            val path = Uri.parse(dest).path
                            if (main.url == null) main.loadUrl(MUSE_URL)
                            else if (path.isNullOrEmpty() || path == "/") main.reload()
                            else main.loadUrl(dest)
                        }
                        scope.launch { delay(1000); syncMirror(accountId) }
                    }
                }
                return
            }
            if (view == null || webViews[accountId] !== view) return
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                // Old WebView without document-start scripts: inject late.
                // The quota runtime's fetch hook may miss early traffic, so
                // quota can stay blank there — degraded, never invented.
                view.evaluateJavascript(scripts.quota, null)
            }
            scope.launch {
                delay(2000)
                if (webViews[accountId] === view && accountId in ready) syncMirror(accountId)
            }
            quota.refresh(accountId, view)
            scope.launch {
                delay(6000)
                if (webViews[accountId] === view) quota.refresh(accountId, view)
            }
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            // A dead renderer must not take the app down with it. The
            // WebView is unusable afterwards, so drop it; reopening the
            // account builds a fresh one on the same profile.
            if (view != null && webViews[accountId] === view) {
                webViews.remove(accountId); ready.remove(accountId)
                try {
                    (view.parent as? android.view.ViewGroup)?.removeView(view)
                    view.destroy()
                } catch (e: Exception) { }
                onRendererGone?.invoke(accountId)
            }
            return true
        }
    }
}

/**
 * Quota reads, ported from iOS QuotaService: trigger the in-page backend
 * fetch, wait for the in-flight flag, read the detail back. Failure leaves
 * the previous snapshot untouched; nothing is invented. 30 s auto throttle,
 * manual refresh forces, deleted accounts are tombstoned for the session.
 */
class QuotaService(
    private val store: AppStore,
    private val scope: CoroutineScope,
    private val onUpdate: () -> Unit
) {
    private val refreshing = mutableSetOf<String>()
    private val lastSuccessfulReadAt = mutableMapOf<String, Long>()
    private val forgotten = mutableSetOf<String>()

    fun isRefreshing(id: String) = id in refreshing

    fun refresh(accountId: String, webView: WebView, force: Boolean = false) {
        if (accountId in forgotten || accountId in refreshing) return
        if (!force && store.quota[accountId] != null) {
            val last = lastSuccessfulReadAt[accountId] ?: 0L
            if (System.currentTimeMillis() - last < 30_000) return
        }
        refreshing.add(accountId)
        scope.launch {
            try { perform(accountId, webView) } finally {
                refreshing.remove(accountId); onUpdate()
            }
        }
    }

    fun forget(ids: Set<String>) {
        if (ids.isEmpty()) return
        forgotten.addAll(ids)
        ids.forEach { store.quota.remove(it); lastSuccessfulReadAt.remove(it) }
        refreshing.removeAll(ids)
        store.saveQuota()
    }

    private suspend fun perform(accountId: String, webView: WebView) {
        webView.evalJs(
            """
            (() => {
              try {
                if (typeof window.__museVerifySession === 'function') window.__museVerifySession(true);
                if (typeof window.__museRefreshBackendQuota === 'function') window.__museRefreshBackendQuota(true);
              } catch (_) {}
            })();
            """.trimIndent()
        )
        for (i in 0 until 8) {
            delay(720)
            if (!JsResult.asBoolean(webView.evalJs("Boolean(window.__museQuotaInflight)"))) break
        }
        val result = webView.evalJson(READ_DETAIL_JS) ?: return
        if (accountId in forgotten) return
        val detail = result.optJSONObject("detail") ?: return
        val snapshot = snapshotFrom(detail, result.optDouble("at", 0.0)) ?: return
        lastSuccessfulReadAt[accountId] = System.currentTimeMillis()
        val existing = store.quota[accountId]
        if (existing != null && existing.checkedAt > snapshot.checkedAt) return
        store.quota[accountId] = snapshot
        store.saveQuota()
    }

    private fun snapshotFrom(d: JSONObject, at: Double): QuotaSnapshot? {
        fun text(k: String): String? = d.optString(k).trim().ifEmpty { null }
        fun percent(k: String): Int? {
            if (!d.has(k) || d.isNull(k)) return null
            val v = d.opt(k)
            val n = when (v) {
                is Number -> v.toDouble()
                is String -> v.trim().trim('%').toDoubleOrNull()
                else -> null
            } ?: return null
            return if (n.isFinite()) n.roundToInt().coerceIn(0, 100) else null
        }
        val planLabel = text("planLabel") ?: return null
        val now = System.currentTimeMillis()
        var checkedAt = now
        if (at > 0) {
            checkedAt = at.toLong()
            if (checkedAt > now + 60_000) checkedAt = now
        }
        return QuotaSnapshot(
            planLabel = planLabel,
            planValue = text("planValue") ?: planLabel,
            planSubtext = text("planSubtext"),
            planUsedPercent = percent("planUsedPercent"),
            extraLabel = text("extraLabel"),
            extraValue = text("extraValue"),
            extraSubtext = text("extraSubtext"),
            extraUsedPercent = percent("extraUsedPercent"),
            checkedAt = checkedAt
        )
    }

    companion object {
        private val READ_DETAIL_JS = """
            (() => {
              try {
                let detail = window.__museQuotaDetail || null;
                let at = (typeof window.__museQuotaDetailAt === 'number') ? window.__museQuotaDetailAt : null;
                if (!detail) {
                  const c = localStorage.getItem('__muse_cached_quota_detail_v2__');
                  const ca = Number(localStorage.getItem('__muse_cached_quota_detail_v2_at__'));
                  if (c && ca > 0) { detail = JSON.parse(c); at = ca; }
                }
                if (!detail) return null;
                return JSON.stringify({ detail: detail, at: at || Date.now() });
              } catch (_) { return null; }
            })();
        """.trimIndent()
    }
}
