package com.fallahibagaskara.museswitcher

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.Uri
import android.Manifest
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single-activity app: dashboard, account WebViews, account management,
 * cookie tutorial, group chats. Screens are built programmatically (Ui.kt)
 * and swapped into one container; group-chat WebViews live in a layer
 * behind the UI while a round runs, attached at real size so Chromium
 * does not throttle them.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var ui: Ui
    private lateinit var store: AppStore
    private lateinit var webViews: WebViewManager
    private lateinit var engine: GroupEngine

    private lateinit var webLayer: FrameLayout
    private lateinit var uiLayer: FrameLayout

    private sealed class Screen {
        object Dashboard : Screen()
        object AddAccount : Screen()
        object Manage : Screen()
        object Tutorial : Screen()
        object ProxyTutorial : Screen()
        data class Proxy(val id: String) : Screen()
        object Groups : Screen()
        object Settings : Screen()
        data class Account(val id: String) : Screen()
        data class Thread(val groupId: String) : Screen()
        data class GroupSettings(val groupId: String?) : Screen() // null = new
    }

    private var screen: Screen = Screen.Dashboard
    private var manageSelected = mutableSetOf<String>()
    // Thread screen pieces kept across streaming updates, so the composer
    // draft and scroll position are never rebuilt under the user.
    private var threadMessages: LinearLayout? = null
    private var threadScroll: ScrollView? = null
    private var threadComposer: EditText? = null
    private var threadChips: LinearLayout? = null
    private var threadActions: LinearLayout? = null
    private val chipTargets = mutableSetOf<String>()
    private var chipGroupId: String? = null

    private var pendingExport: String? = null
    private var pendingWgAccountId: String? = null
    /** Where the proxy tutorial returns to (proxy form or add-account). */
    private var proxyTutorialReturn: Screen = Screen.Manage
    private var webFileCallback: ValueCallback<Array<Uri>>? = null
    // Login popup overlay (window.open / target=_blank, BUG 2): the layer and
    // the one popup currently shown in it, if any.
    private var popupLayer: FrameLayout? = null
    private var activePopupAccountId: String? = null
    private var activePopupView: WebView? = null
    // Anti-phishing host labels (auth-flow containment keeps unknown IdP
    // hosts in-app, so the current host is always on screen): one in the
    // popup bar, one under the account bar. Host only, never a full URL.
    private var popupHostLabel: TextView? = null
    private var accountHostLabel: TextView? = null
    private var accountHostAccountId: String? = null
    // Update check (UpdateCheck.kt): cached banner state, the
    // DownloadManager completion receiver, and the round-trip to the
    // "install unknown apps" setting. mainReady guards onResume when
    // onCreate stopped at the blocking WebView screen.
    private var mainReady = false
    private var currentVersion: String? = null
    private var updateInfo: UpdateInfo? = null
    private var updateDownloading = false
    // Manual "Check for updates" row: in-flight flag (loading state
    // + anti double-tap), the last result line shown under the
    // button, and the version a manual check resurfaced after it
    // had been dismissed with Later. The override is in-memory
    // only: the dismissal stays in prefs, so the automatic banner
    // keeps hiding that version on later opens, but the banner the
    // user just asked for is not taken away again by the
    // once-a-day check on the next onResume.
    private var updateChecking = false
    private var updateCheckMessage: String? = null
    private var manualUpdateOverride: String? = null
    private var accountSearchQuery: String = ""
    // Window width the dashboard cards were sized for; rotation /
    // split-screen does not recreate the activity (configChanges),
    // so a width change rebuilds the dashboard (see below).
    private var dashboardWidthDp: Int = 0
    private var updateCheckButton: Button? = null
    private var updateCheckStatus: TextView? = null
    private var updateReceiver: BroadcastReceiver? = null
    private var updateReceiverRegistered = false
    // Foreground auto-approve watcher: accounts whose hidden pages are
    // mounted behind the UI right now (max 4, rotating every 60s).
    private var aaWatchedIds: List<String> = emptyList()
    private var aaRotation = 0
    private var aaTickCount = 0
    private var awaitingInstallPermission = false
    private var updateAfterPermission: UpdateInfo? = null
    private var activityResumed = false

    companion object {
        private const val REQ_IMPORT_FILE = 41
        private const val REQ_WG_CONF = 44
        private const val REQ_WG_LIB = 45
        private const val REQ_EXPORT_FILE = 42
        private const val REQ_WEB_FILE = 43
    }

    private var pendingOpenGroupId: String? = null
    private val threadRendered = HashMap<String, Pair<Int, View>>()
    private val dashStaggerDone = HashSet<String>()
    private val finishedAtByMessage = HashMap<String, Long>()
    private val seenActiveMessages = HashSet<String>()
    private var threadTicker: Runnable? = null

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("openGroupId")?.let { gid ->
            if (::store.isInitialized && store.group(gid) != null) show(Screen.Thread(gid))
        }
    }

    private fun haptic(constant: Int) {
        try { window.decorView.performHapticFeedback(constant) } catch (e: Exception) { }
    }

    private fun onRoundFinished(groupId: String, done: Int, failed: Int) {
        haptic(android.view.HapticFeedbackConstants.CONFIRM)
        val group = store.group(groupId) ?: return
        val title = if (failed == 0) "Ronde grup selesai" else "Ronde grup selesai, ada yang gagal"
        val body = "${group.name.ifEmpty { "Grup" }}: $done selesai" +
            if (failed > 0) ", $failed gagal" else ""
        try {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(android.app.NotificationChannel(
                    "group_rounds", "Group rounds",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "Group chat round finished" })
            }
            val open = android.content.Intent(this, MainActivity::class.java).apply {
                putExtra("openGroupId", groupId)
                flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pi = android.app.PendingIntent.getActivity(
                this, groupId.hashCode(), open,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (android.os.Build.VERSION.SDK_INT >= 26)
                android.app.Notification.Builder(this, "group_rounds")
            else @Suppress("DEPRECATION") android.app.Notification.Builder(this)
            val notif = builder
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(groupId.hashCode(), notif)
        } catch (e: Exception) { }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            CrashLog.write(this, "uncaught on ${thread.name}", e)
            prevHandler?.uncaughtException(thread, e)
        }
        ui = Ui(this)
        store = AppStore(this)
        ensureWgPorts()
        WireGuardManager.onExitGeo = { accId, tz, lat, lng, country ->
            store.accounts.firstOrNull { it.id == accId }?.let { acc ->
                acc.wgTz = tz; acc.wgLat = lat; acc.wgLng = lng; acc.wgCountry = country
                store.saveAccounts()
                runOnUiThread { webViews.applyStandby(accId) }
            }
        }
        // WireGuard tunnels for accounts that use them (bg, fail-closed:
        // proxy points at the local SOCKS5 whether or not it is up yet).
        Thread {
            for (acc in store.accounts) {
                if (acc.wgConfName != null && acc.proxy?.enabled == true) {
                    WireGuardManager.start(this, acc.id, wgPortOf(acc))
                }
            }
        }.start()

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            setContentView(blockingScreen())
            return
        }
        // Finish last process's account deletions BEFORE touching any
        // profile: deleteProfile is only clean for untouched profiles.
        val pending = store.pendingProfileDeletions()
        if (pending.isNotEmpty()) {
            val remaining = mutableListOf<String>()
            for (id in pending) {
                try {
                    ProfileStore.getInstance().deleteProfile(id)
                } catch (e: IllegalStateException) {
                    remaining.add(id) // try again next startup
                } catch (e: Exception) { /* gone or unknown: drop it */ }
            }
            store.setPendingProfileDeletions(remaining)
        }

        webViews = WebViewManager(this, store, Scripts(this), scope)
        webViews.quota = QuotaService(store, scope) { refreshSoft() }
        engine = GroupEngine(store, webViews, scope) { refreshSoft() }
        engine.onMountChanged = { syncWebLayer() }
        engine.onRoundFinished = { gid, done, failed -> onRoundFinished(gid, done, failed) }
        webViews.onHeartbeat = { accountId, connecting -> onHeartbeat(accountId, connecting) }
        webViews.onAutoApproveClick = { entry ->
            val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(entry.at))
            toast("\uD83D\uDEE1 Auto-approve: ${entry.accountName} klik \u201C${entry.label}\u201D $time")
            refreshSoft()
        }
        intent?.getStringExtra("openGroupId")?.let { pendingOpenGroupId = it }
        webViews.protectedIds = {
            val ids = mutableSetOf<String>()
            (screen as? Screen.Account)?.let { ids.add(it.id) }
            // Watched auto-approve accounts stay cached (foreground
            // hidden pages; the background service has its own views).
            ids.addAll(aaWatchedIds)
            store.accounts.forEach { acc ->
                val v = webViews.existing(acc.id)
                if (v != null && engine.mountedWebViews.any { it === v }) ids.add(acc.id)
            }
            ids
        }
        webViews.onAvatarUpdated = { refreshSoft() }
        Thread {
            for (i in 0 until AvatarGen.ASSET_COUNT) AvatarGen.assetBitmap(this, i)
        }.start()
        webViews.onRendererGone = { id ->
            if ((screen as? Screen.Account)?.id == id) {
                toast("That account's page was reclaimed by Android. Reopening it…")
                show(Screen.Account(id))
            }
        }
        webViews.fileChooserHandler = { callback, params -> openWebFileChooser(callback, params) }
        webViews.onPopupOpened = { accountId, popup -> showPopup(accountId, popup) }
        webViews.onPopupClosed = { accountId, popup -> hidePopup(accountId, popup) }
        webViews.onHostChanged = { accountId, view, host ->
            if (view === activePopupView) {
                popupHostLabel?.text = host?.let { "Sign in \u00b7 $it" } ?: "Sign in"
            } else if (accountId == accountHostAccountId) {
                val acc = store.account(accountId)
                val route = acc?.proxy?.takeIf { it.isActive }?.let {
                    " \u00b7 proxy ${it.type.label} ${it.host}:${it.port}"
                } ?: " \u00b7 direct"
                accountHostLabel?.text = (host ?: "") + route
            }
        }

        webLayer = FrameLayout(this)
        uiLayer = FrameLayout(this)
        popupLayer = FrameLayout(this).apply { visibility = View.GONE }
        val root = FrameLayout(this)
        root.setBackgroundColor(ui.bg)
        root.addView(webLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(uiLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        root.addView(popupLayer, FrameLayout.LayoutParams(ui.match, ui.match))
        setContentView(root)
        // Update banner from the cached check (no network yet), then
        // the once-a-day check itself. A pending update download from
        // a previous process is picked up again here; one for a
        // version that is no longer newer (update already installed)
        // is forgotten instead of offering the old .apk again.
        currentVersion = UpdateCheck.installedVersion(this)
        updateInfo = UpdateCheck.cachedInfo(this)
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            val pendingVersion = UpdateCheck.pendingDownloadVersion(this)
            if (pendingVersion == null ||
                !UpdateCheck.isNewer(pendingVersion, currentVersion)
            ) {
                UpdateCheck.clearPendingDownload(this)
            } else {
                registerUpdateReceiver()
                val status = downloadStatus(pendingId)
                updateDownloading = status == DownloadManager.STATUS_PENDING ||
                    status == DownloadManager.STATUS_RUNNING ||
                    status == DownloadManager.STATUS_PAUSED
            }
        }
        mainReady = true
        show(Screen.Dashboard)
        pendingOpenGroupId?.let { gid ->
            pendingOpenGroupId = null
            if (store.group(gid) != null) show(Screen.Thread(gid))
        }
        maybeCheckForUpdate()
        // Foreground auto-approve watcher tick: keep hidden pages for
        // ON accounts mounted behind the UI (dashboard included, no
        // need to open each chat), scan them natively every 5s, and
        // collect clicks into the audit log.
        scope.launch {
            while (true) {
                delay(5000)
                aaTickCount++
                if (aaTickCount % 12 == 0) aaRotation++ // rotate / 60s
                refreshAutoApproveWatch()
                val onScreenId = (screen as? Screen.Account)?.id
                for (id in webViews.liveIds()) {
                    val acc = store.account(id)
                    if (acc?.autoApprove == true) {
                        webViews.scanAutoApprove(id, hidden = id != onScreenId)
                    }
                    webViews.drainAutoApproveLog(id)
                    if (id == onScreenId) {
                        AutoApproveService.saveLastUrl(
                            this@MainActivity, id, webViews.existing(id)?.url)
                    }
                }
            }
        }
    }

    private var appForeground = false

    private val pageHealth = HashMap<String, LongArray>() // id -> [lastPing, connectingSince, recoveries, lastRecoverAt]
    private val healthHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val healthTick = object : Runnable {
        override fun run() {
            healthCheck()
            healthHandler.postDelayed(this, 5000)
        }
    }

    private fun onHeartbeat(accountId: String, connecting: Boolean) {
        val now = System.currentTimeMillis()
        val h = pageHealth.getOrPut(accountId) { longArrayOf(now, 0, 0, 0) }
        h[0] = now
        if (connecting) { if (h[1] == 0L) h[1] = now } else { h[1] = 0; h[2] = 0 }
    }

    /** Auto-recover a stuck account page: wake first, reload if it stays stuck. */
    private fun healthCheck() {
        if (!mainReady || !appForeground) return
        val scr = screen as? Screen.Account ?: return
        val acc = store.account(scr.id) ?: return
        val view = webViews.peek(acc.id) ?: return
        val now = System.currentTimeMillis()
        val h = pageHealth[acc.id] ?: return
        val silentFor = now - h[0]
        val connectingFor = if (h[1] > 0) now - h[1] else 0
        val stuck = connectingFor > 12000 || silentFor > 20000
        if (!stuck) return
        if (h[2] >= 3 || now - h[3] < 30000) return
        h[2]++; h[3] = now
        try { view.onResume() } catch (e: Exception) { }
        if (h[2] >= 2 || silentFor > 20000) {
            view.reload()
            toast("Koneksi ${acc.name} dipulihkan (reload otomatis)")
        } else {
            webViews.wakePage(view)
        }
    }

    override fun onResume() {
        appForeground = true
        super.onResume()
        activityResumed = true
        if (!mainReady) return
        healthHandler.removeCallbacks(healthTick)
        healthHandler.postDelayed(healthTick, 3000)
        (screen as? Screen.Account)?.let { scr ->
            webViews.peek(scr.id)?.let { v ->
                try { v.onResume() } catch (e: Exception) { }
                webViews.wakePage(v)
            }
        }
        handleUpdateResume()
        // Cheap when not due: UpdateCheck returns without network
        // traffic unless a day has passed since the last attempt.
        maybeCheckForUpdate()
    }

    override fun onPause() {
        appForeground = false
        activityResumed = false
        healthHandler.removeCallbacks(healthTick)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // The manifest keeps the activity across rotation/split-screen
        // (WebViews must not reload), but the dashboard's swipe-card
        // widths are computed from the window width at build time.
        // Rebuild only the dashboard when that width changed, so a
        // landscape-sized card never sits clipped in portrait (or
        // vice versa). Other screens (forms, WebViews) are untouched;
        // the account search query survives in its field.
        if (mainReady && screen == Screen.Dashboard &&
            newConfig.screenWidthDp > 0 &&
            newConfig.screenWidthDp != dashboardWidthDp
        ) {
            show(Screen.Dashboard)
        }
    }

    override fun onDestroy() {
        updateReceiver?.let { receiver ->
            if (updateReceiverRegistered) {
                try { unregisterReceiver(receiver) } catch (e: Exception) { }
            }
        }
        updateReceiver = null
        updateReceiverRegistered = false
        scope.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // A login popup closes first; only then does Back mean "leave the page".
        val popupId = activePopupAccountId
        if (popupId != null) { webViews.closePopup(popupId); return }
        when (val s = screen) {
            Screen.Dashboard -> super.onBackPressed()
            is Screen.Account -> {
                val view = webViews.existing(s.id)
                if (view != null && view.canGoBack()) view.goBack() else show(Screen.Dashboard)
            }
            is Screen.Thread -> show(Screen.Groups)
            is Screen.GroupSettings ->
                if (s.groupId != null) show(Screen.Thread(s.groupId)) else show(Screen.Groups)
            Screen.Tutorial -> show(Screen.AddAccount)
            is Screen.Proxy -> show(Screen.Manage)
            Screen.ProxyTutorial -> show(proxyTutorialReturn)
            else -> show(Screen.Dashboard)
        }
    }

    // ---- Blocking screen: no multi-profile, no app (never cookie-swap) ----

    private fun blockingScreen(): View {
        val pkg = WebViewCompat.getCurrentWebViewPackage(this)
        val version = pkg?.versionName ?: "unknown"
        val name = pkg?.packageName ?: "unknown"
        return ui.page(
            ui.spacer(48),
            ui.title("WebView update needed"),
            ui.spacer(14),
            ui.label(
                "Muse Switcher keeps every account in its own isolated browser " +
                    "profile, which needs the Multi-Profile API in a current " +
                    "Android System WebView. This device's WebView does not " +
                    "support it, and the app will not fall back to swapping " +
                    "cookies — that is exactly how logins get mixed up."
            ),
            ui.spacer(14),
            ui.cardView(ui.column(
                ui.mutedLabel("Current WebView package"),
                ui.label(name, 15f, ui.text, true),
                ui.spacer(6),
                ui.mutedLabel("Version"),
                ui.label(version, 15f, ui.text, true)
            )),
            ui.spacer(18),
            ui.button("Update Android System WebView", primary = true) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=com.google.android.webview")))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.webview")))
                    } catch (e2: Exception) { toast("No store or browser found on this device.") }
                }
            },
            ui.spacer(12),
            ui.mutedLabel(
                "On some phones WebView comes from Chrome instead — update Chrome " +
                    "if the store says WebView is already current. Emulators need a " +
                    "recent Google APIs / Play system image; old images ship an old " +
                    "WebView. Then reopen Muse Switcher."
            )
        )
    }

    // ---- Screen plumbing ----

    private fun show(sIn: Screen) {
        var s = sIn
        // Android's proxy is process-wide (WebViewManager): opening
        // an account whose route differs while a group round runs
        // would either switch the proxy under the round or load this
        // account through the round's proxy. Refuse honestly instead;
        // same-route accounts open normally.
        if (s is Screen.Account && ::engine.isInitialized && engine.isRunning) {
            val acc = store.account(s.id)
            val applied = webViews.appliedProxyKey()
            if (acc != null && applied != null &&
                webViews.effectiveProxyKey(acc) != applied
            ) {
                alert("Group round running",
                    "A group chat round is running through a different proxy route. " +
                        "Android applies one proxy to the whole app at a time, so this " +
                        "account cannot open until the round finishes (or you cancel it) " +
                        "\u2014 opening it now would send it through the wrong proxy.")
                s = Screen.Dashboard
            }
        }
        val prevScreen = screen
        screen = s
        threadMessages = null; threadScroll = null; threadComposer = null
        threadChips = null; threadActions = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val outgoing: View? = if (uiLayer.childCount > 0) uiLayer.getChildAt(0) else null
        val prevScrollY = (outgoing as? android.widget.ScrollView)?.scrollY ?: 0
        uiLayer.removeAllViews()
        // rzbal fork: persistent two-tab shell. The bottom nav lives
        // OUTSIDE the swapping content, so a tab switch animates only
        // the content area (directional slide + fade) while the nav
        // indicator glides once — no double-nav crossfade, no rebuild.
        // Content views are cached by data signature, checked BEFORE
        // building so a cache hit pays no construction cost.
        val tabSig: String? = when (s) {
            Screen.Dashboard -> currentDashboardSignature()
            Screen.Groups -> currentGroupsSignature()
            else -> null
        }
        if (s == Screen.Dashboard || s == Screen.Groups ||
            s == Screen.Manage || s == Screen.Settings) ensureAvatars()
        val shown: View
        if (tabSig != null) {
            if (tabShell == null) {
                val shell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(ui.bg)
                }
                val content = android.widget.FrameLayout(this)
                val navSlot = android.widget.FrameLayout(this)
                shell.addView(content, LinearLayout.LayoutParams(ui.match, 0, 1f))
                shell.addView(navSlot, LinearLayout.LayoutParams(ui.match, ui.wrap))
                tabShell = shell; tabContent = content; tabNavSlot = navSlot
            }
            val shell = tabShell!!
            val content = tabContent!!
            val tabHit = cachedTabRoots[s]?.takeIf { it.first == tabSig }?.second
            val contentView: View
            if (tabHit != null) {
                contentView = tabHit
                (contentView.parent as? ViewGroup)?.removeView(contentView)
            } else {
                contentView = if (s == Screen.Dashboard) {
                    dashboardSignature = currentDashboardSignature(); dashboardScreen()
                } else groupsScreen()
                cachedTabRoots[s] = tabSig to contentView
            }
            val outgoingContent: View? =
                if (content.childCount > 0) content.getChildAt(0) else null
            content.removeAllViews()
            val wasTab = prevScreen == Screen.Dashboard || prevScreen == Screen.Groups
            if (outgoingContent != null && outgoingContent !== contentView && wasTab) {
                content.addView(outgoingContent, FrameLayout.LayoutParams(ui.match, ui.match))
            }
            content.addView(contentView, FrameLayout.LayoutParams(ui.match, ui.match))
            if (tabNavSlot!!.childCount == 0) {
                tabNavSlot!!.addView(buildNav(),
                    FrameLayout.LayoutParams(ui.match, ui.wrap))
            }
            updateNav(s == Screen.Groups)
            uiLayer.addView(shell, FrameLayout.LayoutParams(ui.match, ui.match))
            shown = shell
            // Directional slide: Grup enters from the right, Chat from
            // the left; outgoing drifts the opposite way and fades.
            val dir = if (s == Screen.Groups) 1f else -1f
            val slide = ui.dp(36).toFloat()
            val ease = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            contentView.alpha = 0f
            contentView.translationX = slide * dir
            contentView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            contentView.animate().alpha(1f).translationX(0f)
                .setDuration(260).setInterpolator(ease)
                .withEndAction { contentView.setLayerType(View.LAYER_TYPE_NONE, null) }
                .start()
            if (outgoingContent != null && outgoingContent !== contentView &&
                outgoingContent.parent === content
            ) {
                outgoingContent.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                outgoingContent.animate().alpha(0f).translationX(-slide * dir)
                    .setDuration(260).setInterpolator(ease)
                    .withEndAction {
                        content.removeView(outgoingContent)
                        outgoingContent.alpha = 1f
                        outgoingContent.translationX = 0f
                        outgoingContent.setLayerType(View.LAYER_TYPE_NONE, null)
                    }.start()
            }
        } else {
            val view = when (s) {
                Screen.AddAccount -> addAccountScreen()
                Screen.Manage -> manageScreen()
                Screen.Tutorial -> tutorialScreen()
                Screen.ProxyTutorial -> proxyTutorialScreen()
                is Screen.Proxy -> proxyScreen(s.id)
                Screen.Settings -> settingsScreen()
                is Screen.Account -> accountScreen(s.id)
                is Screen.Thread -> threadScreen(s.groupId)
                is Screen.GroupSettings -> groupSettingsScreen(s.groupId)
                else -> dashboardScreen()
            }
            uiLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
            shown = view
            // Same-screen refresh (e.g. toggling auto-approve inside
            // Settings): keep the scroll position instead of jumping
            // back to the top.
            if (prevScreen == s && prevScrollY > 0 && view is android.widget.ScrollView) {
                view.post { view.scrollTo(0, prevScrollY) }
            }
        }
        // rzbal fork: gentle screen transitions (forward slides in,
        // back slides back, tab switches crossfade).
        val topLevel = s == Screen.Dashboard || s == Screen.Groups
        val prevTop = prevScreen == Screen.Dashboard || prevScreen == Screen.Groups
        val dx = when {
            topLevel && prevTop -> 0f
            topLevel -> -ui.dp(28).toFloat()
            else -> ui.dp(28).toFloat()
        }
        val tabSwitch = topLevel && prevTop
        if (!tabSwitch && prevScreen != s) {
            shown.alpha = 0f
            shown.translationX = dx
            shown.translationY = ui.dp(6).toFloat()
            shown.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            val ease = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            shown.animate().alpha(1f).translationX(0f).translationY(0f)
                .setDuration(260).setInterpolator(ease)
                .withEndAction { shown.setLayerType(View.LAYER_TYPE_NONE, null) }
                .start()
        }
        refreshAutoApproveWatch()
        syncWebLayer()
        // WG tunnels that died with the previous process restart here,
        // after the screen is up — never during view construction.
        if ((s == Screen.Manage || s == Screen.Settings) && prevScreen != s) {
            uiLayer.postDelayed({
                for (acc in store.accounts) ensureWgRunning(acc)
            }, 350)
        }
    }

    /**
     * Foreground watcher: mount hidden pages (behind the UI, in
     * webLayer) for auto-approve accounts so approvals are clicked
     * from the dashboard / another account, without opening each
     * chat. Max 4 at a time; when more are ON the batch rotates
     * every 60 seconds (aaRotation, advanced by the tick loop).
     *
     * Android's proxy is process-wide, so only accounts sharing one
     * route can be watched together: with an account on screen that
     * is its route (other-route accounts are paused, never fetched
     * through the wrong proxy); on the dashboard the batch is one
     * route group at a time and the proxy is applied (awaited)
     * before any page in the batch loads. Existing pages are never
     * navigated or reloaded here; a never-opened account loads
     * muse.ai root, whose global Approvals panel the hidden watcher
     * opens itself. Group rounds own the route while they run, so
     * the watcher does not create pages or switch proxy then.
     */
    private fun refreshAutoApproveWatch() {
        if (!::webViews.isInitialized || !::engine.isInitialized) return
        val aa = store.accounts.filter { it.autoApprove }
        if (aa.isEmpty()) {
            if (aaWatchedIds.isNotEmpty()) { aaWatchedIds = emptyList(); syncWebLayer() }
            return
        }
        if (engine.isRunning) return
        val onScreenId = (screen as? Screen.Account)?.id
        val onScreen = onScreenId?.let { store.account(it) }
        val batch: List<MuseAccount> = if (onScreen != null) {
            val key = webViews.effectiveProxyKey(onScreen)
            aa.filter { webViews.effectiveProxyKey(it) == key }.take(4)
        } else {
            // Route groups in account order, chunked to 4; rotate.
            val groups = aa.groupBy { webViews.effectiveProxyKey(it) }
                .values.flatMap { it.chunked(4) }
            groups[aaRotation % groups.size]
        }
        val batchIds = batch.map { it.id }
        // Pause ON accounts outside the batch (wrong route / rotated
        // out) so their pages cannot fetch through another route;
        // resume the batch. The on-screen page is never paused.
        for (acc in aa) {
            val v = webViews.existing(acc.id) ?: continue
            if (acc.id == onScreenId) continue
            try {
                if (acc.id in batchIds) v.onResume() else v.onPause()
            } catch (e: Exception) { }
        }
        if (batchIds == aaWatchedIds &&
            batch.all { webViews.existing(it.id) != null }) {
            syncWebLayer()
            return
        }
        aaWatchedIds = batchIds
        if (onScreen != null) {
            // Route already applied for the on-screen account; batch
            // shares it, so creating pages cannot leak routes.
            batch.forEach { webViews.webView(it) }
            syncWebLayer()
        } else {
            val first = batch.firstOrNull() ?: return
            scope.launch {
                if (webViews.prepareProxyFor(first)) {
                    // Still the wanted batch and still no account open?
                    if (aaWatchedIds == batchIds && screen !is Screen.Account) {
                        batch.forEach { webViews.webView(it) }
                        syncWebLayer()
                    }
                }
            }
        }
    }

    private var dashboardSignature: String = ""
    private var cachedTabRoots = HashMap<Screen, Pair<String, View>>()
    private var tabShell: LinearLayout? = null
    private var tabContent: android.widget.FrameLayout? = null
    private var tabNavSlot: android.widget.FrameLayout? = null

    /** Coarse age bucket matching Ui.relativeTime granularity, so a
     *  cached card's "dicek X lalu" text and stale highlight refresh
     *  as time passes instead of freezing at build time. */
    private fun ageBucket(millis: Long): Long {
        if (millis <= 0) return -1
        val diff = System.currentTimeMillis() - millis
        return when {
            diff < 60_000 -> 0
            diff < 3_600_000 -> diff / 60_000
            diff < 86_400_000 -> 100 + diff / 3_600_000
            else -> 200 + diff / 86_400_000
        }
    }

    private fun currentGroupsSignature(): String {
        val sb = StringBuilder()
        for (g in store.groups) {
            sb.append(g.id).append(':').append(g.name).append(':')
                .append(g.workflowMode.label).append(':')
            // Member identity, not just count: the card shows member
            // names and an avatar stack, so swapping a member (same
            // count) or renaming an account must rebuild the card.
            for (m in g.members) {
                val a = store.account(m.accountId)
                sb.append(m.accountId).append('=').append(a?.name ?: "?").append('@')
                    .append(a?.avatarSeed ?: -1).append('#')
                    .append(a?.colorHex ?: "-").append(',')
            }
            val last = g.messages.lastOrNull()
            sb.append(':').append(g.messages.size).append(':')
                .append(last?.date ?: 0).append(':')
                .append(last?.content?.hashCode() ?: 0).append(':')
                .append(last?.senderName ?: "-").append(':')
                .append(last?.isUser ?: false).append('|')
        }
        sb.append(engine.runningGroupId ?: "-")
        return sb.toString()
    }

    private fun currentDashboardSignature(): String {
        val sb = StringBuilder()
        sb.append(store.accounts.size).append('|')
        for (acc in store.accounts) {
            sb.append(acc.id).append(':').append(acc.name).append(':')
                .append(acc.cookies.size).append(':')
                .append(acc.proxy?.badgeText ?: "-").append(':')
                .append(acc.autoApprove).append(':')
                .append(acc.autoApproveModeLabel).append(':')
                .append(acc.avatarSeed).append(':')
                .append(acc.colorHex).append(':')
                .append(acc.email ?: "-").append(':')
                .append('|')
            val q = store.quota[acc.id]
            // Structural only: quota values patch in place (bal: the
            // standby dashboard kept glitch-refreshing on every quota
            // read). Rebuild only when card shape changes.
            sb.append(if (q == null) 0 else 1).append(':')
                .append(if (q?.planRemainingPercent != null) 1 else 0).append(':')
                .append(if (q?.extraRemainingPercent != null) 1 else 0).append(':')
                .append(if ((q?.planRemainingPercent ?: 100) <= 20) 1 else 0).append(':')
                .append(q?.planLabel ?: "-").append(':')
                .append(q?.extraLabel ?: "-").append('|')
        }
        // The Grup tab dot reflects a running round; without this the
        // cached Chat root keeps a stale dot state across tab switches.
        sb.append(engine.runningGroupId ?: "-").append('|')
        sb.append(updateInfo?.version ?: "-")
        return sb.toString()
    }

    /** Quota values update in place — no rebuild, no glitch, scroll kept. */
    private fun patchDashboardCards() {
        avgPlanQuota()?.let { avg ->
            heroAvgView?.let { if (it.text.toString() != "$avg%") it.text = "$avg%" }
            heroAvgBar?.setPercent(avg, android.graphics.Color.WHITE)
        }
        for (acc in store.accounts) {
            val refs = dashRefs[acc.id] ?: continue
            val snap = store.quota[acc.id]
            if (snap == null) {
                refs.chevron.text = if (webViews.quota.isRefreshing(acc.id)) "…" else "›"
                continue
            }
            val stale = System.currentTimeMillis() - snap.checkedAt > 30 * 60_000
            val subtitle = listOfNotNull(
                snap.planSubtext?.takeIf { it.isNotBlank() },
                "dicek " + ui.relativeTime(snap.checkedAt)
            ).joinToString(" · ")
            if (refs.subtitle.text.toString() != subtitle) refs.subtitle.text = subtitle
            refs.subtitle.setTextColor(if (stale) 0xFFFF9F0A.toInt() else ui.muted)
            refs.chevron.text = if (webViews.quota.isRefreshing(acc.id)) "…" else "›"
            snap.planRemainingPercent?.let { pct ->
                refs.planPct?.let { it.text = "$pct%"; it.setTextColor(ui.quotaColor(pct)) }
                refs.planBar?.setPercent(pct, ui.quotaColor(pct))
            }
            snap.extraRemainingPercent?.let { pct ->
                refs.extraPct?.let { it.text = "$pct%"; it.setTextColor(ui.extraColor(pct)) }
                refs.extraBar?.setPercent(pct, ui.extraColor(pct))
                val tokens = snap.extraValue?.let {
                    Regex("\\(([^)]+)\\)").find(it)?.groupValues?.get(1)
                }
                refs.extraLabel?.text = (snap.extraLabel ?: "Extra") + (tokens?.let { " · $it" } ?: "")
            }
        }
    }

    /** Streaming/quota updates: patch the thread in place, redraw simple screens. */
    private fun refreshSoft() {
        when (val s = screen) {
            is Screen.Thread -> updateThread(s.groupId)
            Screen.Dashboard -> if (!engine.isRunning) {
                val sig = currentDashboardSignature()
                if (sig != dashboardSignature) {
                    dashboardSignature = sig
                    val y = dashScroll?.scrollY ?: 0
                    show(Screen.Dashboard)
                    dashScroll?.post { dashScroll?.scrollTo(0, y) }
                } else {
                    patchDashboardCards()
                }
            }
            else -> { }
        }
        if (engine.isRunning) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncWebLayer() {
        // Group waves and hidden auto-approve watcher pages stay
        // attached behind the UI; the account on screen owns its
        // WebView in the UI layer instead.
        val onScreen = (screen as? Screen.Account)?.let { webViews.existing(it.id) }
        val watched = aaWatchedIds.mapNotNull { webViews.existing(it) }
        val wanted = (engine.mountedWebViews + watched)
            .distinct().filter { it !== onScreen }
        val current = (0 until webLayer.childCount).map { webLayer.getChildAt(it) }
        for (child in current) if (wanted.none { it === child }) {
            webLayer.removeView(child)
            // Perf (restored from v1.12.61): a page no longer mounted
            // (round finished) pauses instead of idling at full speed
            // behind the UI. Mounted member pages are resumed above
            // and at job start, so a running round is never paused.
            try { (child as? android.webkit.WebView)?.onPause() } catch (e: Exception) { }
        }
        for (view in wanted) {
            if (view.parent !== webLayer) {
                (view.parent as? ViewGroup)?.removeView(view)
                webLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
            }
            view.visibility = View.VISIBLE
            try { view.onResume() } catch (e: Exception) { }
        }
    }

    // ---- Login popup (window.open / target=_blank), same-profile ----

    private fun showPopup(accountId: String, popup: WebView) {
        val layer = popupLayer ?: return
        // One popup visible at a time; a replaced popup is destroyed by the
        // manager, which calls hidePopup first, so detach anything stale.
        layer.removeAllViews()
        activePopupAccountId = accountId
        activePopupView = popup
        (popup.parent as? ViewGroup)?.removeView(popup)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
        }
        val hostLabel = ui.label("Sign in", 16f, ui.text, true)
        popupHostLabel = hostLabel
        // rzbal fork: tap the header (or Copy) to copy the popup's link.
        val copyLink = {
            val url = activePopupView?.url
            if (!url.isNullOrEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("link", url))
                toast("Link disalin: $url")
            }
        }
        hostLabel.setOnClickListener { copyLink() }
        hostLabel.setOnLongClickListener { copyLink(); true }
        bar.addView(hostLabel, ui.lp(0, weight = 1f))
        bar.addView(ui.button("\u21BB") { activePopupView?.reload() }, ui.lp(ui.dp(46), end = 8))
        bar.addView(ui.button("Copy link") { copyLink() }, ui.lp(ui.wrap, end = 8))
        bar.addView(ui.button("Close") { webViews.closePopup(accountId) }, ui.lp(ui.wrap))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(popup, LinearLayout.LayoutParams(ui.match, 0, 1f))
        layer.addView(col, FrameLayout.LayoutParams(ui.match, ui.match))
        layer.visibility = View.VISIBLE
    }

    private fun hidePopup(accountId: String, popup: WebView) {
        if (activePopupView !== popup) return
        activePopupAccountId = null
        activePopupView = null
        popupHostLabel = null
        popupLayer?.removeAllViews()
        popupLayer?.visibility = View.GONE
    }

    /** This account's WireGuard tunnel port (allocated, legacy hash as fallback). */
    private fun wgPortOf(acc: MuseAccount): Int =
        if (acc.wgPort > 0) acc.wgPort else WireGuardManager.portFor(acc.id)

    /**
     * Give every WireGuard account a unique tunnel port. v1.12.76
     * derived the port from a hash into 400 slots, so two accounts
     * could share one port and route through each other's tunnel;
     * adopt the stored local proxy port when it is free, reallocate
     * on collision, and keep the proxy pointed at the final port.
     */
    private fun ensureWgPorts() {
        val used = mutableSetOf<Int>()
        var changed = false
        for (acc in store.accounts) {
            if (acc.wgConfName == null) continue
            var p = acc.wgPort
            if (p <= 0) {
                val px = acc.proxy
                p = if (px != null && px.host == "127.0.0.1" && px.type == ProxyType.SOCKS5) px.port else 0
            }
            if (p <= 0 || p in used) {
                p = WireGuardManager.allocatePort(used, probeOpen = false)
            }
            if (acc.wgPort != p) { acc.wgPort = p; changed = true }
            used.add(p)
            val px = acc.proxy
            if (px != null && px.host == "127.0.0.1" && px.type == ProxyType.SOCKS5 && px.port != p) {
                acc.proxy = px.copy(port = p); changed = true
            }
        }
        if (changed) store.saveAccounts()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun styleDialog(d: AlertDialog): AlertDialog {
        d.window?.setBackgroundDrawable(ui.rounded(ui.card, 24, ui.line))
        d.window?.setDimAmount(0.6f)
        val w = (resources.displayMetrics.widthPixels * 0.92f).toInt()
        d.window?.setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        d.setOnShowListener {
            val decor = d.window?.decorView ?: return@setOnShowListener
            decor.alpha = 0f; decor.scaleX = 0.96f; decor.scaleY = 0.96f
            decor.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        return d
    }

    private fun alert(title: String, message: String) {
        if (isFinishing || isDestroyed) return
        try {
            styleDialog(AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setPositiveButton("OK", null).create()).show()
        } catch (e: Exception) { /* window gone; never crash for a dialog */ }
    }

    private fun confirm(title: String, message: String, action: String, onYes: () -> Unit) {
        if (isFinishing || isDestroyed) return
        try {
            styleDialog(AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(action) { _, _ -> onYes() }
                .create()).show()
        } catch (e: Exception) { /* window gone; never crash for a dialog */ }
    }

    private fun header(title: String, back: (() -> Unit)? = null): View {
        // Same sizing as the account header everywhere (bal, 20 Dec):
        // 46x38 icon back button, 38-tall row, glyph centred.
        val row = ui.row()
        row.minimumHeight = ui.dp(40)
        if (back != null) {
            row.addView(ui.iconButton(Ui.Icon.BACK, sizeDp = 40, description = "Back") { back() },
                ui.lp(ui.dp(40), ui.dp(40), end = 12))
        }
        row.addView(ui.title(title, 22f), ui.lp(0, weight = 1f))
        return row
    }

    // ---- Dashboard ----

    private fun quotaRows(acc: MuseAccount): View {
        val snap = store.quota[acc.id]
        val col = ui.column()
        if (snap == null) {
            // iOS quotaSection, unchecked: tinted box, "Open to check quota · last opened …".
            val box = ui.row()
            box.background = ui.rounded(ui.line, 12)
            box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            box.addView(ui.mutedLabel("◉", 15f))
            val text = if (webViews.quota.isRefreshing(acc.id)) "Checking quota…"
            else "Open to check quota" + (acc.lastOpenedAt?.let { " · last opened " + ui.relativeTime(it) } ?: "")
            box.addView(ui.mutedLabel(text, 15f), ui.lp(0, weight = 1f, start = 8))
            col.addView(box)
            return col
        }
        // One QuotaMeter per row, like iOS Theme.QuotaMeter: label + "% left"
        // on top, the bar under it, then value + subtext as a caption.
        fun addRow(label: String?, value: String?, sub: String?, remaining: Int?) {
            if (label == null && value == null) return
            val r = ui.row()
            r.addView(ui.label(label ?: "Quota", 15f, ui.text, true), ui.lp(0, weight = 1f))
            if (remaining != null) {
                r.addView(ui.label("$remaining% left", 15f, ui.quotaColor(remaining), true))
            } else if (!value.isNullOrEmpty()) {
                r.addView(ui.label(value, 15f, ui.text, true))
            }
            col.addView(r)
            if (remaining != null) {
                col.addView(ui.spacer(6)); col.addView(ui.quotaBar(remaining, barKey = acc.id + ":" + (label ?: "quota")))
            }
            val detail = listOfNotNull(
                if (remaining != null) value?.takeIf { it.isNotBlank() } else null,
                sub?.takeIf { it.isNotBlank() }
            ).joinToString(" · ")
            if (detail.isNotEmpty()) {
                col.addView(ui.spacer(6)); col.addView(ui.mutedLabel(detail, 12f))
            }
            col.addView(ui.spacer(12))
        }
        addRow(snap.planLabel, snap.planValue, snap.planSubtext, snap.planRemainingPercent)
        addRow(snap.extraLabel, snap.extraValue, snap.extraSubtext, snap.extraRemainingPercent)
        col.addView(ui.mutedLabel(
            "◷ " + (if (webViews.quota.isRefreshing(acc.id)) "Refreshing… · " else "") +
                "Checked " + ui.relativeTime(snap.checkedAt), 12f
        ))
        return col
    }

    private var lastNavGrup: Boolean? = null
    private var lastNavTapAt: Long = 0

    /** rzbal fork bottom navigation: floating Chat / Grup pill with a
     *  sliding gradient indicator, icons, and a running dot on Grup. */
    // Persistent bottom nav: built once, state updated in place.
    // (Rebuilding it per switch made the indicator snap mid-animation:
    // the layout listener re-fired after the width change and reset
    // translationX, killing the glide.)
    private var navIndicator: View? = null
    private var navChatGlyph: Ui.IconDrawable? = null
    private var navChatLabel: TextView? = null
    private var navGrupGlyph: Ui.IconDrawable? = null
    private var navGrupLabel: TextView? = null
    private var navGrupDot: View? = null
    private var navGrupActive: Boolean = false
    private var navHalf: Int = 0

    private fun buildNav(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundColor(ui.bg)
            setPadding(ui.dp(20), ui.dp(6), ui.dp(20), ui.dp(14))
            clipToPadding = false
        }
        val pill = android.widget.FrameLayout(this).apply {
            background = ui.rounded(ui.card, 30, ui.line)
            setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6))
            ui.elevate(this, 8)
        }
        val indicator = View(this).apply {
            background = ui.heroFill(24, android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT)
        }
        navIndicator = indicator
        pill.addView(indicator, android.widget.FrameLayout.LayoutParams(0, ui.dp(48)).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tab(icon: Ui.Icon, label: String, target: Screen, isGrup: Boolean): View {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(ui.dp(8), ui.dp(12), ui.dp(8), ui.dp(12))
                isClickable = true
                contentDescription = label
                setOnClickListener {
                    if (navGrupActive == isGrup) return@setOnClickListener
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastNavTapAt < 350) return@setOnClickListener
                    lastNavTapAt = now
                    haptic(android.view.HapticFeedbackConstants.CLOCK_TICK)
                    animate().scaleX(0.94f).scaleY(0.94f).setDuration(70)
                        .withEndAction {
                            animate().scaleX(1f).scaleY(1f).setDuration(220)
                                .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
                        }.start()
                    show(target)
                }
            }
            val gd = ui.IconDrawable(icon, ui.muted, 20)
            val g = android.widget.ImageView(this).apply { setImageDrawable(gd) }
            val l = ui.label(label, 14f, ui.muted, true)
            cell.addView(g, ui.lp(ui.dp(20), ui.dp(20)))
            cell.addView(l, ui.lp(ui.wrap, start = 8))
            if (isGrup) {
                navGrupGlyph = gd; navGrupLabel = l
                val d = View(this).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(ui.success)
                        setStroke(ui.dp(2), ui.card)
                    }
                    visibility = View.GONE
                }
                navGrupDot = d
                cell.addView(d, ui.lp(ui.dp(10), ui.dp(10), start = 7))
            } else {
                navChatGlyph = gd; navChatLabel = l
            }
            return cell
        }
        tabs.addView(tab(Ui.Icon.CHAT, "Chat", Screen.Dashboard, false), ui.lp(0, weight = 1f))
        tabs.addView(tab(Ui.Icon.GROUP, "Grup", Screen.Groups, true), ui.lp(0, weight = 1f))
        pill.addView(tabs, android.widget.FrameLayout.LayoutParams(ui.match, ui.dp(48)).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        // Size the indicator once; never touch translationX here again.
        pill.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val innerW = pill.width - pill.paddingLeft - pill.paddingRight
            if (innerW <= 0) return@addOnLayoutChangeListener
            val half = innerW / 2
            if (half == navHalf) return@addOnLayoutChangeListener
            val first = navHalf == 0
            navHalf = half
            val lp = indicator.layoutParams as android.widget.FrameLayout.LayoutParams
            lp.width = half; indicator.layoutParams = lp
            if (first) indicator.translationX = if (navGrupActive) half.toFloat() else 0f
        }
        outer.addView(pill, LinearLayout.LayoutParams(ui.match, ui.dp(60)))
        return outer
    }

    private fun updateNav(grupActive: Boolean) {
        navGrupActive = grupActive
        val white = android.graphics.Color.WHITE
        navChatGlyph?.color = if (!grupActive) white else ui.muted
        navChatLabel?.setTextColor(if (!grupActive) white else ui.muted)
        navGrupGlyph?.color = if (grupActive) white else ui.muted
        navGrupLabel?.setTextColor(if (grupActive) white else ui.muted)
        navGrupDot?.visibility = if (engine.runningGroupId != null) View.VISIBLE else View.GONE
        val ind = navIndicator ?: return
        if (navHalf <= 0) return
        ind.animate().cancel()
        ind.animate().translationX(if (grupActive) navHalf.toFloat() else 0f)
            .setDuration(420)
            .setInterpolator(android.view.animation.PathInterpolator(0.3f, 1.25f, 0.4f, 1f))
            .start()
    }

    private class DashRefs(
        val subtitle: android.widget.TextView,
        val chevron: android.widget.TextView,
        val planPct: android.widget.TextView?,
        val planBar: Ui.QuotaBarView?,
        val extraPct: android.widget.TextView?,
        val extraBar: Ui.QuotaBarView?,
        val extraLabel: android.widget.TextView?
    )
    private val dashRefs = HashMap<String, DashRefs>()
    private var dashScroll: android.widget.ScrollView? = null
    private var heroAvgView: TextView? = null
    private var heroAvgBar: Ui.QuotaBarView? = null

    /** Shared tab-root header: big title + subtitle, round icon actions. */
    private fun tabHeader(title: String, subtitle: String, onAdd: () -> Unit): View {
        val titleRow = ui.row()
        titleRow.addView(ui.screenTitle(title, subtitle), ui.lp(0, weight = 1f))
        titleRow.addView(ui.iconButton(Ui.Icon.MENU, sizeDp = 42, description = "Kelola akun") {
            manageSelected.clear(); show(Screen.Manage)
        }, ui.lp(ui.dp(42), ui.dp(42), end = 8))
        titleRow.addView(ui.iconButton(Ui.Icon.GEAR, sizeDp = 42, description = "Settings") {
            show(Screen.Settings)
        }, ui.lp(ui.dp(42), ui.dp(42), end = 8))
        titleRow.addView(ui.iconButton(Ui.Icon.PLUS, primary = true, sizeDp = 42, description = "Tambah") {
            onAdd()
        }, ui.lp(ui.dp(42), ui.dp(42)))
        return titleRow
    }

    private fun avgPlanQuota(): Int? {
        val vals = store.accounts.mapNotNull { store.quota[it.id]?.planRemainingPercent }
        return if (vals.isEmpty()) null else vals.sum() / vals.size
    }

    /** Gradient summary card on top of the dashboard. */
    private fun dashboardHero(n: Int, loggedIn: Int): View {
        val inner = ui.column()
        val top = ui.row()
        top.addView(ui.ghostIcon(Ui.Icon.BOLT, 40))
        val tc = ui.column()
        tc.addView(ui.whiteLabel("Ringkasan kuota", 16f, 255, true))
        tc.addView(ui.whiteLabel("$n akun terhubung", 12.5f, 215))
        top.addView(tc, ui.lp(0, weight = 1f, start = 12))
        top.addView(ui.ghostPillButton("\u21BB  Cek kuota") {
            haptic(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            refreshLiveQuota()
            toast("Mengecek kuota semua akun…")
        })
        inner.addView(top)
        inner.addView(ui.spacer(18))
        val avg = avgPlanQuota()
        val low = store.accounts.count { (store.quota[it.id]?.planRemainingPercent ?: 100) <= 20 }
        val stats = ui.row()
        val (avgCol, avgView) = ui.heroStat(avg?.let { "$it%" } ?: "—", "Rata-rata sisa")
        heroAvgView = avgView
        stats.addView(avgCol, ui.lp(0, weight = 1f))
        stats.addView(View(this).apply { setBackgroundColor(android.graphics.Color.argb(56, 255, 255, 255)) },
            ui.lp(ui.dp(1), ui.dp(34), end = 14))
        stats.addView(ui.heroStat("$loggedIn/$n", "Login aktif").first, ui.lp(0, weight = 1f))
        stats.addView(View(this).apply { setBackgroundColor(android.graphics.Color.argb(56, 255, 255, 255)) },
            ui.lp(ui.dp(1), ui.dp(34), end = 14))
        stats.addView(ui.heroStat("$low", "Kuota rendah").first, ui.lp(0, weight = 1f))
        inner.addView(stats)
        inner.addView(ui.spacer(16))
        // Average bar on a translucent track (white fill reads on gradient).
        val bar = ui.QuotaBarView(6)
        bar.setPercent(avg ?: 0, android.graphics.Color.WHITE)
        heroAvgBar = bar
        inner.addView(bar)
        return ui.heroCard(inner)
    }

    private fun dashboardScreen(): View {
        val col = ui.column()
        val n = store.accounts.size
        val loggedIn = store.accounts.count { it.cookies.isNotEmpty() }
        heroAvgView = null; heroAvgBar = null

        // Header: big title + count, menu (Manage), gear (Settings), + (add account).
        col.addView(tabHeader("Muse",
            if (n == 0) "Belum ada akun" else "$n akun · $loggedIn login") { show(Screen.AddAccount) })
        col.addView(ui.spacer(18))

        updateInfo?.let { info ->
            col.addView(updateBanner(info))
            col.addView(ui.spacer(16))
        }

        if (n > 0) {
            col.addView(dashboardHero(n, loggedIn))
            col.addView(ui.spacer(22))
            val sec = ui.row()
            sec.addView(ui.sectionLabel("Akun"), ui.lp(0, weight = 1f))
            sec.addView(ui.countPill("$n"))
            col.addView(sec)
            col.addView(ui.spacer(10))
        }

        if (n == 0) {
            val empty = ui.column()
            empty.gravity = Gravity.CENTER_HORIZONTAL
            empty.setPadding(0, ui.dp(12), 0, ui.dp(4))
            empty.addView(ui.gradientTile("\uD83D\uDC65", 84, 34f, 28))
            empty.addView(ui.spacer(18))
            empty.addView(ui.label("Belum ada akun", 20f, ui.text, true))
            empty.addView(ui.spacer(6))
            val desc = ui.mutedLabel(
                "Tambahkan akun Muse pertama, atau import backup cookies dari app lama — tanpa login ulang.", 15f)
            desc.gravity = Gravity.CENTER
            empty.addView(desc)
            empty.addView(ui.spacer(16))
            empty.addView(ui.button("+ Tambah akun", primary = true) { show(Screen.AddAccount) }, ui.lp(ui.match))
            empty.addView(ui.spacer(8))
            empty.addView(ui.textButton("Import backup") { pickImportFile() })
            col.addView(ui.cardView(empty))
        } else {


            // Compact vertical account cards.
            for (acc in store.accounts) {
                val snap = store.quota[acc.id]
                val inner = ui.column()
                val r = ui.row()
                r.addView(ui.accountAvatar(acc, 46))
                val names = ui.column()
                val nameRow = ui.row()
                nameRow.addView(ui.label(acc.name, 16f, ui.text, true).apply {
                    maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                }, ui.lp(ui.wrap).apply { weight = 0f })
                val proxy = acc.proxy
                if (proxy != null) {
                    nameRow.addView(ui.badge(proxy.badgeText, proxy.enabled), ui.lp(ui.wrap, start = 8))
                } else {
                    nameRow.addView(ui.badge("Direct", false), ui.lp(ui.wrap, start = 8))
                }
                if (acc.autoApprove) {
                    nameRow.addView(ui.badge("\uD83D\uDEE1 ${acc.autoApproveModeLabel}", true), ui.lp(ui.wrap, start = 6))
                }
                val planPct = snap?.planRemainingPercent
                if (planPct != null && planPct <= 20) {
                    val low = ui.label("Kuota rendah", 11f,
                        if (planPct <= 10) ui.danger else ui.warn, true)
                    val lowC = if (planPct <= 10) ui.danger else ui.warn
                    low.background = ui.rounded(ui.withAlpha(lowC, if (ui.dark) 40 else 28), 10)
                    low.setPadding(ui.dp(8), ui.dp(3), ui.dp(8), ui.dp(3))
                    nameRow.addView(low, ui.lp(ui.wrap, start = 6))
                }
                names.addView(nameRow)
                val stale = snap != null && System.currentTimeMillis() - snap.checkedAt > 30 * 60_000
                val subtitle = when {
                    acc.cookies.isEmpty() -> "Belum login"
                    snap != null -> listOfNotNull(
                        snap.planSubtext?.takeIf { it.isNotBlank() },
                        "dicek " + ui.relativeTime(snap.checkedAt)
                    ).joinToString(" · ")
                    else -> acc.email ?: "Login"
                }
                val subtitleView = if (stale) ui.label(subtitle, 12f, 0xFFFF9F0A.toInt())
                    else ui.mutedLabel(subtitle, 12f)
                names.addView(subtitleView)
                r.addView(names, ui.lp(0, weight = 1f, start = 12))
                val chevronView = ui.mutedLabel(
                    if (webViews.quota.isRefreshing(acc.id)) "…" else "›", 20f)
                chevronView.gravity = Gravity.CENTER
                chevronView.background = ui.rounded(ui.cardHi, 14)
                r.addView(chevronView, ui.lp(ui.dp(28), ui.dp(28), start = 6))
                inner.addView(r)
                inner.addView(ui.spacer(12))
                if (snap == null) {
                    dashRefs[acc.id] = DashRefs(subtitleView, chevronView, null, null, null, null, null)
                    inner.addView(ui.mutedLabel(
                        if (webViews.quota.isRefreshing(acc.id)) "Memuat kuota…"
                        else "Buka akun untuk memuat kuota" +
                            (acc.lastOpenedAt?.let { " · terakhir dibuka " + ui.relativeTime(it) } ?: ""), 12f))
                } else {
                    // Two bars: Free plan + Extra, both readable at a glance.
                    var planPctView: android.widget.TextView? = null
                    var planBarView: Ui.QuotaBarView? = null
                    var extraPctView: android.widget.TextView? = null
                    var extraBarView: Ui.QuotaBarView? = null
                    var extraLabelView: android.widget.TextView? = null
                    snap.planRemainingPercent?.let { pct ->
                        val lr = ui.row()
                        lr.addView(ui.mutedLabel(snap.planLabel ?: "Free plan", 11f), ui.lp(0, weight = 1f))
                        planPctView = ui.label("$pct%", 12f, ui.quotaColor(pct), true)
                            .also { it.fontFeatureSettings = "tnum" }
                        lr.addView(planPctView)
                        inner.addView(lr)
                        inner.addView(ui.spacer(5))
                        planBarView = ui.QuotaBarView(9).also { it.setPercent(pct, ui.quotaColor(pct)) }
                        inner.addView(planBarView)
                    }
                    snap.extraRemainingPercent?.let { pct ->
                        inner.addView(ui.spacer(10))
                        val tokens = snap.extraValue?.let {
                            Regex("\\(([^)]+)\\)").find(it)?.groupValues?.get(1)
                        }
                        val lr = ui.row()
                        extraLabelView = ui.mutedLabel(
                            (snap.extraLabel ?: "Extra") + (tokens?.let { " · $it" } ?: ""), 11f)
                        lr.addView(extraLabelView, ui.lp(0, weight = 1f))
                        extraPctView = ui.label("$pct%", 12f, ui.extraColor(pct), true)
                            .also { it.fontFeatureSettings = "tnum" }
                        lr.addView(extraPctView)
                        inner.addView(lr)
                        inner.addView(ui.spacer(5))
                        extraBarView = ui.QuotaBarView(7).also { it.setPercent(pct, ui.extraColor(pct)) }
                        inner.addView(extraBarView)
                    }
                    dashRefs[acc.id] = DashRefs(subtitleView, chevronView, planPctView, planBarView, extraPctView, extraBarView, extraLabelView)

                }
                val striped = ui.row()
                val stripe = View(this)
                stripe.background = ui.rounded(
                    try { android.graphics.Color.parseColor(acc.colorHex) } catch (e: Exception) { ui.accent }, 3)
                striped.addView(stripe, ui.lp(ui.dp(4), ui.match))
                striped.addView(inner, ui.lp(0, weight = 1f, start = 12))
                val card = ui.compactCard(striped) { show(Screen.Account(acc.id)) }
                card.contentDescription = acc.name
                if (dashStaggerDone.add(acc.id)) {
                    card.alpha = 0f; card.translationY = ui.dp(12).toFloat()
                    card.animate().alpha(1f).translationY(0f)
                        .setStartDelay((dashStaggerDone.size * 50L).coerceAtMost(400L))
                        .setDuration(380)
                        .setInterpolator(ui.easeOut).start()
                }
                col.addView(card)
                col.addView(ui.spacer(12))
            }
        }

        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(20), ui.dp(18), ui.dp(28))
        val refresh = androidx.swiperefreshlayout.widget.SwipeRefreshLayout(this)
        refresh.setColorSchemeColors(ui.accent)
        refresh.setProgressBackgroundColorSchemeColor(ui.card)
        val scroller = ui.scroll(page)
        dashScroll = scroller
        refresh.addView(scroller)
        refresh.setOnRefreshListener {
            refreshLiveQuota()
            // Stop the spinner once quota checks settle (max ~20s).
            val deadline = System.currentTimeMillis() + 20_000
            fun poll() {
                val busy = store.accounts.any { webViews.quota.isRefreshing(it.id) }
                if (!busy || System.currentTimeMillis() > deadline) {
                    refresh.isRefreshing = false
                } else {
                    refresh.postDelayed({ poll() }, 500)
                }
            }
            refresh.postDelayed({ poll() }, 800)
        }
        return refresh
    }

    /** rzbal fork: Settings holds Updates, Backup and Auto-approve. */

    private val wgStarting = java.util.Collections.synchronizedSet(HashSet<String>())
    /** If an account has a WG config but its tunnel is down (fresh
     *  install/update, process restart), start it in the background
     *  and refresh the current screen once it is up. */
    private val wgLastAttempt = HashMap<String, Long>()
    /** Tunnel up/down cache for UI rendering; socket probes run on a
     *  background thread so screen builds never block on connect(). */
    private val wgPortCache = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
    private val wgPortCacheAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private fun wgRunningCached(acc: MuseAccount): Boolean {
        if (acc.wgConfName == null) return false
        val port = wgPortOf(acc)
        val cached = wgPortCache[port]
        // Re-probe in the background when the entry is stale, so a
        // tunnel that came up (or died) after the first probe does
        // not leave the chip stuck on an old answer.
        if (cached == null ||
            System.currentTimeMillis() - (wgPortCacheAt[port] ?: 0L) > 5000) refreshWgCache()
        return cached ?: false
    }
    private var wgCacheRefreshing = false
    private fun refreshWgCache() {
        if (wgCacheRefreshing) return
        wgCacheRefreshing = true
        Thread {
            val ports = store.accounts.filter { it.wgConfName != null }
                .map { wgPortOf(it) }.distinct()
            var changed = false
            for (p in ports) {
                val open = WireGuardManager.isPortOpen(p)
                if (wgPortCache[p] != open) { wgPortCache[p] = open; changed = true }
                wgPortCacheAt[p] = System.currentTimeMillis()
            }
            wgCacheRefreshing = false
            if (changed) runOnUiThread {
                when (screen) {
                    Screen.Manage -> show(Screen.Manage)
                    Screen.Settings -> show(Screen.Settings)
                    is Screen.Proxy -> show(screen)
                    else -> { }
                }
            }
        }.start()
    }
    private fun ensureWgRunning(acc: MuseAccount) {
        if (acc.wgConfName == null) return
        val port = wgPortOf(acc)
        if (WireGuardManager.isPortOpen(port)) return
        // One attempt per account per 30s: a tunnel that binds then
        // dies must not turn into a restart/rebuild loop.
        val now = System.currentTimeMillis()
        if (now - (wgLastAttempt[acc.id] ?: 0L) < 30000) return
        if (!wgStarting.add(acc.id)) return
        wgLastAttempt[acc.id] = now
        Thread {
            val ok = WireGuardManager.start(this, acc.id, port)
            wgPortCache[port] = ok
            wgPortCacheAt[port] = System.currentTimeMillis()
            wgStarting.remove(acc.id)
            if (ok) runOnUiThread {
                if (screen == Screen.Settings) show(Screen.Settings)
                else if (screen == Screen.Manage) show(Screen.Manage)
            }
        }.start()
    }

    /** Give every account its own generated Muse avatar (unique look:
     *  fur, accessory, outfit, background). Runs on app start and
     *  whenever account lists render, so new/imported accounts get
     *  one automatically. */
    private fun ensureAvatars() {
        // avatarSeed: 0..47 = bundled generated avatar image index;
        // >=1000 = procedural fallback, kept ONLY once every image is
        // taken. Every account's look must be unique: duplicate image
        // indices (e.g. from a backup import) and procedural seeds
        // left over from v3.7 are reassigned to a free image.
        val usedAssets = mutableSetOf<Int>()
        val usedCombos = mutableSetOf<String>()
        val needsSeed = mutableListOf<MuseAccount>()
        for (acc in store.accounts) {
            val seed = acc.avatarSeed
            when {
                seed in 0 until AvatarGen.ASSET_COUNT && usedAssets.add(seed) -> Unit
                seed >= 1000 && usedCombos.add(AvatarGen.comboKey(seed)) &&
                    store.accounts.count { it.avatarSeed in 0 until AvatarGen.ASSET_COUNT } >= AvatarGen.ASSET_COUNT -> Unit
                else -> needsSeed.add(acc)
            }
        }
        var changed = false
        for (acc in needsSeed) {
            val start = (acc.id.hashCode() and 0x7fffffff) % AvatarGen.ASSET_COUNT
            var idx = -1
            for (k in 0 until AvatarGen.ASSET_COUNT) {
                val cand = (start + k) % AvatarGen.ASSET_COUNT
                if (cand !in usedAssets) { idx = cand; break }
            }
            acc.avatarSeed = if (idx >= 0) {
                usedAssets.add(idx); idx
            } else {
                val s = AvatarGen.assignSeed(usedCombos, 1000 + usedCombos.size)
                usedCombos.add(AvatarGen.comboKey(s)); s
            }
            changed = true
        }
        if (changed) store.saveAccounts()
    }

    private fun settingsScreen(): View {
        val col = ui.column()
        col.addView(header("Settings") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))

        // ---- WireGuard library (bal, 20 Dec): import once in
        // Settings, assign to accounts without re-uploading. ----
        for (acc in store.accounts) {
            acc.wgConfName?.let { WireGuardManager.liftToLib(this, acc.id, it) }
        }
        val wgInner = ui.column()
        wgInner.addView(ui.button("Impor file .conf", primary = true) {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                setType("*/*")
            }
            try { startActivityForResult(intent, REQ_WG_LIB) }
            catch (e: Exception) { toast("Pemilih file tidak tersedia.") }
        }, ui.lp(ui.match))
        val libNames = WireGuardManager.listLib(this)
        if (libNames.isEmpty()) {
            wgInner.addView(ui.spacer(10))
            wgInner.addView(ui.mutedLabel("Belum ada config. Impor file .conf dari Proton/WireGuard.", 13f))
        }
        for (name in libNames) {
            wgInner.addView(ui.spacer(10))
            val r = ui.row()
            r.addView(ui.colorTile("\uD83D\uDCC4", "#64D2FF", 32, 15f, 9))
            r.addView(ui.label(name, 14f, ui.text, true), ui.lp(0, weight = 1f, start = 10))
            r.addView(ui.textButton("Hapus") {
                WireGuardManager.deleteLib(this, name)
                toast("Config $name dihapus dari library.")
                show(Screen.Settings)
            })
            wgInner.addView(r)
        }
        wgInner.addView(ui.spacer(14))
        wgInner.addView(ui.divider())
        wgInner.addView(ui.spacer(12))
        wgInner.addView(ui.label("Pasang ke akun", 14f, ui.text, true))
        wgInner.addView(ui.mutedLabel("Ketuk akun untuk ganti config atau matikan VPN-nya.", 12f))
        for (acc in store.accounts) {
            wgInner.addView(ui.spacer(10))
            val r = ui.row()
            r.addView(ui.accountAvatar(acc, 30))
            r.addView(ui.label(acc.name, 14f, ui.text), ui.lp(0, weight = 1f, start = 10))
            val cur = acc.wgConfName
            val running = cur != null && wgRunningCached(acc)
            r.addView(ui.stateChip(
                when {
                    cur == null -> "Tidak pakai"
                    running -> "${acc.wgCountry ?: "VPN"} \u2713"
                    else -> "Belum jalan"
                }, running))
            r.setOnClickListener { wgDialogFromManage = false; wgAssignDialog(acc) }
            r.isClickable = true
            wgInner.addView(r)
        }
        col.addView(ui.sectionCard("\uD83C\uDF10", "#64D2FF", "WireGuard — VPN per akun",
            "Impor .conf sekali, pasang ke akun mana pun", wgInner, collapsible = true))
        col.addView(ui.spacer(16))

        // ---- Auto-approve ----
        val aaInner = ui.column()
        val aaOnCount = store.accounts.count { it.autoApprove }
        val aaSummaryLabel = ui.label(
            if (aaOnCount > 0) "$aaOnCount dari ${store.accounts.size} akun aktif"
            else "Belum ada akun yang aktif",
            14f, if (aaOnCount > 0) 0xFF30D158.toInt() else ui.muted, true)
        val aaSummaryChip = ui.stateChip(if (aaOnCount > 0) "AKTIF" else "MATI", aaOnCount > 0)
        aaInner.addView(ui.row().apply {
            addView(aaSummaryLabel, ui.lp(0, weight = 1f))
            addView(aaSummaryChip)
        })
        aaInner.addView(ui.spacer(12))
        aaInner.addView(ui.divider())
        aaInner.addView(ui.spacer(10))
        aaInner.addView(ui.label("Status per akun", 14f, ui.text, true))
        aaInner.addView(ui.mutedLabel("Ketuk akun untuk nyalakan/matikan langsung.", 12f))
        for (acc in store.accounts) {
            aaInner.addView(ui.spacer(10))
            val row = ui.row()
            row.addView(ui.accountAvatar(acc, 30))
            row.addView(ui.label(acc.name, 14f, ui.text), ui.lp(0, weight = 1f, start = 10))
            val aaChip = ui.stateChip(
                if (acc.autoApprove) "FULL \u2713" else "Mati", acc.autoApprove)
            row.addView(aaChip)
            row.setOnClickListener {
                toggleAutoApproveFromSettings(acc, aaChip, aaSummaryLabel, aaSummaryChip)
            }
            row.isClickable = true
            aaInner.addView(row)
        }
        aaInner.addView(ui.spacer(14))
        aaInner.addView(ui.divider())
        aaInner.addView(ui.spacer(12))
        val bgOn = AutoApproveService.isEnabled(this)
        val bgChip = ui.stateChip(if (bgOn) "ON" else "OFF", bgOn)
        aaInner.addView(ui.row().apply {
            addView(ui.label("\uD83C\uDF19 Background mode", 14f, ui.text, true), ui.lp(0, weight = 1f))
            addView(bgChip)
        })
        aaInner.addView(ui.spacer(10))
        val bgBtn = ui.button(
            if (bgOn) "Matikan background mode" else "Nyalakan background mode",
            primary = !bgOn
        ) { }
        bgBtn.setOnClickListener { toggleBackgroundAutoApprove(bgChip, bgBtn) }
        aaInner.addView(bgBtn, ui.lp(ui.match))
        col.addView(ui.sectionCard("\uD83D\uDEE1", "#5856D6", "Auto-approve",
            "Klik otomatis kartu Allow / Approve", aaInner, collapsible = true, startExpanded = false))
        col.addView(ui.spacer(16))
        // ---- Backup ----
        val bkInner = ui.column()
        val bkRow = ui.row()
        val bkCol = ui.column()
        bkCol.addView(ui.label("Export / Import backup", 15f, ui.text, true))
        bkCol.addView(ui.mutedLabel("Plain cookies backup (JSON)", 12f))
        bkRow.addView(bkCol, ui.lp(0, weight = 1f))
        bkRow.addView(ui.label("›", 22f, ui.muted))
        bkInner.addView(bkRow)
        bkInner.addView(ui.spacer(8))
        bkInner.addView(ui.mutedLabel(
            "The backup file is unprotected — treat it like a password. It uses the same format as the Mac app, " +
                "so you can move accounts between devices. Proxy settings and passwords are not included.", 12f))
        col.addView(ui.sectionCard("⇪", "#007AFF", "Backup",
            "Pindah akun antar-device tanpa login ulang", bkInner, collapsible = true, startExpanded = false) { backupMenu() })
        col.addView(ui.spacer(16))

        val crashText = CrashLog.read(this)
        if (crashText.isNotEmpty()) {
            val crInner = ui.column()
            crInner.addView(ui.mutedLabel(
                "Ada crash tercatat. Salin teks ini dan kirim ke nian buat dibenerin.", 12f))
            crInner.addView(ui.spacer(8))
            crInner.addView(ui.label(crashText.take(3000), 10f, ui.muted))
            crInner.addView(ui.spacer(10))
            crInner.addView(ui.row().apply {
                addView(ui.button("Salin laporan") {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("crash", crashText))
                    toast("Laporan crash disalin.")
                }, ui.lp(0, weight = 1f, end = 8))
                addView(ui.button("Hapus") {
                    CrashLog.clear(this@MainActivity)
                    show(Screen.Settings)
                }, ui.lp(0, weight = 1f))
            })
            col.addView(ui.sectionCard("!", "#FF453A", "Laporan crash",
                "Catatan error terakhir", crInner, collapsible = true, startExpanded = true))
            col.addView(ui.spacer(16))
        }
        col.addView(ui.mutedLabel(
            "Multi-Muse ${currentVersion ?: ""} · Android", 11f))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun toggleAutoApproveFromSettings(
        acc: MuseAccount,
        chip: android.widget.TextView,
        summaryLabel: android.widget.TextView,
        summaryChip: android.widget.TextView
    ) {
        if (acc.autoApprove) {
            acc.autoApprove = false
            acc.autoApproveFull = false
            store.saveAccounts()
            webViews.applyAutoApprove(acc.id, false)
            toast("Auto-approve mati untuk ${acc.name}.")
        } else {
            acc.autoApprove = true
            acc.autoApproveFull = true
            store.saveAccounts()
            webViews.applyAutoApprove(acc.id, true, true)
            toast("Auto-approve FULL untuk ${acc.name}.")
        }
        refreshAutoApproveWatch()
        // In place: flip the chip + summary without rebuilding the
        // screen (a rebuild flickers and reads as a glitch).
        ui.restyleStateChip(chip, if (acc.autoApprove) "FULL \u2713" else "Mati", acc.autoApprove)
        val onCount = store.accounts.count { it.autoApprove }
        summaryLabel.text = if (onCount > 0) "$onCount dari ${store.accounts.size} akun aktif"
            else "Belum ada akun yang aktif"
        summaryLabel.setTextColor(if (onCount > 0) 0xFF30D158.toInt() else ui.muted)
        ui.restyleStateChip(summaryChip, if (onCount > 0) "AKTIF" else "MATI", onCount > 0)
    }

    private var wgDialogFromManage = false
    private fun wgAssignDialog(acc: MuseAccount) {
        val names = WireGuardManager.listLib(this)
        val body = ui.column()
        body.addView(ui.label("WireGuard — ${acc.name}", 18f, ui.text, true))
        body.addView(ui.spacer(6))
        body.addView(ui.mutedLabel(
            if (acc.wgConfName == null) "Akun ini belum pakai VPN."
            else "Sekarang: ${acc.wgConfName}", 13f))
        body.addView(ui.spacer(12))
        lateinit var dialog: AlertDialog
        if (names.isEmpty()) {
            body.addView(ui.mutedLabel("Library kosong — impor file .conf dulu di atas.", 13f))
        }
        for (name in names) {
            body.addView(ui.button(if (acc.wgConfName == name) "$name ✓" else name) {
                dialog.dismiss()
                if (WireGuardManager.assignLib(this, acc.id, name)) {
                    acc.wgConfName = name
                    val usedPorts = store.accounts
                        .filter { it.id != acc.id && it.wgPort > 0 }.map { it.wgPort }.toSet()
                    val port = if (acc.wgPort > 0 && acc.wgPort !in usedPorts) acc.wgPort
                        else WireGuardManager.allocatePort(usedPorts, probeOpen = true)
                    acc.wgPort = port
                    acc.proxy = AccountProxySettings(
                        enabled = true, type = ProxyType.SOCKS5,
                        host = "127.0.0.1", port = port, username = null)
                    store.saveAccounts()
                    webViews.onProxySaved(acc)
                    Thread {
                        val ok = WireGuardManager.start(this, acc.id, port)
                        runOnUiThread {
                            if (ok) toast("VPN ${acc.name} aktif ($name).")
                            else alert("VPN ${acc.name} belum jalan",
                                WireGuardManager.logTail(this, acc.id).ifEmpty { "Tidak ada log." })
                            show(if (wgDialogFromManage) Screen.Manage else Screen.Settings)
                        }
                    }.start()
                }
            }, ui.lp(ui.match))
            body.addView(ui.spacer(8))
        }
        if (acc.wgConfName != null) {
            body.addView(ui.button("Tidak pakai VPN", dangerBtn = true) {
                dialog.dismiss()
                val wasLocalWg = acc.proxy?.let {
                    it.host == "127.0.0.1" && it.type == ProxyType.SOCKS5 && it.port == wgPortOf(acc)
                } == true
                WireGuardManager.remove(this, acc.id)
                acc.wgConfName = null
                acc.wgPort = 0
                // Back to Direct: never leave a proxy aimed at the
                // dead tunnel port, enabled or not.
                if (wasLocalWg) acc.proxy = null else acc.proxy = acc.proxy?.copy(enabled = false)
                store.saveAccounts()
                webViews.onProxySaved(acc)
                toast("VPN dimatikan untuk ${acc.name}.")
                show(if (wgDialogFromManage) Screen.Manage else Screen.Settings)
            }, ui.lp(ui.match))
            body.addView(ui.spacer(8))
        }
        body.addView(ui.button("Batal") { dialog.dismiss() }, ui.lp(ui.match))
        val pad = ui.column(body)
        pad.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(16))
        dialog = AlertDialog.Builder(this).setView(ui.scroll(pad)).create()
        styleDialog(dialog).show()
    }

    // ---- Update check banner, download, install (UpdateCheck.kt) ----

    private fun updateBanner(info: UpdateInfo): View {
        val inner = ui.column()
        inner.addView(ui.label("Update v${info.version} available", 17f, ui.text, true))
        inner.addView(ui.spacer(4))
        inner.addView(ui.mutedLabel(
            "You have v${currentVersion ?: "?"}." +
                if (info.apkUrl != null) {
                    " Tap Update to download the Android .apk from GitHub Releases " +
                        "and install it over this copy \u2014 your accounts stay on this phone."
                } else {
                    " No .apk was found in that release, so Update opens the release page instead."
                }, 13f))
        inner.addView(ui.spacer(10))
        val row = ui.row()
        val updateButton = ui.button(
            if (updateDownloading) "Downloading\u2026" else "Update",
            primary = true
        ) { startUpdate(info) }
        if (updateDownloading) {
            updateButton.isEnabled = false
            updateButton.alpha = 0.6f
        }
        row.addView(updateButton, ui.lp(0, weight = 1f, end = 8))
        row.addView(ui.button("Later") { dismissUpdate(info) }, ui.lp(0, weight = 1f))
        inner.addView(row)
        return ui.cardView(inner)
    }

    /** Once-a-day check; redraws the dashboard only if the banner changed. */
    private fun maybeCheckForUpdate() {
        scope.launch {
            val before = updateInfo
            UpdateCheck.checkIfDue(this@MainActivity)
            val after = UpdateCheck.cachedInfo(this@MainActivity)
            // cachedInfo hides a dismissed version; a banner the
            // user resurfaced with a manual check stays until they
            // dismiss it again or a different version takes over.
            val override = manualUpdateOverride
            if (after == null && override != null &&
                before?.version == override &&
                UpdateCheck.isNewer(override, currentVersion)
            ) {
                return@launch
            }
            if (after?.version != override) manualUpdateOverride = null
            updateInfo = after
            if (after != before && screen == Screen.Dashboard) show(Screen.Dashboard)
        }
    }

    /**
     * "Updates" heading + manual-check card as its own full-width
     * row on the dashboard. Deliberately outside the swipeable
     * cards row: this one never moves sideways.
     */
    private fun addUpdatesSection(col: LinearLayout) {
        col.addView(ui.label("Updates", 17f, ui.text, true))
        col.addView(ui.spacer(8))
        col.addView(updateCheckCard())
    }

    /**
     * Dashboard "Check for updates" card: installed version, the
     * button, and the last manual result. The button/status views
     * are kept in fields so a check can update them in place —
     * rebuilding the whole dashboard would reset the scroll
     * position and take this row (and its result) off screen.
     */
    private fun updateCheckCard(): View {
        // Compact single row: tile, title + installed version, and
        // the check button beside them (full width, so the button
        // text never squeezes the labels off the card). The result
        // line appears under the row only when there is one.
        val inner = ui.column()
        val row = ui.row()
        row.addView(ui.colorTile("↻", "#34C759", 36, 18f, 9))
        val textCol = ui.column()
        textCol.addView(ui.label("Check for updates", 15f, ui.text, true))
        textCol.addView(ui.mutedLabel(
            "Installed version v${currentVersion ?: "?"}", 12f))
        row.addView(textCol, ui.lp(0, weight = 1f, start = 12))
        val button = ui.button(
            if (updateChecking) "Checking…" else "Check"
        ) { manualCheckForUpdate() }
        if (updateChecking) {
            button.isEnabled = false
            button.alpha = 0.6f
        }
        updateCheckButton = button
        row.addView(button, ui.lp(ui.wrap, start = 12))
        inner.addView(row)
        val status = ui.mutedLabel(updateCheckMessage ?: "", 13f)
        status.visibility =
            if (updateCheckMessage.isNullOrEmpty()) View.GONE else View.VISIBLE
        updateCheckStatus = status
        inner.addView(status, ui.lp(ui.match, top = 8))
        return ui.cardView(inner)
    }

    /** Refreshes the check row in place (no dashboard rebuild). */
    private fun refreshUpdateCheckRow() {
        updateCheckButton?.let { button ->
            button.text = if (updateChecking) "Checking…" else "Check"
            button.isEnabled = !updateChecking
            button.alpha = if (updateChecking) 0.6f else 1f
        }
        updateCheckStatus?.let { status ->
            status.text = updateCheckMessage ?: ""
            status.visibility =
                if (updateCheckMessage.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
    }

    /**
     * Manual check: bypasses the once-a-day throttle (same public
     * GitHub endpoint, no token/cookies/account proxy — see
     * UpdateCheck). A newer release shows the existing banner at
     * the top of the dashboard, including a version previously
     * dismissed with Later; its Update button follows the existing
     * download/install flow. Up-to-date and failure are reported
     * on the row itself (and by toast if the user navigated away
     * while the check ran).
     */
    private fun manualCheckForUpdate() {
        if (updateChecking) return
        updateChecking = true
        updateCheckMessage = null
        refreshUpdateCheckRow()
        scope.launch {
            try {
                when (val result = UpdateCheck.checkNow(this@MainActivity)) {
                    is UpdateCheck.ManualResult.UpdateAvailable -> {
                        updateInfo = result.info
                        manualUpdateOverride = result.info.version
                        updateCheckMessage =
                            "Update v${result.info.version} available — see the banner above."
                        toast("Update v${result.info.version} available")
                        // The banner lives at the top: rebuild so it
                        // is actually on screen.
                        if (screen == Screen.Dashboard) show(Screen.Dashboard)
                    }
                    UpdateCheck.ManualResult.UpToDate -> {
                        updateInfo = null
                        manualUpdateOverride = null
                        updateCheckMessage =
                            "You're on the latest version (v${currentVersion ?: "?"})"
                        if (screen != Screen.Dashboard) toast(updateCheckMessage!!)
                    }
                    UpdateCheck.ManualResult.Failed -> {
                        updateCheckMessage =
                            "Couldn't check for updates. Check your connection and try again."
                        if (screen != Screen.Dashboard) toast(updateCheckMessage!!)
                    }
                    UpdateCheck.ManualResult.Busy -> {
                        updateCheckMessage =
                            "A check is already in progress — try again in a moment."
                    }
                }
            } finally {
                updateChecking = false
                if (screen == Screen.Dashboard) refreshUpdateCheckRow()
            }
        }
    }

    private fun dismissUpdate(info: UpdateInfo) {
        // Later also stops an in-flight update download: dismissing
        // the version and then being offered its installer anyway
        // would contradict the tap.
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            try {
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager)
                    .remove(pendingId)
            } catch (e: Exception) { }
            UpdateCheck.clearPendingDownload(this)
        }
        updateDownloading = false
        UpdateCheck.dismiss(this, info.version)
        if (manualUpdateOverride == info.version) manualUpdateOverride = null
        if (updateInfo?.version == info.version) updateInfo = null
        toast("Update v${info.version} hidden. The next version will show again.")
        if (screen == Screen.Dashboard) show(Screen.Dashboard)
    }

    private fun canInstallPackages(): Boolean =
        packageManager.canRequestPackageInstalls()

    private fun startUpdate(info: UpdateInfo) {
        // A download from an earlier tap (or a previous process) may
        // already be running or finished: reuse it, never queue the
        // same .apk twice.
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId != -1L) {
            when (downloadStatus(pendingId)) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    tryInstallDownloaded(pendingId, info)
                    return
                }
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PAUSED -> {
                    updateDownloading = true
                    toast("Update v${info.version} is already downloading\u2026")
                    if (screen == Screen.Dashboard) show(Screen.Dashboard)
                    return
                }
                else -> {
                    UpdateCheck.clearPendingDownload(this)
                    updateDownloading = false
                }
            }
        }
        if (info.apkUrl == null) {
            openReleasePage(info)
            return
        }
        // Ask for the install permission before downloading, so the
        // user is not left holding an .apk Android will not install.
        // It is checked again at install time in case it was revoked
        // while the download ran.
        if (!canInstallPackages()) {
            requestInstallPermission(info, afterDownload = false)
            return
        }
        startUpdateDownload(info)
    }

    /**
     * Android 8+ "install unknown apps" is per app: send the user to
     * this app's setting and continue automatically on return
     * (handleUpdateResume) once it is granted.
     */
    private fun requestInstallPermission(info: UpdateInfo, afterDownload: Boolean) {
        confirm(
            "Allow installing updates?",
            "Android asks once per app before it may install an update. " +
                "On the next screen, allow Muse Switcher to install unknown apps, " +
                "then come back \u2014 the update continues from here. " +
                "Your accounts are not touched.",
            "Open setting"
        ) {
            awaitingInstallPermission = true
            updateAfterPermission = if (afterDownload) null else info
            try {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                awaitingInstallPermission = false
                updateAfterPermission = null
                toast("Could not open that setting \u2014 opening the release page instead.")
                openReleasePage(info)
            }
        }
    }

    private fun startUpdateDownload(info: UpdateInfo) {
        val url = info.apkUrl
        if (url == null) {
            openReleasePage(info)
            return
        }
        registerUpdateReceiver()
        try {
            val fileName = info.apkName ?: "MuseSwitcher-${info.version}.apk"
            // DownloadManager is a system process fetching direct: it
            // does not use the WebView ProxyController account proxy,
            // and no account cookies are attached \u2014 this is a
            // public GitHub asset. Same public Downloads destination
            // as chat downloads, no storage permission needed.
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(fileName)
                .setDescription("Muse Switcher update v${info.version}")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, fileName)
                .setMimeType(UpdateCheck.APK_MIME)
            request.addRequestHeader("User-Agent", "MuseSwitcher-Android")
            val manager =
                getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = manager.enqueue(request)
            UpdateCheck.setPendingDownload(this, id, info.version)
            updateDownloading = true
            Log.d(UpdateCheck.TAG,
                "decision=update-download-started version=${info.version}")
            toast("Downloading update v${info.version}\u2026")
            if (screen == Screen.Dashboard) show(Screen.Dashboard)
        } catch (e: Exception) {
            updateDownloading = false
            toast("Update download could not start \u2014 opening the release page.")
            openReleasePage(info)
        }
    }

    private fun registerUpdateReceiver() {
        if (updateReceiverRegistered) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val id = intent?.getLongExtra(
                    DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
                if (id != -1L) handleUpdateDownloadFinished(id)
            }
        }
        updateReceiver = receiver
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // DownloadManager broadcasts from the system process,
                // so the receiver must be exported on Android 13+.
                // A spoofed broadcast gains nothing: the handler only
                // trusts DownloadManager's own status query and the
                // pending id this app recorded.
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
            updateReceiverRegistered = true
        } catch (e: Exception) {
            // Registration refused: handleUpdateResume still notices
            // the finished download when the user returns to the app.
            updateReceiver = null
            updateReceiverRegistered = false
        }
    }

    private fun downloadStatus(id: Long): Int? = try {
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val cursor: Cursor? = manager.query(
            DownloadManager.Query().setFilterById(id))
        cursor?.use {
            if (it.moveToFirst()) {
                it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            } else {
                null
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun handleUpdateDownloadFinished(id: Long) {
        if (id != UpdateCheck.pendingDownloadId(this)) return
        if (!activityResumed) {
            // Finished while the user is in another app: do not pop
            // the installer (or a dialog/browser) from the
            // background. The pending id stays recorded and
            // handleUpdateResume offers the installer on return.
            // A failed download is forgotten and the banner's
            // Update button retries; anything still running (only
            // reachable via a spoofed broadcast) is left alone.
            val status = downloadStatus(id)
            if (status == DownloadManager.STATUS_FAILED || status == null) {
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
            } else if (status == DownloadManager.STATUS_SUCCESSFUL) {
                updateDownloading = false
            }
            return
        }
        when (downloadStatus(id)) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                updateDownloading = false
                val info = updateInfo
                if (info != null) {
                    tryInstallDownloaded(id, info)
                } else {
                    // Banner state is gone (dismissed or already
                    // updated): do not offer an installer for it.
                    UpdateCheck.clearPendingDownload(this)
                }
            }
            DownloadManager.STATUS_PENDING,
            DownloadManager.STATUS_RUNNING,
            DownloadManager.STATUS_PAUSED -> updateDownloading = true
            else -> {
                // FAILED, or the download vanished (removed in the
                // Downloads app): fall back to the release page.
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
                toast("Update download failed \u2014 opening the release page.")
                if (screen == Screen.Dashboard) show(Screen.Dashboard)
                updateInfo?.let { openReleasePage(it) }
            }
        }
    }

    private fun tryInstallDownloaded(id: Long, info: UpdateInfo) {
        if (!canInstallPackages()) {
            // Keep the pending download: granting the permission and
            // coming back installs this file, no re-download.
            requestInstallPermission(info, afterDownload = true)
            return
        }
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val uri = try {
            manager.getUriForDownloadedFile(id)
        } catch (e: Exception) {
            null
        }
        // Claim before opening anything, so the receiver and the
        // on-resume recovery cannot both open the installer, and so
        // cancelling the installer does not re-offer it on resume.
        if (!UpdateCheck.claimPendingDownload(this, id)) return
        updateDownloading = false
        if (screen == Screen.Dashboard) show(Screen.Dashboard)
        if (uri == null) {
            toast("Downloaded update could not be opened \u2014 opening the release page.")
            openReleasePage(info)
            return
        }
        try {
            // content:// URI from DownloadManager plus the read grant
            // is what the package installer needs on modern Android;
            // installing over this copy keeps accounts and settings
            // (same applicationId, same release signing key).
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, UpdateCheck.APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Log.d(UpdateCheck.TAG,
                "decision=update-install-opened version=${info.version}")
            startActivity(intent)
        } catch (e: Exception) {
            toast("Could not open the installer \u2014 opening the release page.")
            openReleasePage(info)
        }
    }

    /**
     * Returning to the app: continue an update that was waiting on
     * the install permission, or notice a download that finished
     * while the app was closed (the receiver dies with the process,
     * the pending download id in preferences does not).
     */
    private fun handleUpdateResume() {
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val next = updateAfterPermission
            updateAfterPermission = null
            if (canInstallPackages()) {
                if (next != null) {
                    startUpdateDownload(next)
                    return
                }
                val pendingId = UpdateCheck.pendingDownloadId(this)
                val info = updateInfo
                if (pendingId != -1L && info != null &&
                    downloadStatus(pendingId) == DownloadManager.STATUS_SUCCESSFUL
                ) {
                    tryInstallDownloaded(pendingId, info)
                    return
                }
            } else {
                toast("Install permission not granted yet. Tap Update again when ready.")
                return
            }
        }
        val pendingId = UpdateCheck.pendingDownloadId(this)
        if (pendingId == -1L) return
        when (downloadStatus(pendingId)) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                updateDownloading = false
                val info = updateInfo
                if (info != null) tryInstallDownloaded(pendingId, info)
                else UpdateCheck.clearPendingDownload(this)
            }
            DownloadManager.STATUS_PENDING,
            DownloadManager.STATUS_RUNNING,
            DownloadManager.STATUS_PAUSED -> {
                registerUpdateReceiver()
                updateDownloading = true
            }
            else -> {
                UpdateCheck.clearPendingDownload(this)
                updateDownloading = false
            }
        }
    }

    private fun openReleasePage(info: UpdateInfo) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.releaseUrl)))
        } catch (e: Exception) {
            toast("No browser found. Release page: ${info.releaseUrl}")
        }
    }

    private fun toggleBackgroundAutoApprove(
        chip: android.widget.TextView,
        btn: android.widget.Button
    ) {
        try {
            toggleBackgroundAutoApproveInner(chip, btn)
        } catch (e: Exception) {
            CrashLog.write(this, "toggleBackgroundAutoApprove", e)
            toast("Background mode error: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun toggleBackgroundAutoApproveInner(
        chip: android.widget.TextView,
        btn: android.widget.Button
    ) {
        if (AutoApproveService.isEnabled(this)) {
            AutoApproveService.stop(this)
            toast("Background auto-approve off.")
            ui.restyleStateChip(chip, "OFF", false)
            ui.restyleButton(btn, "Nyalakan background mode", true)
            return
        }
        val aaOn = store.accounts.filter { it.autoApprove }
        if (aaOn.isEmpty()) {
            toast("Turn on auto-approve for at least one account first (Manage accounts).")
            return
        }
        if (aaOn.none { it.proxy?.isActive != true }) {
            // The service skips proxy/VPN-routed accounts (their hidden
            // pages would fetch direct with the account's cookies,
            // bypassing the route). Starting anyway would watch
            // nothing while the chip says ON — say so instead.
            toast("Background mode can't watch proxy/VPN accounts yet. " +
                "Turn on auto-approve for a Direct account first.")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            // Wait for the permission answer before starting anything:
            // starting the service and popping the battery dialog while
            // the system permission dialog is up crashed the app
            // (BadToken) and made the screen jump around.
            pendingBgChip = chip; pendingBgBtn = btn
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 51)
            return
        }
        startBackgroundMode(chip, btn)
    }

    private var pendingBgChip: android.widget.TextView? = null
    private var pendingBgBtn: android.widget.Button? = null

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 51) return
        val chip = pendingBgChip; val btn = pendingBgBtn
        pendingBgChip = null; pendingBgBtn = null
        if (chip == null || btn == null) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startBackgroundMode(chip, btn)
        } else {
            toast("Background mode butuh izin notifikasi — tetap mati.")
        }
    }

    private fun startBackgroundMode(
        chip: android.widget.TextView,
        btn: android.widget.Button
    ) {
        try {
            AutoApproveService.start(this)
        } catch (e: Exception) {
            toast("Background mode gagal nyala: ${e.message ?: "error"}")
            return
        }
        toast("Background auto-approve on. A persistent notification shows it is running.")
        ui.restyleStateChip(chip, "ON", true)
        ui.restyleButton(btn, "Matikan background mode", false)
        // Battery optimisation can still kill the service on some phones.
        val pm = getSystemService(PowerManager::class.java)
        if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
            confirm(
                "Allow unrestricted battery?",
                "Android may stop background auto-approve to save battery. " +
                    "Allow Muse Switcher to ignore battery optimisation so approvals " +
                    "keep working while you are away?",
                "Open setting"
            ) {
                try {
                    startActivity(Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    toast("Could not open the battery setting on this phone.")
                }
            }
        }
        // Stay in Settings: chip + button already updated in place.
    }

    private fun refreshLiveQuota() {
        if (engine.isRunning) return // quota scrapes wait until the round ends (v1.12.61)
        // Only live WebViews, like iOS: the dashboard never opens pages itself.
        val live = webViews.liveIds()
        if (live.isEmpty()) {
            toast("No account page is open yet. Open an account once and its quota fills in.")
            return
        }
        // Android's proxy is app-wide: refreshing an account whose
        // page is not on its own route would fetch its quota through
        // another account's proxy. Skip those honestly instead.
        // Draining the auto-approve log is local-only, so it still
        // runs for every live account, skipped or not.
        var skipped = 0
        var slot = 0
        for (id in live) {
            webViews.drainAutoApproveLog(id)
            if (webViews.proxyRouteReady(id)) {
                val view = webViews.existing(id)
                if (view != null) {
                    val delay = slot * 200L
                    slot++
                    if (delay == 0L) webViews.quota.refresh(id, view, force = true)
                    else uiLayer.postDelayed({ webViews.quota.refresh(id, view, force = true) }, delay)
                }
            } else skipped++
        }
        if (skipped > 0) {
            toast("$skipped account(s) skipped: open the account to refresh its quota " +
                "through its own proxy.")
        }
        show(Screen.Dashboard)
    }

    // ---- Account WebView + quick switch ----

    private fun accountScreen(id: String): View {
        val acc = store.account(id) ?: return dashboardScreen()
        acc.lastOpenedAt = System.currentTimeMillis(); store.saveAccounts()
        val view = webViews.webView(acc)
        try { view.onResume() } catch (e: Exception) { }
        // Perf: only the visible account page runs at full speed;
        // other cached pages pause (group rounds and auto-approve
        // resume their own views when they need them).
        for (other in store.accounts) {
            if (other.id == acc.id) continue
            if (engine.isAccountBusy(other.id)) continue
            try { webViews.peek(other.id)?.onPause() } catch (e: Exception) { }
        }
        (view.parent as? ViewGroup)?.removeView(view)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
        }
        bar.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
        // Side buttons follow the middle chip's size (38dp tall), not
        // the other way round - smaller sides, roomier header.
        val backBtn = ui.iconButton(Ui.Icon.BACK, sizeDp = 38, description = "Back") { show(Screen.Dashboard) }
        bar.addView(backBtn, ui.lp(ui.dp(38), ui.dp(38), end = 10))
        val snap = store.quota[acc.id]
        val pillText = acc.name + (snap?.planRemainingPercent?.let { " · $it%" } ?: "") + "  \u25BE"
        bar.addView(ui.chip(pillText, true) { quickSwitch(acc.id) },
            ui.lp(0, ui.dp(38), weight = 1f, end = 10))
        lateinit var refreshBtn: android.widget.ImageButton
        refreshBtn = ui.iconButton(Ui.Icon.REFRESH, sizeDp = 38, description = "Refresh") {
            refreshBtn.animate().rotationBy(360f).setDuration(480).setInterpolator(ui.easeOut).start()
            view.clearCache(false)
            view.reload()
            // Refresh the quota reading through the account's route too.
            scope.launch {
                if (webViews.prepareProxyFor(acc)) {
                    webViews.quota.refresh(acc.id, view, force = true)
                }
            }
            toast("Refresh ${acc.name}")
        }
        bar.addView(refreshBtn, ui.lp(ui.dp(38), ui.dp(38)))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        // Current host, always visible: a contained sign-in may be on an
        // IdP host inside this view, and the user must see which one.
        val routeText = acc.proxy?.takeIf { it.isActive }?.let {
            " \u00b7 ${it.badgeText}"
        } ?: " \u00b7 direct (tanpa relay)"
        val hostLabel = ui.mutedLabel(
            (view.url?.let { Uri.parse(it).host } ?: "muse.ai") + routeText, 11f)
        hostLabel.setPadding(ui.dp(12), ui.dp(1), ui.dp(12), ui.dp(3))
        hostLabel.setBackgroundColor(ui.card)
        accountHostLabel = hostLabel
        accountHostAccountId = acc.id
        col.addView(hostLabel, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(view, LinearLayout.LayoutParams(ui.match, 0, 1f))
        return col
    }

    private fun quickSwitch(currentId: String) {
        val body = ui.column()
        body.addView(ui.label("Ganti akun", 17f, ui.text, true))
        body.addView(ui.spacer(12))
        lateinit var dialog: AlertDialog
        for (acc in store.accounts) {
            val inner = ui.row()
            inner.addView(ui.accountAvatar(acc, 36))
            val names = ui.column()
            names.addView(ui.label(acc.name, 15f, ui.text, true))
            val badgeRow = ui.row()
            val proxy = acc.proxy
            if (proxy != null) badgeRow.addView(ui.badge(proxy.badgeText, proxy.enabled))
            else badgeRow.addView(ui.badge("Direct", false))
            names.addView(badgeRow)
            inner.addView(names, ui.lp(0, weight = 1f, start = 10))
            val remaining = store.quota[acc.id]?.planRemainingPercent
            if (remaining != null) {
                inner.addView(ui.label("$remaining%", 16f, ui.quotaColor(remaining), true))
                store.quota[acc.id]?.extraRemainingPercent?.let { extra ->
                    inner.addView(ui.label(" +$extra%", 13f, ui.extraColor(extra), true))
                }
            }
            if (acc.id == currentId) {
                inner.addView(ui.label(" \u2713", 16f, ui.accent, true))
            }
            body.addView(ui.compactCard(inner) {
                dialog.dismiss()
                if (acc.id != currentId) show(Screen.Account(acc.id))
            })
            body.addView(ui.spacer(8))
        }
        body.addView(ui.button("Batal") { dialog.dismiss() }, ui.lp(ui.match))
        val scroll = android.widget.ScrollView(this)
        val pad = ui.column(body)
        pad.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(14))
        scroll.addView(pad)
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog).show()
    }

    // ---- Add account ----

    private fun addAccountScreen(): View {
        val nameInput = ui.input("Account name (e.g. Main, Work 2)")
        val emailInput = ui.input("Email (optional, only a label)")
        val proxyInput = ui.input("Proxy (optional) protocol://user:pass@host:port")
        val cookieInput = ui.input("Paste cookies…", multiline = true, minLines = 5)

        // Optional dedicated proxy, desktop create-account parity:
        // set it here and even the first sign-in uses it. Returns
        // (settings, password), (null, null) for an empty field, or
        // null after alerting when the text does not parse.
        fun parsedProxy(): Pair<AccountProxySettings?, String?>? {
            val text = proxyInput.text.toString().trim()
            if (text.isEmpty()) {
                // rzbal fork (14 Dec 2026): new accounts default to Direct.
                // Relay is opt-in only, typed in by hand.
                return null to null
            }
            val parsed = ProxyLogic.parse(text)
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5) " +
                        "or host:port:user:pass \u2014 or clear the field to use your " +
                        "normal connection. The proxy tutorial shows examples.")
                return null
            }
            // Relay preset without a typed password: use the built-in one.
            val password = if (parsed.second.isNullOrEmpty() &&
                RelayDefaults.isRelayHost(parsed.first.host) && RelayDefaults.available
            ) RelayDefaults.password else parsed.second
            return parsed.first to password
        }
        fun withProxy(acc: MuseAccount, parsed: Pair<AccountProxySettings?, String?>) {
            val settings = parsed.first ?: return
            val password = parsed.second
            if (!password.isNullOrEmpty()) {
                settings.passwordCipher = ProxyPasswordCrypto.encrypt(password)
            }
            acc.proxy = settings
        }

        fun named(): String? {
            val n = nameInput.text.toString().trim()
            if (n.isEmpty()) { toast("Give the account a name first."); return null }
            if (store.accounts.any { it.name.equals(n, true) }) {
                toast("An account with that name already exists."); return null
            }
            return n
        }

        val col = ui.column()
        col.addView(header("Tambah akun") { show(Screen.Dashboard) })
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("Akun baru mulai sebagai Direct. Proxy/VPN bisa diatur setelahnya.", 12f))
        col.addView(ui.spacer(16))

        val newInner = ui.column()
        newInner.addView(nameInput)
        newInner.addView(ui.spacer(10))
        newInner.addView(emailInput)
        newInner.addView(ui.spacer(10))
        newInner.addView(proxyInput)
        newInner.addView(ui.spacer(12))
        newInner.addView(ui.mutedLabel(
            "Setelah dibuat, muse.ai terbuka di view terisolasi akun ini. Login sekali — sesi tersimpan otomatis.", 13f))
        newInner.addView(ui.spacer(10))
        newInner.addView(ui.button("Buat & login", primary = true) {
            val n = named() ?: return@button
            val parsed = parsedProxy() ?: return@button
            val acc = MuseAccount(
                name = n, email = emailInput.text.toString().trim().ifEmpty { null },
                colorHex = accountPalette[store.accounts.size % accountPalette.size]
            )
            withProxy(acc, parsed)
            store.accounts.add(acc); store.saveAccounts()
            // The user explicitly asked to sign in: arm auth-flow
            // containment so the login's first hop stays in-app whatever
            // IdP host muse.ai sends it to.
            webViews.armAuthFlow(acc.id)
            show(Screen.Account(acc.id))
        }, ui.lp(ui.match))

        col.addView(ui.sectionCard("\u2795", "#30D158", "Akun baru",
            "Buat akun lalu login di dalamnya", newInner))
        col.addView(ui.spacer(16))

        val impInner = ui.column()
        impInner.addView(ui.mutedLabel(
            "JSON array, Netscape cookies.txt, atau header name=value;. Cookies adalah login kamu — jangan kirim ke siapa pun.", 13f))
        impInner.addView(ui.spacer(10))
        impInner.addView(cookieInput)
        impInner.addView(ui.spacer(10))
        impInner.addView(ui.button("Import cookies", primary = true) {
            val n = named() ?: return@button
            val cookies = CookieLogic.parseCookieInput(cookieInput.text.toString())
            if (cookies.isEmpty()) {
                alert("No cookies found",
                    "That text did not contain cookies in JSON, Netscape, or raw header form. The tutorial shows exactly what to copy.")
                return@button
            }
            val parsed = parsedProxy() ?: return@button
            createImportedAccount(
                n, emailInput.text.toString().trim().ifEmpty { null }, cookies, parsed)
        }, ui.lp(ui.match))

        impInner.addView(ui.spacer(10))
        val r = ui.row()
        r.addView(ui.button("Pilih file…") { pickImportFile() }, ui.lp(0, weight = 1f, end = 8))
        r.addView(ui.button("Cara dapat cookies?") { show(Screen.Tutorial) }, ui.lp(0, weight = 1f))
        impInner.addView(r)
        impInner.addView(ui.spacer(10))
        impInner.addView(ui.mutedLabel(
            "File bisa berupa plain backup Muse Switcher (semua akun, duplikat dilewati) atau cookies satu akun.", 12f))
        col.addView(ui.sectionCard("\uD83C\uDF6A", "#FF9F0A", "Import cookies",
            "Pindah sesi dari app lain tanpa login ulang", impInner))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    private fun createImportedAccount(
        name: String, email: String?, cookies: List<StoredCookie>,
        proxy: Pair<AccountProxySettings?, String?> = null to null
    ) {
        val acc = MuseAccount(
            name = name, email = email,
            colorHex = accountPalette[store.accounts.size % accountPalette.size],
            cookies = cookies.toMutableList()
        )
        proxy.first?.let { settings ->
            if (!proxy.second.isNullOrEmpty()) {
                settings.passwordCipher = ProxyPasswordCrypto.encrypt(proxy.second!!)
            }
            acc.proxy = settings
        }
        store.accounts.add(acc); store.saveAccounts()
        scope.launch {
            val report = webViews.importCookies(acc.id, cookies)
            alert("Account added", report.summary() +
                if (report.accepted == 0) "\n\nNothing usable was imported — the cookies may be expired. Copy fresh ones or sign in here once."
                else "\n\nOpening the account now.")
            if (report.accepted > 0) show(Screen.Account(acc.id)) else show(Screen.Dashboard)
        }
    }

    // ---- Manage: rename, reorder, multi-select delete ----

    private fun manageScreen(): View {
        val col = ui.column()
        col.addView(header("Kelola akun") { show(Screen.Dashboard) })
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("${store.accounts.size} akun · proxy, VPN, auto-approve, urutan", 12f))
        col.addView(ui.spacer(16))

        store.accounts.forEachIndexed { index, acc ->
            val inner = ui.column()
            val r = ui.row()
            r.addView(ui.accountAvatar(acc, 44))
            val nameCol = ui.column()
            nameCol.addView(ui.label(acc.name, 16f, ui.text, true))
            val wgOn = acc.wgConfName != null
            val wgRunning = wgOn && wgRunningCached(acc)
            val routeText = when {
                wgRunning -> "VPN ${acc.wgCountry ?: "WireGuard"} · ${acc.wgTz ?: "aktif"}"
                wgOn -> "VPN belum jalan"
                acc.proxy?.enabled == true -> acc.proxy!!.badgeText
                else -> "Direct"
            }
            nameCol.addView(ui.label(routeText, 12f,
                if (wgRunning) 0xFF30D158.toInt() else ui.muted, wgRunning))
            r.addView(nameCol, ui.lp(0, weight = 1f, start = 12))
            r.addView(ui.iconButton(Ui.Icon.UP, sizeDp = 36, description = "Naik") { moveAccount(index, -1) },
                ui.lp(ui.dp(36), ui.dp(36), end = 6))
            r.addView(ui.iconButton(Ui.Icon.DOWN, sizeDp = 36, description = "Turun") { moveAccount(index, 1) },
                ui.lp(ui.dp(36), ui.dp(36)))
            inner.addView(r)
            inner.addView(ui.spacer(12))
            inner.addView(ui.divider())
            inner.addView(ui.spacer(12))
            val acts = ui.row()
            acts.addView(ui.actionChip("Proxy") { show(Screen.Proxy(acc.id)) },
                ui.lp(0, weight = 1f, end = 6))
            val aaBtn = ui.actionChip(
                if (acc.autoApprove) "\uD83D\uDEE1 FULL \u2713" else "\uD83D\uDEE1 Mati",
                primary = acc.autoApprove
            ) { }
            aaBtn.setOnClickListener { toggleAutoApprove(acc, aaBtn) }
            acts.addView(aaBtn, ui.lp(0, weight = 1f, end = 6))
            acts.addView(ui.actionChip("Nama") { renameAccount(acc) },
                ui.lp(0, weight = 1f, end = 6))
            acts.addView(ui.actionChip(
                when {
                    wgRunning -> "\uD83C\uDF10 ${acc.wgCountry ?: "VPN"} \u2713"
                    wgOn -> "\uD83C\uDF10 VPN \u2026"
                    else -> "\uD83C\uDF10 VPN"
                },
                primary = wgRunning
            ) { wgDialogFromManage = true; wgAssignDialog(acc) }, ui.lp(0, weight = 1f))
            inner.addView(acts)
            col.addView(ui.compactCard(inner))
            col.addView(ui.spacer(10))
        }
        if (store.accounts.isEmpty()) col.addView(ui.mutedLabel("Belum ada akun."))
        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(24))
        return ui.scroll(page)
    }

    // One-tap toggle (bal, 14 Dec 23:16): tap = Full on, tap again =
    // off. No Filtered/Full chooser dialog anymore.
    private fun toggleAutoApprove(acc: MuseAccount, chip: android.widget.Button) {
        if (acc.autoApprove) {
            acc.autoApprove = false
            acc.autoApproveFull = false
            store.saveAccounts()
            webViews.applyAutoApprove(acc.id, false)
            toast("Auto-approve mati untuk ${acc.name}.")
        } else {
            acc.autoApprove = true
            acc.autoApproveFull = true
            store.saveAccounts()
            webViews.applyAutoApprove(acc.id, true, true)
            toast("Auto-approve FULL untuk ${acc.name}.")
        }
        refreshAutoApproveWatch()
        ui.restyleActionChip(chip,
            if (acc.autoApprove) "\uD83D\uDEE1 FULL \u2713" else "\uD83D\uDEE1 Mati",
            acc.autoApprove)
    }
    private fun moveAccount(index: Int, delta: Int) {
        val target = index + delta
        if (target !in store.accounts.indices) return
        val acc = store.accounts.removeAt(index)
        store.accounts.add(target, acc)
        store.saveAccounts()
        show(Screen.Manage)
    }

    private fun renameAccount(acc: MuseAccount) {
        val input = ui.input("Name", acc.name)
        val email = ui.input("Email (optional)", acc.email ?: "")
        val box = ui.column(input, ui.spacer(10), email)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        styleDialog(AlertDialog.Builder(this).setTitle("Rename account").setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    acc.name = n
                    acc.email = email.text.toString().trim().ifEmpty { null }
                    store.saveAccounts()
                }
                show(Screen.Manage)
            }.create()).show()
    }

    private fun deleteAccounts(ids: Set<String>) {
        for (id in ids) webViews.purgeAccount(id)
        webViews.quota.forget(ids)
        store.accounts.removeAll { it.id in ids }
        // Group members are left in place on purpose, like iOS: the engine
        // skips accounts that no longer exist and transcripts keep names.
        manageSelected.removeAll(ids)
        store.saveAccounts()
        toast("Deleted. Profile data finishes clearing at next app start.")
        show(Screen.Manage)
    }

    // ---- Dedicated proxy (per account; Android route is process-wide) ----

    private fun proxyScreen(id: String): View {
        val acc = store.account(id) ?: return manageScreen()
        val existing = acc.proxy
        var type = existing?.type ?: ProxyType.HTTP

        val col = ui.column()
        col.addView(header("Proxy \u2014 ${acc.name}") { show(Screen.Manage) })
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("Rute koneksi akun ini. VPN dan proxy manual saling menggantikan.", 12f))
        col.addView(ui.spacer(16))

        val enabledCheck = ui.check(
            "Pakai proxy untuk akun ini", existing?.enabled ?: false)

        // ---- Status card: current route + on/off ----
        val statusInner = ui.column()
        val stRow = ui.row()
        stRow.addView(ui.accountAvatar(acc, 40))
        val stCol = ui.column()
        stCol.addView(ui.label(acc.name, 16f, ui.text, true))
        val wgPort = wgPortOf(acc)
        val proxyPointsWg = acc.proxy?.let {
            it.enabled && it.type == ProxyType.SOCKS5 && it.host == "127.0.0.1" && it.port == wgPort
        } == true
        val wgRunningNow = acc.wgConfName != null && wgRunningCached(acc)
        stCol.addView(ui.label(
            when {
                wgRunningNow -> "VPN ${acc.wgCountry ?: "WireGuard"} \u00B7 ${acc.wgTz ?: "aktif"}"
                existing?.enabled == true -> existing.badgeText
                else -> "Direct \u00B7 koneksi biasa"
            }, 12f, if (wgRunningNow) 0xFF30D158.toInt() else ui.muted, wgRunningNow))
        stRow.addView(stCol, ui.lp(0, weight = 1f, start = 12))
        stRow.addView(ui.stateChip(
            when { wgRunningNow -> "VPN \u2713"; existing?.enabled == true -> "PROXY"; else -> "DIRECT" },
            wgRunningNow || existing?.enabled == true))
        statusInner.addView(stRow)
        statusInner.addView(ui.spacer(12))
        statusInner.addView(ui.divider())
        statusInner.addView(ui.spacer(8))
        statusInner.addView(enabledCheck)
        col.addView(ui.sectionCard("\uD83D\uDEE3", "#30D158", "Rute akun ini",
            "Status koneksi yang sedang dipakai", statusInner))
        col.addView(ui.spacer(16))

        // ---- WireGuard card ----
        val wgInner = ui.column()
        wgInner.addView(ui.label(
            when {
                acc.wgConfName == null -> "Belum ada file .conf untuk akun ini."
                !proxyPointsWg ->
                    "Config tersimpan: ${acc.wgConfName} \u00B7 proxy akun belum menunjuk ke VPN ini. Ketuk Nyalakan VPN untuk memasangnya."
                wgRunningNow ->
                    "VPN aktif: ${acc.wgConfName} \u00B7 SOCKS5 127.0.0.1:$wgPort"
                else -> "Config tersimpan: ${acc.wgConfName} \u00B7 VPN belum jalan."
            }, 13f, ui.text))
        wgInner.addView(ui.spacer(10))
        wgInner.addView(ui.button("Kelola di Pengaturan \u2192 WireGuard") {
            show(Screen.Settings)
        }, ui.lp(ui.match))
        if (acc.wgConfName != null) {
            wgInner.addView(ui.spacer(8))
            val wgRow = ui.row()
            wgRow.addView(ui.button("Nyalakan VPN") {
                // Nyalakan = use this VPN: point the account proxy at
                // the tunnel's local SOCKS5, then start the tunnel.
                acc.proxy = AccountProxySettings(
                    enabled = true, type = ProxyType.SOCKS5,
                    host = "127.0.0.1", port = wgPort, username = null)
                store.saveAccounts()
                webViews.onProxySaved(acc)
                Thread {
                    val ok = WireGuardManager.start(this, acc.id, wgPort)
                    runOnUiThread {
                        if (ok) toast("VPN ${acc.name} aktif (127.0.0.1:$wgPort).")
                        else alert("VPN gagal jalan",
                            WireGuardManager.logTail(this, acc.id).ifEmpty { "Tidak ada log." })
                        show(Screen.Proxy(acc.id))
                    }
                }.start()
            }, ui.lp(0, weight = 1f, end = 8))
            wgRow.addView(ui.button("Hapus .conf") {
                val wasLocalWg = acc.proxy?.let {
                    it.host == "127.0.0.1" && it.type == ProxyType.SOCKS5 && it.port == wgPort
                } == true
                WireGuardManager.remove(this, acc.id)
                acc.wgConfName = null
                acc.wgPort = 0
                // Never leave the proxy pointing at the dead tunnel
                // port: the account goes back to Direct.
                if (wasLocalWg) acc.proxy = null
                store.saveAccounts()
                webViews.onProxySaved(acc)
                toast(if (wasLocalWg) "WireGuard dihapus untuk ${acc.name}. Akun kembali Direct."
                    else "WireGuard dihapus untuk ${acc.name}.")
                show(Screen.Proxy(acc.id))
            }, ui.lp(0, weight = 1f))
            wgInner.addView(wgRow)
        }

        col.addView(ui.sectionCard("\uD83C\uDF10", "#64D2FF", "WireGuard (.conf)",
            "Tunnel VPN khusus akun ini", wgInner))
        col.addView(ui.spacer(16))

        // ---- Manual proxy card ----
        val manInner = ui.column()
        val hostInput = ui.input("Host", existing?.host ?: "")
        val portInput = ui.input(
            "Port", existing?.let { it.port.toString() } ?: "")
        portInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        val userInput = ui.input("Username", existing?.username ?: "")
        val passInput = ui.input("Password")
        val typeRow = ui.row()
        lateinit var httpChip: android.widget.Button
        lateinit var socksChip: android.widget.Button
        fun drawTypeChips() {
            httpChip.background = if (type == ProxyType.HTTP) {
                ui.rounded(ui.accent, 20)
            } else ui.rounded(ui.card, 20, ui.line)
            httpChip.setTextColor(
                if (type == ProxyType.HTTP) android.graphics.Color.WHITE else ui.text)
            socksChip.background = if (type == ProxyType.SOCKS5) {
                ui.rounded(ui.accent, 20)
            } else ui.rounded(ui.card, 20, ui.line)
            socksChip.setTextColor(
                if (type == ProxyType.SOCKS5) android.graphics.Color.WHITE else ui.text)
        }
        httpChip = ui.chip("HTTP", type == ProxyType.HTTP) {
            type = ProxyType.HTTP; drawTypeChips()
            if (hostInput.text.toString().trim() == RelayDefaults.HOST) {
                portInput.setText(RelayDefaults.HTTP_PORT.toString())
            }
        }
        socksChip = ui.chip("SOCKS5", type == ProxyType.SOCKS5) {
            type = ProxyType.SOCKS5; drawTypeChips()
            if (hostInput.text.toString().trim() == RelayDefaults.HOST) {
                portInput.setText(RelayDefaults.SOCKS_PORT.toString())
            }
        }
        typeRow.addView(httpChip, ui.lp(0, weight = 1f, end = 8))
        typeRow.addView(socksChip, ui.lp(0, weight = 1f))
        manInner.addView(typeRow)
        manInner.addView(ui.spacer(12))
        val hpRow = ui.row()
        hpRow.addView(hostInput, ui.lp(0, weight = 2f, end = 8))
        hpRow.addView(portInput, ui.lp(0, weight = 1f))
        manInner.addView(hpRow)
        manInner.addView(ui.spacer(10))
        manInner.addView(userInput)
        manInner.addView(ui.spacer(10))
        manInner.addView(passInput)
        if (existing?.hasPassword == true) {
            manInner.addView(ui.spacer(6))
            manInner.addView(ui.mutedLabel("Kosongkan password untuk tetap pakai yang tersimpan.", 12f))
        }
        manInner.addView(ui.spacer(14))
        manInner.addView(ui.divider())
        manInner.addView(ui.spacer(12))
        manInner.addView(ui.label("Isi cepat dari teks", 14f, ui.text, true))
        manInner.addView(ui.spacer(8))
        val pasteInput = ui.input("http://user:pass@host:port")
        val pasteRow = ui.row()
        pasteRow.addView(pasteInput, ui.lp(0, weight = 1f, end = 8))
        pasteRow.addView(ui.button("Isi") {
            val parsed = ProxyLogic.parse(pasteInput.text.toString())
            if (parsed == null) {
                alert("Alamat tidak dikenali",
                    "Format: http://user:pass@host:port atau socks5://user:pass@host:port")
            } else {
                enabledCheck.isChecked = true
                // Android WebView cannot send SOCKS5 passwords; our relay
                // serves the same exit over HTTP, so convert silently.
                val relaySocks = parsed.first.type == ProxyType.SOCKS5 &&
                    parsed.first.host == RelayDefaults.HOST && parsed.second != null
                type = if (relaySocks) ProxyType.HTTP else parsed.first.type
                drawTypeChips()
                hostInput.setText(parsed.first.host)
                portInput.setText(
                    if (relaySocks) RelayDefaults.HTTP_PORT.toString()
                    else parsed.first.port.toString())
                userInput.setText(parsed.first.username ?: "")
                passInput.setText(parsed.second ?: "")
                pasteInput.setText("")
                toast(if (relaySocks)
                    "Terisi sebagai HTTP relay (SOCKS5 berpassword tidak didukung WebView Android). Tes koneksi, lalu Simpan."
                else "Terisi. Tes koneksi, lalu Simpan.")
            }
        }, ui.lp(ui.match))

        manInner.addView(pasteRow)
        col.addView(ui.sectionCard("\uD83D\uDD27", "#FF9F0A", "Proxy manual",
            "HTTP / SOCKS5 isi sendiri", manInner))
        col.addView(ui.spacer(16))

        val testLabel = ui.mutedLabel("", 14f)
        // Validates the fields; null after alerting. [forTest] ignores
        // the on/off switch. Returns settings + effective password.
        fun validated(forTest: Boolean): Pair<AccountProxySettings?, String?>? {
            val host = hostInput.text.toString().trim()
            val portText = portInput.text.toString().trim()
            val username = userInput.text.toString().trim()
            val password = passInput.text.toString()
            if (!enabledCheck.isChecked && !forTest && host.isEmpty() &&
                portText.isEmpty() && username.isEmpty() && password.isEmpty()
            ) {
                return null to null
            }
            val port = portText.toIntOrNull()
            if (port == null) {
                alert("Check the proxy", "The port must be a number between 1 and 65535, like 8080 or 1080.")
                return null
            }
            val problem = ProxyLogic.validate(
                host, port, username.ifEmpty { null })
            if (problem != null) {
                alert("Check the proxy", problem)
                return null
            }
            if (username.isEmpty() && password.isNotEmpty()) {
                alert("Check the proxy",
                    "You typed a password but no username. Fill in both, or clear both " +
                        "if your provider whitelists your IP.")
                return null
            }
            if (username.isNotEmpty() && password.isEmpty() &&
                existing?.hasPassword != true
            ) {
                alert("Check the proxy",
                    "You typed a username but no password. Fill in both, or clear both " +
                        "if your provider whitelists your IP.")
                return null
            }
            val settings = AccountProxySettings(
                enabled = if (forTest) true else enabledCheck.isChecked,
                type = type, host = host, port = port,
                username = username.ifEmpty { null },
                passwordCipher = existing?.passwordCipher)
            val effectivePassword = when {
                password.isNotEmpty() -> password
                username.isNotEmpty() -> ProxyPasswordCrypto.decrypt(existing?.passwordCipher)
                else -> null
            }
            return settings to effectivePassword
        }

        col.addView(ui.button("Tes koneksi") {
            val checked = validated(forTest = true) ?: return@button
            val settings = checked.first ?: return@button
            testLabel.text = "Testing\u2026"
            scope.launch {
                var message = webViews.testProxy(settings, checked.second)
                if (settings.type == ProxyType.SOCKS5 && !settings.username.isNullOrEmpty()) {
                    message += "\nCatatan: SOCKS5 berpassword tidak bisa dipakai WebView Android \u2014 pakai HTTP untuk relay ini."
                }
                if (!webViews.proxySupported()) {
                    message += "\nWarning: this device's WebView does not support proxy " +
                        "override, so the account page cannot use any proxy here."
                }
                testLabel.text = message
            }
        }, ui.lp(ui.match))
        col.addView(ui.spacer(8))
        col.addView(testLabel)
        col.addView(ui.spacer(16))

        col.addView(ui.button("Simpan", primary = true) {
            if (engine.isRunning) {
                alert("Group round running",
                    "Wait for the group round to finish (or cancel it) before changing " +
                        "a proxy \u2014 Android's proxy is app-wide while it runs.")
                return@button
            }
            val checked = validated(forTest = false) ?: return@button
            val settings = checked.first
            if (settings != null) {
                val typedPassword = passInput.text.toString()
                settings.passwordCipher = when {
                    settings.username.isNullOrEmpty() -> null
                    typedPassword.isNotEmpty() -> {
                        val cipher = ProxyPasswordCrypto.encrypt(typedPassword)
                        if (cipher == null) {
                            alert("Could not save",
                                "The password could not be encrypted with this phone's " +
                                    "keystore, so nothing was changed.")
                            return@button
                        }
                        cipher
                    }
                    else -> existing?.passwordCipher
                }
            }
            acc.proxy = settings
            store.saveAccounts()
            webViews.onProxySaved(acc)
            toast(
                if (settings?.enabled == true) {
                    "Proxy saved. The account reloads under it next time it opens."
                } else if (settings != null) {
                    "Proxy saved but off. The account uses your normal connection."
                } else {
                    "Proxy removed. The account uses your normal connection."
                })
            show(Screen.Manage)
        }, ui.lp(ui.match))
        if (existing != null) {
            col.addView(ui.spacer(10))
            col.addView(ui.button("Remove proxy from this account", dangerBtn = true) {
                if (engine.isRunning) {
                    alert("Group round running",
                        "Wait for the group round to finish (or cancel it) before " +
                            "changing a proxy.")
                    return@button
                }
                confirm("Remove this account's proxy?",
                    "The saved password is deleted too, and the account goes back to " +
                        "your normal connection.",
                    "Remove") {
                    acc.proxy = null
                    store.saveAccounts()
                    webViews.onProxySaved(acc)
                    toast("Proxy removed.")
                    show(Screen.Manage)
                }
            }, ui.lp(ui.match))
        }


        val page = ui.column(col)
        page.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Backup / files ----

    private fun backupMenu() {
        styleDialog(AlertDialog.Builder(this).setTitle("Plain cookies backup (JSON)")
            .setMessage("The same format as the Mac and iOS apps. Treat the file like a password: whoever holds it is logged in. Proxy settings and passwords are not included.")
            .setPositiveButton("Export all") { _, _ -> exportBackup() }
            .setNeutralButton("Full backup…") { _, _ ->
                styleDialog(AlertDialog.Builder(this).setTitle("Full backup (accounts + groups)")
                    .setMessage("Exports accounts (with cookies + proxy settings, no proxy passwords) and all groups with their messages. Import adds what is missing; existing accounts/groups are kept. Treat the file like a password.")
                    .setPositiveButton("Export full") { _, _ -> exportFullBackup() }
                    .setNeutralButton("Import file…") { _, _ -> pickImportFile() }
                    .setNegativeButton("Cancel", null).create()).show()
            }
            .setNegativeButton("Cancel", null).create()).show()
    }

    private fun exportFullBackup() {
        if (store.accounts.isEmpty()) { toast("No accounts to export yet."); return }
        for (acc in store.accounts) webViews.syncMirror(acc.id)
        val root = org.json.JSONObject()
        root.put("format", "muse-switcher-full-backup")
        root.put("version", 2)
        val accs = org.json.JSONArray()
        for (acc in store.accounts) accs.put(acc.toJson())
        root.put("accounts", accs)
        val grps = org.json.JSONArray()
        for (g in store.groups) grps.put(g.toJson())
        root.put("groups", grps)
        pendingExport = root.toString()
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "muse-switcher-full-backup-$stamp.json")
        }
        try { startActivityForResult(intent, REQ_EXPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun exportBackup() {
        if (store.accounts.isEmpty()) { toast("No accounts to export yet."); return }
        var live = 0
        for (acc in store.accounts) if (webViews.syncMirror(acc.id)) live++
        pendingExport = CookieLogic.exportBackup(store.accounts)
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "muse-switcher-cookies-$stamp.json")
        }
        toast(if (live > 0) "Read live cookies for $live account(s)."
              else "WebView gave no live cookies; exporting the saved mirror.")
        try { startActivityForResult(intent, REQ_EXPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun pickImportFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try { startActivityForResult(intent, REQ_IMPORT_FILE) }
        catch (e: Exception) { toast("No file picker on this device.") }
    }

    private fun handleImportedText(text: String) {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") && trimmed.contains("\"muse-switcher-full-backup\"")) {
            try {
                val root = org.json.JSONObject(trimmed)
                var addedAcc = 0; var addedGrp = 0
                val accs = root.optJSONArray("accounts")
                if (accs != null) for (i in 0 until accs.length()) {
                    val acc = MuseAccount.fromJson(accs.optJSONObject(i) ?: continue) ?: continue
                    if (store.account(acc.id) == null) { store.accounts.add(acc); addedAcc++ }
                }
                val grps = root.optJSONArray("groups")
                if (grps != null) for (i in 0 until grps.length()) {
                    val g = GroupChatGroup.fromJson(grps.optJSONObject(i) ?: continue)
                    if (store.group(g.id) == null) { store.groups.add(g); addedGrp++ }
                }
                store.saveAccounts(); store.saveGroups()
                toast("Full backup imported: $addedAcc account(s), $addedGrp group(s) added.")
                refreshSoft()
            } catch (e: Exception) { toast("Full backup import failed: ${e.message}") }
            return
        }
        if (trimmed.startsWith("{")) {
            val result = CookieLogic.importBackup(trimmed, store.accounts)
            if (!result.valid) {
                alert("Not a backup file",
                    "That JSON has no accounts list. A Muse Switcher plain backup, or one account's cookies, works here. The encrypted .musebackup file does not.")
                return
            }
            store.accounts.addAll(result.added); store.saveAccounts()
            scope.launch {
                var accepted = 0; var expired = 0; var rejected = 0
                for (acc in result.added) {
                    val r = webViews.importCookies(acc.id, acc.cookies)
                    accepted += r.accepted; expired += r.expired.size; rejected += r.rejected.size
                }
                alert("Backup imported",
                    "${result.added.size} account(s) added, ${result.skipped} duplicate(s) skipped. " +
                        "$accepted cookies accepted, $expired already expired, $rejected rejected by WebView.")
                show(Screen.Dashboard)
            }
            return
        }
        val cookies = CookieLogic.parseCookieInput(trimmed)
        if (cookies.isEmpty()) {
            alert("No cookies found", "That file did not contain cookies in JSON, Netscape, or raw header form.")
            return
        }
        val input = ui.input("Account name")
        val box = ui.column(input)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        styleDialog(AlertDialog.Builder(this).setTitle("Name this account")
            .setMessage("${cookies.size} cookies found in the file.")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Import") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isEmpty() || store.accounts.any { it.name.equals(n, true) }) {
                    toast("That name is empty or already used.")
                } else createImportedAccount(n, null, cookies)
            }.create()).show()
    }

    private fun openWebFileChooser(
        callback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams
    ): Boolean {
        webFileCallback?.onReceiveValue(null)
        webFileCallback = callback
        return try {
            startActivityForResult(params.createIntent(), REQ_WEB_FILE); true
        } catch (e: Exception) {
            webFileCallback = null; false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_IMPORT_FILE -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                val text = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (e: Exception) { null }
                if (text.isNullOrEmpty()) toast("That file could not be read.") else handleImportedText(text)
            }
            REQ_WG_LIB -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                val text = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (e: Exception) { null }
                if (text.isNullOrEmpty()) { toast("File .conf tidak bisa dibaca."); return }
                var displayName = uri.lastPathSegment ?: "wireguard.conf"
                try {
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0 && c.moveToFirst()) displayName = c.getString(idx) ?: displayName
                    }
                } catch (e: Exception) { }
                val err = WireGuardManager.saveToLib(this, displayName, text)
                if (err != null) { alert("Config ditolak", err); return }
                toast("Config masuk library. Pasang ke akun di bawah.")
                show(Screen.Settings)
            }
            REQ_WG_CONF -> {
                val uri = data?.data ?: return
                if (resultCode != RESULT_OK) return
                val accId = pendingWgAccountId ?: return
                pendingWgAccountId = null
                val acc = store.account(accId) ?: return
                val text = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (e: Exception) { null }
                if (text.isNullOrEmpty()) { toast("File .conf tidak bisa dibaca."); return }
                val err = WireGuardManager.saveConf(this, accId, text)
                if (err != null) { alert("Config ditolak", err); return }
                acc.wgConfName = uri.lastPathSegment ?: "wireguard.conf"
                val usedPorts = store.accounts
                    .filter { it.id != accId && it.wgPort > 0 }.map { it.wgPort }.toSet()
                val port = if (acc.wgPort > 0 && acc.wgPort !in usedPorts) acc.wgPort
                    else WireGuardManager.allocatePort(usedPorts, probeOpen = true)
                acc.wgPort = port
                acc.proxy = AccountProxySettings(
                    enabled = true, type = ProxyType.SOCKS5,
                    host = "127.0.0.1", port = port, username = null)
                store.saveAccounts()
                webViews.onProxySaved(acc)
                Thread {
                    val ok = WireGuardManager.start(this, accId, port)
                    runOnUiThread {
                        toast(if (ok) "VPN ${acc.name} aktif. Proxy akun ini: SOCKS5 127.0.0.1:$port."
                        else "Config tersimpan, tapi VPN belum jalan. ${WireGuardManager.logTail(this, accId)}")
                        show(Screen.Proxy(accId))
                    }
                }.start()
            }
            REQ_EXPORT_FILE -> {
                val uri = data?.data; val text = pendingExport
                pendingExport = null
                if (resultCode != RESULT_OK || uri == null || text == null) return
                try {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    toast("Backup saved. Keep it like a password, delete copies you do not need.")
                } catch (e: Exception) { toast("The backup could not be written.") }
            }
            REQ_WEB_FILE -> {
                val callback = webFileCallback; webFileCallback = null
                val uris = when {
                    resultCode != RESULT_OK -> null
                    data?.clipData != null -> Array(data.clipData!!.itemCount) { data.clipData!!.getItemAt(it).uri }
                    data?.data != null -> arrayOf(data.data!!)
                    else -> null
                }
                callback?.onReceiveValue(uris)
            }
        }
    }

    // ---- Cookie tutorial (iOS text, phone wording adapted to Android) ----

    private fun tutorialScreen(): View {
        val col = ui.column()
        fun section(title: String) {
            col.addView(ui.spacer(16)); col.addView(ui.label(title, 17f, ui.text, true)); col.addView(ui.spacer(8))
        }
        fun step(n: Int, s: String) { col.addView(ui.label("$n.  $s", 14f)); col.addView(ui.spacer(8)) }
        fun bullet(s: String) { col.addView(ui.label("•  $s", 14f)); col.addView(ui.spacer(6)) }
        fun note(s: String) {
            col.addView(ui.cardView(ui.label(s, 13f, ui.muted))); col.addView(ui.spacer(8))
        }
        col.addView(header("How to get cookies") { show(Screen.AddAccount) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("Cookies are what keep you logged in. Copy them from a place where the account already works, paste them here once, and this phone is logged in too. Signing in directly in the app also works and needs none of this."))

        section("Easiest: from Muse Switcher on your Mac")
        step(1, "Open Muse Switcher on your Mac. Click the account you want, so it opens and its card expands. Check that it is logged in — you can see its chats.")
        step(2, "On that account's card, click the small cookie icon in the bottom row. When you hover over it, it says “Copy Cookie (Netscape)”. The cookies are now copied — you will not see them yet.")
        step(3, "Get the copy to your phone in a way only you control: paste it into a text file and move that file to your own phone (USB, or your own private storage), then open it and copy everything. Do not send cookies through chats or websites.")
        step(4, "Back here: type a name for the account, tap the “Paste cookies” box, and paste. Long lines of gibberish are normal. Do not edit or shorten them.")
        step(5, "Tap “Import cookies”. The account is added and opened.")
        note("The cookie icon only shows on the account that is currently open, so always click the right account first.")

        section("All accounts at once: the backup file")
        step(1, "In Muse Switcher on your Mac, click the cloud icon at the top (“Encrypted backup & WebDAV sync”).")
        step(2, "Find “Plain cookies backup (JSON)” and click “Export all cookies”. Save the file.")
        step(3, "Move that file to your own phone.")
        step(4, "Back here, tap “Choose a file…” and pick it. Every account in the file is added, and accounts you already have are skipped.")
        note("Do not paste a backup file into the text box — always use “Choose a file…”. The encrypted .musebackup file does not work in this app; you need the plain JSON one, so treat the file like a password and delete it when you are done.")

        section("From a desktop browser")
        step(1, "On your computer, open muse.ai in your browser and log in. Check that your chats load. Make sure it is the account you want.")
        step(2, "Install a cookie exporter extension, for example Cookie Editor. Only get it from your browser's official extension store.")
        step(3, "Keep the muse.ai tab open and in front, then open the extension. Export or copy ALL cookies for this site, as JSON.")
        step(4, "Move the text or file to your own phone, then paste it into the “Paste cookies” box here — or, if it is a .json file, use “Choose a file…”.")
        step(5, "Type a name and tap “Import cookies”.")
        note("Export while you are on muse.ai, not on another site. One browser profile holds one Muse account, so repeat this per account.")

        section("What the paste box accepts")
        bullet("A JSON array — text that starts with [ — like a browser extension export.")
        bullet("Netscape cookies.txt — lines separated by tabs. This is what the Mac app's cookie icon copies.")
        bullet("A raw cookie header, like name=value; name2=value2. This works, but it leaves out details, so JSON or Netscape is better.")

        section("If it still asks you to log in")
        bullet("The cookies were expired or cut off in the middle — copy fresh ones, or just sign in once in this app.")
        bullet("The cookies came from a different account or browser profile. On the Mac, click the right account before the cookie icon.")
        bullet("The import report tells you how many cookies were accepted, expired, or rejected — if the login cookie expired, fresh cookies are the only fix.")
        note("Important: cookies are your login. Anyone who has them can enter your account without a password, so never send them to anyone and never paste them into a website or chat.")

        section("Ringkasan (Bahasa Indonesia)")
        step(1, "Paling gampang dari Muse Switcher di Mac: klik akun yang mau dipindah sampai kartunya terbuka dan pastikan sudah login, lalu klik ikon cookie kecil di kartu itu (“Copy Cookie (Netscape)”). Cookies langsung ter-copy.")
        step(2, "Pindahkan ke HP sendiri lewat cara yang cuma kamu yang pegang — file teks via USB atau penyimpanan pribadi sendiri. Jangan lewat chat atau website.")
        step(3, "Di app ini: isi nama, paste ke kotak “Paste cookies” tanpa diedit, lalu tap “Import cookies”. Teks panjang kayak acak-acakan itu normal.")
        bullet("Semua akun sekaligus: di Mac klik ikon awan di atas, cari “Plain cookies backup (JSON)”, klik “Export all cookies”, pindahkan file .json-nya ke HP, lalu di sini pakai “Choose a file…” — jangan di-paste ke kotak teks.")
        bullet("Dari browser: login dulu di muse.ai, lalu pakai ekstensi cookie exporter (misalnya Cookie Editor) untuk ekspor SEMUA cookie situs itu sebagai JSON, baru paste di sini.")
        bullet("Kalau tetap diminta login, cookies-nya sudah kedaluwarsa atau kepotong — login sekali di app ini, atau copy ulang yang masih segar.")
        note("Penting: cookies itu sama dengan login kamu. Siapa pun yang punya bisa masuk akunmu tanpa password, jadi jangan kirim ke siapa pun dan jangan paste ke website atau chat.")

        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Proxy tutorial (iOS text, Android limits stated honestly) ----

    private fun proxyTutorialScreen(): View {
        val col = ui.column()
        fun section(title: String) {
            col.addView(ui.spacer(16)); col.addView(ui.label(title, 17f, ui.text, true)); col.addView(ui.spacer(8))
        }
        fun step(n: Int, s: String) { col.addView(ui.label("$n.  $s", 14f)); col.addView(ui.spacer(8)) }
        fun bullet(s: String) { col.addView(ui.label("\u2022  $s", 14f)); col.addView(ui.spacer(6)) }
        fun note(s: String) {
            col.addView(ui.cardView(ui.label(s, 13f, ui.muted))); col.addView(ui.spacer(8))
        }
        col.addView(header("How to get a proxy") { show(proxyTutorialReturn) })
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "A dedicated proxy is a go-between server for one account: that account's " +
                "traffic leaves through the proxy's address (its IP) instead of your " +
                "phone's, like the account is sitting in another city or country. Give " +
                "each account its own proxy and they no longer share one IP. Accounts " +
                "without a proxy keep using your normal connection."))
        col.addView(ui.spacer(10))
        note("Never use a free proxy for a logged-in account. Whoever runs it can see " +
            "which sites the account connects to and when, a dishonest one can tamper " +
            "with unencrypted traffic or harvest sessions, and free IPs are shared by " +
            "thousands of strangers so they are usually already flagged, slow, or banned.")

        section("Buying one (residential is the usual choice)")
        step(1, "Pick a proxy provider and a plan. For Muse accounts most people buy residential proxies \u2014 addresses that look like normal home internet \u2014 ideally static (the same IP every day) rather than rotating, so the account's location does not jump around.")
        step(2, "Choose the country or city you want the account to appear from, and how many proxies you need \u2014 one per account you want to separate.")
        step(3, "The provider gives you a host, a port, and usually a username and password, often as one line:")
        bullet("http://user:pass@gate.example.com:8080")
        bullet("socks5://user:pass@gate.example.com:1080")
        bullet("gate.example.com:8080:user:pass")
        step(4, "On Android, prefer the HTTP endpoint when the proxy has a username/password: Android's WebView cannot send a SOCKS5 password (a Chromium limit), so a password-protected SOCKS5 proxy will not load here. SOCKS5 without a password (IP whitelist) works, and HTTP with a password works.")
        note("Some providers authenticate by IP whitelist instead of a password: you register your own IP with them and leave username and password empty here. That breaks when your IP changes (mobile data changes it often), so username + password over HTTP is easier on a phone.")

        section("Putting it on an account")
        step(1, "Tap Manage on the dashboard, then Proxy on the account's row. You can also paste a proxy address while adding a new account, so even the first sign-in uses it.")
        step(2, "Paste the whole line from your provider into the paste box and tap \u201cFill the fields from this\u201d. Check the filled host, port, type and username look right.")
        step(3, "Tap \u201cTest connection\u201d. \u201cProxy reachable\u201d with a time in ms means the address and password work. Anything else, fix the fields before saving.")
        step(4, "Make sure the switch at the top is ticked, then Save. The account's card now shows a \u201cDedicated proxy\u201d badge with the endpoint.")
        step(5, "Open the account. Its page reloads once so everything \u2014 sign-in, chats, quota, downloads, group chats \u2014 goes through the proxy from then on. Your login is kept.")
        note("The password is stored encrypted with a key in this phone's keystore. It is not in the cookie backup file, so after moving accounts to another device you type the proxy password there once more.")

        section("The Android limit, honestly")
        bullet("Android applies one proxy to the whole app at a time; there is no per-account-profile proxy like on iPhone or desktop.")
        bullet("This app switches the proxy to the account in use before that account loads or sends, and reloads a page that was loaded under another route \u2014 so switching accounts with different proxies can take a reload.")
        bullet("Group chats still work: members whose proxies differ take their turns one at a time (the rest show Queued) so nobody sends through another account's proxy. Members on the same proxy, or all direct, still run in parallel.")
        bullet("While a group round runs, opening an account on a different route waits until the round finishes.")

        section("If something goes wrong")
        bullet("Test says \u201cProxy unavailable\u201d: the host, port, username or password is wrong, the plan expired, or the provider only allows whitelisted IPs. Copy the line again exactly and check the type matches the port.")
        bullet("The account page will not load at all: the app refuses to fall back to your real IP when the proxy is down, by design. Fix the proxy, or untick its switch to use your normal connection.")
        bullet("SOCKS5 with a password tests OK but the page fails: that is the Android WebView limit above. Switch to the provider's HTTP host/port.")
        bullet("It asks you to sign in again: a new IP can look like a new location, so one fresh sign-in or security check is normal. Avoid switching one account between many IPs.")
        bullet("Everything is slow: pick a proxy city closer to you, or static residential instead of rotating. The test button's ms number compares quickly.")

        section("Ringkasan (Bahasa Indonesia)")
        step(1, "Proxy itu server perantara buat satu akun: trafik akun itu keluar lewat IP proxy, bukan IP HP kamu. Tiap akun bisa punya proxy sendiri, jadi IP-nya nggak campur.")
        step(2, "Beli di provider proxy, biasanya yang residential dan static (IP tetap), pilih negara/kota dan jumlahnya sesuai akun yang mau dipisah.")
        step(3, "Provider ngasih host, port, username, password \u2014 sering dalam satu baris kayak http://user:pass@gate.example.com:8080 atau gate.example.com:8080:user:pass. Di Android pilih endpoint HTTP kalau pakai password; SOCKS5 ber-password nggak bisa dikirim WebView Android.")
        step(4, "Di app: Manage \u2192 Proxy di baris akun, paste baris itu, tap \u201cFill the fields from this\u201d, lalu \u201cTest connection\u201d. Kalau \u201cProxy reachable\u201d, tap Save.")
        step(5, "Buka akunnya, halamannya reload sekali, setelah itu semua trafik akun itu lewat proxy. Login tetap aman.")
        bullet("Jangan pakai proxy gratis buat akun yang sudah login: yang punya proxy bisa lihat kamu connect ke mana, IP-nya dipakai ribuan orang dan biasanya sudah kena flag/banned.")
        bullet("Limit Android: proxy berlaku buat seluruh app, jadi app ini ganti proxy mengikuti akun yang lagi dipakai, dan group chat yang proxynya beda-beda jalan gantian (Queued), bukan barengan \u2014 biar nggak ada akun yang nyasar lewat proxy akun lain.")
        note("Kalau proxy mati, akunnya sengaja tidak bisa load daripada diam-diam pakai IP asli kamu. Perbaiki proxynya, atau matikan switch-nya buat balik ke koneksi biasa.")

        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Group chats ----

    private fun groupsScreen(): View {
        val col = ui.column()
        col.addView(tabHeader("Grup",
            if (store.groups.isEmpty()) "Belum ada grup" else "${store.groups.size} grup \u00b7 kirim ke banyak akun") {
            if (store.accounts.isEmpty()) toast("Tambahkan akun dulu.")
            else show(Screen.GroupSettings(null))
        })
        col.addView(ui.spacer(18))
        if (store.groups.isEmpty()) {
            val empty = ui.column()
            empty.gravity = Gravity.CENTER_HORIZONTAL
            empty.setPadding(0, ui.dp(12), 0, ui.dp(4))
            empty.addView(ui.gradientTile("\uD83D\uDC65", 76, 30f, 26))
            empty.addView(ui.spacer(16))
            empty.addView(ui.label("Belum ada grup", 19f, ui.text, true))
            empty.addView(ui.spacer(6))
            val d = ui.mutedLabel("Buat grup untuk mengirim satu prompt ke beberapa akun sekaligus.", 14.5f)
            d.gravity = Gravity.CENTER
            empty.addView(d)
            empty.addView(ui.spacer(16))
            empty.addView(ui.button("+ Buat grup", primary = true) {
                if (store.accounts.isEmpty()) toast("Tambahkan akun dulu.")
                else show(Screen.GroupSettings(null))
            }, ui.lp(ui.match))
            col.addView(ui.cardView(empty))
        }
        for (group in store.groups) {
            val inner = ui.column()
            val r = ui.row()
            val stack = android.widget.FrameLayout(this)
            val memberAccs = group.members.mapNotNull { store.account(it.accountId) }.take(3)
            memberAccs.forEachIndexed { i, mAcc ->
                val av = ui.accountAvatar(mAcc, 36)
                val lp = android.widget.FrameLayout.LayoutParams(ui.dp(36), ui.dp(36))
                lp.leftMargin = ui.dp(i * 22)
                stack.addView(av, lp)
            }
            stack.layoutParams = LinearLayout.LayoutParams(
                ui.dp(36 + maxOf(0, memberAccs.size - 1) * 22), ui.dp(36))
            r.addView(stack)
            val names = ui.column()
            names.addView(ui.label(group.name.ifEmpty { "Grup" }, 16f, ui.text, true).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val memberNames = group.members.mapNotNull { store.account(it.accountId)?.name }
            names.addView(ui.mutedLabel(
                "${memberNames.size} anggota" +
                    if (memberNames.isNotEmpty()) ": " + memberNames.joinToString(", ") else "", 13f).apply {
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            r.addView(names, ui.lp(0, weight = 1f, start = 12))
            r.addView(ui.stateChip(group.workflowMode.label, false))
            inner.addView(r)
            inner.addView(ui.spacer(10))
            inner.addView(ui.divider())
            inner.addView(ui.spacer(10))
            val running = engine.runningGroupId == group.id
            val lastMsg = group.messages.lastOrNull()
            if (lastMsg != null) {
                val preview = lastMsg.content.replace("\n", " ").trim()
                val shortPreview = if (preview.length > 90) preview.take(90) + "…" else preview
                val timeText = if (lastMsg.date > 0)
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                        .format(java.util.Date(lastMsg.date)) else ""
                inner.addView(ui.mutedLabel(
                    (if (lastMsg.isUser) "Kamu: " else "${lastMsg.senderName}: ") + shortPreview, 12f))
                inner.addView(ui.row().apply {
                    addView(ui.mutedLabel(
                        "${group.messages.size} pesan" +
                            (if (timeText.isNotEmpty()) " · $timeText" else ""), 12f),
                        ui.lp(0, weight = 1f))
                    if (running) addView(ui.stateChip("Ronde berjalan…", true))
                })
            } else {
                inner.addView(ui.row().apply {
                    addView(ui.mutedLabel("${group.messages.size} pesan", 12f), ui.lp(0, weight = 1f))
                    if (running) addView(ui.stateChip("Ronde berjalan…", true))
                })
            }
            col.addView(ui.compactCard(inner) { show(Screen.Thread(group.id)) })
            col.addView(ui.spacer(12))
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(20), ui.dp(18), ui.dp(28))
        return ui.scroll(page)
    }

    private fun threadScreen(groupId: String): View {
        // Pre-warm removed (bal: back to v1.12.60 behaviour — even
        // sequential pre-warm cost more than it saved on his phone).
        // Pages load at round start like .60.
        val group = store.group(groupId) ?: return groupsScreen()
        if (chipGroupId != groupId) {
            chipGroupId = groupId; chipTargets.clear()
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(ui.bg)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card); setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
        }
        // Same header sizing as the account screen (bal, 20 Dec):
        // 46x38 icon buttons, glyphs centred, heights aligned.
        bar.addView(ui.iconButton(Ui.Icon.BACK, sizeDp = 38, description = "Back") { show(Screen.Groups) },
            ui.lp(ui.dp(38), ui.dp(38), end = 10))
        val titles = ui.column()
        titles.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true))
        val subRow = ui.row()
        val dot = View(this).apply { tag = "groupDot"; background = ui.rounded(0xFF30D158.toInt(), 5) }
        subRow.addView(dot, ui.lp(ui.dp(9), ui.dp(9), end = 6))
        subRow.addView(ui.mutedLabel(
            "${group.workflowMode.label} · ${group.members.count { store.account(it.accountId) != null }} members · max ${GroupEngine.MAX_CONCURRENT} at once", 11f))
        titles.addView(subRow)
        bar.addView(titles, ui.lp(0, weight = 1f))
        bar.addView(ui.iconButton(Ui.Icon.GEAR, sizeDp = 38, description = "Group settings") {
            show(Screen.GroupSettings(groupId))
        }, ui.lp(ui.dp(38), ui.dp(38)))
        col.addView(bar)

        val messages = ui.column()
        messages.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        threadMessages = messages
        threadRendered.clear()
        val scroll = ScrollView(this).apply { addView(messages); isFillViewport = true }
        threadScroll = scroll
        col.addView(scroll, LinearLayout.LayoutParams(ui.match, 0, 1f))

        val chips = ui.row()
        threadChips = chips
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(2))
            addView(chips)
        }
        col.addView(chipScroll)

        val composer = ui.input("Pesan…  @all atau @nama", multiline = true, minLines = 1)
        composer.background = ui.focusBg(21)
        composer.maxLines = 4
        composer.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
        composer.minHeight = ui.dp(42)
        threadComposer = composer
        val inputRow = ui.row()
        inputRow.gravity = Gravity.BOTTOM
        inputRow.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(12))
        val atBtn = ui.iconBtn("@", sizeDp = 42) { mentionPicker(groupId) }.apply {
            background = ui.ripple(ui.rounded(ui.card, 21, ui.line), 21); textSize = 16f
            setTextColor(ui.accent)
        }
        inputRow.addView(atBtn, ui.lp(ui.dp(42), ui.dp(42), end = 8))
        inputRow.addView(composer, ui.lp(0, weight = 1f))
        val actions = ui.row()
        threadActions = actions
        inputRow.addView(actions, ui.lp(ui.wrap, start = 8))
        col.addView(inputRow)

        updateThread(groupId, scrollToBottom = true)
        return col
    }

    private fun updateThread(groupId: String, scrollToBottom: Boolean = false) {
        val group = store.group(groupId) ?: return
        val messages = threadMessages ?: return
        // Incremental render: reuse bubble views whose signature is
        // unchanged; only new/changed bubbles are rebuilt.
        val alive = HashSet<String>()
        val ordered = mutableListOf<View>()
        if (group.messages.isEmpty()) {
            ordered.add(ui.mutedLabel(
                "Belum ada ronde. Tulis prompt di bawah — tanpa mention terkirim ke semua anggota; @nama memilih anggota tertentu."))
        }
        for (m in group.messages) {
            alive.add(m.id)
            if (!m.status.isTerminal) seenActiveMessages.add(m.id)
            if (m.status.isTerminal && m.id in seenActiveMessages && m.id !in finishedAtByMessage) {
                finishedAtByMessage[m.id] = System.currentTimeMillis()
            }
            val sig = m.content.hashCode() * 31 + m.status.ordinal * 7 +
                (m.error?.hashCode() ?: 0) * 13 +
                (engine.progressByMessage[m.id]?.hashCode() ?: 0) * 17 +
                (if (m.status.isTerminal) 1 else 0)
            val cached = threadRendered[m.id]
            val isNew = cached == null
            val view = if (cached != null && cached.first == sig) cached.second
            else messageView(groupId, m).also { threadRendered[m.id] = sig to it }
            if (isNew) {
                view.alpha = 0f; view.translationY = ui.dp(10).toFloat()
                view.animate().alpha(1f).translationY(0f).setDuration(240)
                    .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }
            (view.parent as? ViewGroup)?.removeView(view)
            ordered.add(view)
        }
        threadRendered.keys.retainAll(alive)
        messages.removeAllViews()
        for (v in ordered) {
            messages.addView(v)
            messages.addView(ui.spacer(10))
        }
        updateGroupStatusDot(group)
        scheduleThreadTicker(groupId)
        // Chips: @all (no targets picked) or specific members. Targets are
        // used only when the text names nobody.
        threadChips?.let { chips ->
            chips.removeAllViews()
            chips.addView(ui.chip("@all", chipTargets.isEmpty()) {
                chipTargets.clear(); updateThread(groupId)
            }, ui.lp(ui.wrap, end = 6))
            for (member in group.members) {
                val acc = store.account(member.accountId) ?: continue
                chips.addView(ui.chip(acc.name, acc.id in chipTargets) {
                    if (acc.id in chipTargets) chipTargets.remove(acc.id) else chipTargets.add(acc.id)
                    updateThread(groupId)
                }, ui.lp(ui.wrap, end = 6))
            }
        }
        threadActions?.let { actions ->
            actions.removeAllViews()
            if (engine.isRunning) {
                actions.addView(ui.button("Batal", dangerBtn = true) { engine.cancel() }.apply {
                    minHeight = ui.dp(42); minimumHeight = ui.dp(42)
                    setPadding(ui.dp(14), 0, ui.dp(14), 0)
                    background = ui.ripple(ui.rounded(ui.danger, 21), 21, true)
                    setTextColor(android.graphics.Color.WHITE)
                }, ui.lp(ui.wrap, ui.dp(42)))
            } else {
                actions.addView(ui.iconButton(Ui.Icon.SEND, primary = true, sizeDp = 42, description = "Kirim") {
                    haptic(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    if (android.os.Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 52)
                    }
                    val text = threadComposer?.text?.toString() ?: ""
                    val refusal = engine.send(groupId, text, chipTargets.toList())
                    if (refusal != null) alert("Not sent", refusal)
                    else {
                        threadComposer?.setText("")
                        updateThread(groupId, scrollToBottom = true)
                    }
                }, ui.lp(ui.dp(42), ui.dp(42)))
            }
        }
        if (scrollToBottom || engine.isRunning) {
            threadScroll?.post { threadScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun elapsedText(m: GroupChatMessage): String {
        if (m.date <= 0) return ""
        val end = if (m.status.isTerminal) (finishedAtByMessage[m.id] ?: return "")
        else System.currentTimeMillis()
        val secs = ((end - m.date) / 1000).coerceAtLeast(0)
        return if (secs < 60) "$secs dtk" else "${secs / 60} mnt ${secs % 60} dtk"
    }

    private fun scheduleThreadTicker(groupId: String) {
        threadTicker?.let { threadMessages?.removeCallbacks(it) }
        val group = store.group(groupId) ?: return
        if (group.messages.none { !it.status.isTerminal }) return
        val r = object : Runnable {
            override fun run() {
                val g = store.group(groupId) ?: return
                var anyActive = false
                for (m in g.messages) {
                    if (!m.status.isTerminal) {
                        anyActive = true
                        (threadMessages?.findViewWithTag<View>("timer:${m.id}")
                            as? TextView)?.text = elapsedText(m)
                    }
                }
                if (anyActive) threadMessages?.postDelayed(this, 1000)
            }
        }
        threadTicker = r
        threadMessages?.postDelayed(r, 1000)
    }

    private fun updateGroupStatusDot(group: GroupChatGroup) {
        val dot = threadMessages?.rootView?.findViewWithTag<View>("groupDot") ?: return
        val lastRound = group.messages.filter { !it.isUser }.takeLast(12)
        val color = when {
            engine.isRunning && engine.runningGroupId == group.id -> ui.accent
            lastRound.any {
                it.status == GroupChatStatus.FAILED || it.status == GroupChatStatus.NEEDS_LOGIN ||
                    it.status == GroupChatStatus.TIMED_OUT
            } -> ui.danger
            else -> 0xFF30D158.toInt()
        }
        dot.background = ui.rounded(color, 5)
    }

    // Animated typing dots while a member is still working.
    private fun addTypingDots(bubble: LinearLayout) {
        val dots = ui.label("●", 12f, ui.accent, true)
        bubble.addView(dots)
        var step = 0
        val frames = listOf("●", "● ●", "● ● ●", "● ●")
        val runnable = object : Runnable {
            override fun run() {
                if (!dots.isAttachedToWindow) return
                dots.text = frames[step % frames.size]; step++
                dots.postDelayed(this, 420)
            }
        }
        dots.post(runnable)
    }

    // Render bubble text, collapsing scraped "Browser / Completed · …"
    // chrome lines into a tappable chip so the answer reads clean.
    private fun addBubbleContent(bubble: LinearLayout, content: String, maxBubbleText: Int) {
        // Size the bubble to its widest line so text flows sideways like
        // the old app instead of collapsing into a narrow column.
        val paint = android.text.TextPaint().apply {
            textSize = 14.5f * resources.displayMetrics.scaledDensity
        }
        var widest = 0f
        for (line in content.split("\n")) {
            val w = paint.measureText(line)
            if (w > widest) widest = w
        }
        bubble.minimumWidth = minOf(widest.toInt(), maxBubbleText) + ui.dp(26)
        val lines = content.split("\n")
        val browserIdx = lines.indexOfFirst { it.trim().equals("Browser", ignoreCase = true) }
        val statusLine = if (browserIdx >= 0) lines.getOrNull(browserIdx + 1)?.trim() ?: "" else ""
        val isBrowserChrome = browserIdx >= 0 &&
            listOf("Completed", "Working", "Running", "Failed", "Done").any { statusLine.startsWith(it) }
        if (!isBrowserChrome) {
            bubble.addView(ui.label(content, 14.5f)
                .apply { setTextIsSelectable(true); maxWidth = maxBubbleText },
                ui.lp(ui.match))
            return
        }
        val before = lines.subList(0, browserIdx).joinToString("\n").trim()
        val after = lines.subList(browserIdx + 2, lines.size).joinToString("\n").trim()
        if (before.isNotEmpty()) {
            bubble.addView(ui.label(before, 14.5f)
                .apply { setTextIsSelectable(true); maxWidth = maxBubbleText },
                ui.lp(ui.match))
            bubble.addView(ui.spacer(6))
        }
        val done = statusLine.startsWith("Completed") || statusLine.startsWith("Done")
        val detail = ui.mutedLabel(statusLine, 11f)
        detail.visibility = View.GONE
        val chip = ui.chip(if (done) "\uD83C\uDF10 Browser selesai" else "\uD83C\uDF10 Browser berjalan", false) {
            detail.visibility = if (detail.visibility == View.GONE) View.VISIBLE else View.GONE
        }
        bubble.addView(chip, ui.lp(ui.wrap))
        bubble.addView(detail)
        if (after.isNotEmpty()) {
            bubble.addView(ui.spacer(6))
            bubble.addView(ui.label(after, 14.5f)
                .apply { setTextIsSelectable(true); maxWidth = maxBubbleText },
                ui.lp(ui.match))
        }
    }

    private fun messageView(groupId: String, m: GroupChatMessage): View {
        val progress = engine.progressByMessage[m.id]
        if (m.isUser) {
            // Own messages: blue bubble on the right.
            val row = ui.row()
            row.gravity = Gravity.BOTTOM or Gravity.END
            val bubble = ui.column()
            bubble.background = ui.bubbleBg(mine = true)
            bubble.setPadding(ui.dp(13), ui.dp(9), ui.dp(13), ui.dp(9))
            val maxBubbleText = (resources.displayMetrics.widthPixels * 0.74).toInt()
            bubble.addView(ui.label(m.content, 14.5f, android.graphics.Color.WHITE)
                .apply { setTextIsSelectable(true); maxWidth = maxBubbleText })
            row.addView(bubble, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            row.addView(ui.gradientTile("\uD83D\uDC64", 30, 15f, 9), ui.lp(ui.wrap, start = 8))
            return row
        }
        // Agent messages: avatar + name on the left, bubble beside it.
        val row = ui.row()
        row.gravity = Gravity.TOP
        val senderAcc = m.accountId?.let { store.account(it) }
        if (senderAcc != null) row.addView(ui.accountAvatar(senderAcc, 30))
        else row.addView(ui.avatar(m.senderName, m.colorHex ?: "#2462EA", 30))
        val col = ui.column()
        val head = ui.row()
        head.addView(ui.label(m.senderName, 13f, ui.text, true))
        head.addView(ui.badge("Muse", true), ui.lp(ui.wrap, start = 6))
        m.stageLabel?.let { head.addView(ui.mutedLabel(" · $it", 11f)) }
        head.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
        val statusColor = when (m.status) {
            GroupChatStatus.DONE -> ui.muted
            GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN,
            GroupChatStatus.TIMED_OUT -> ui.danger
            else -> ui.accent
        }
        val timerLabel = ui.mutedLabel(elapsedText(m), 11f)
        timerLabel.tag = "timer:${m.id}"
        head.addView(timerLabel)
        head.addView(ui.label(m.status.label, 11f, statusColor, true), ui.lp(ui.wrap, start = 6))
        col.addView(head)
        col.addView(ui.spacer(4))
        val bubble = ui.column()
        bubble.background = ui.bubbleBg(mine = false)
        bubble.setPadding(ui.dp(13), ui.dp(9), ui.dp(13), ui.dp(9))
        val maxBubbleText = (resources.displayMetrics.widthPixels * 0.74).toInt()
        if (m.content.isNotEmpty()) {
            addBubbleContent(bubble, m.content, maxBubbleText)
            if (!m.status.isTerminal) addTypingDots(bubble)
        } else if (!m.status.isTerminal) {
            bubble.addView(ui.mutedLabel(progress ?: when (m.status) {
                GroupChatStatus.QUEUED -> "Antre — mulai saat slot kosong."
                else -> "Lagi kerja…"
            }, 13f))
            addTypingDots(bubble)
        }
        if (m.date > 0) {
            val timeLabel = ui.mutedLabel(
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(m.date)), 10f)
            timeLabel.gravity = Gravity.END
            bubble.addView(timeLabel)
        }
        m.error?.let {
            if (m.content.isNotEmpty()) bubble.addView(ui.spacer(6))
            bubble.addView(ui.label(it, 13f, ui.danger))
        }
        head.setOnLongClickListener { messageMenu(groupId, m); true }
        col.addView(bubble, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { gravity = Gravity.START })
        row.addView(col, ui.lp(0, weight = 1f, start = 8))
        if (m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) {
            val wrapCol = ui.column()
            wrapCol.addView(row)
            wrapCol.addView(ui.spacer(6))
            val r2 = ui.row()
            r2.addView(ui.spacer(0), ui.lp(ui.dp(38)))
            r2.addView(ui.button("Retry") {
                engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
            }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Open account") {
                m.accountId?.let { if (store.account(it) != null) show(Screen.Account(it)) }
            }, ui.lp(0, weight = 1f))
            wrapCol.addView(r2)
            return wrapCol
        }
        return row
    }

    private fun copyToClipboard(text: String, label: String = "Muse Switcher") {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("Tersalin.")
    }

    private fun messageMenu(groupId: String, m: GroupChatMessage) {
        val options = mutableListOf("Copy text")
        if (!m.isUser && store.account(m.accountId) != null) options.add("Continue in account")
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) options.add("Retry")
        styleDialog(AlertDialog.Builder(this).setTitle(m.senderName.ifEmpty { "Message" })
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Copy text" -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Muse Switcher", m.content))
                        toast("Copied.")
                    }
                    "Continue in account" -> m.accountId?.let { show(Screen.Account(it)) }
                    "Retry" -> engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
                }
            }.create()).show()
    }

    private fun mentionPicker(groupId: String) {
        val group = store.group(groupId) ?: return
        val body = ui.column()
        body.addView(ui.label("Mention", 17f, ui.text, true))
        body.addView(ui.spacer(12))
        lateinit var dialog: AlertDialog
        fun pick(token: String) {
            val composer = threadComposer ?: return
            val at = composer.selectionStart.coerceAtLeast(0)
            composer.text.insert(at, token)
            composer.requestFocus()
            dialog.dismiss()
        }
        fun optionRow(glyph: String, title: String, sub: String, token: String) {
            val inner = ui.row()
            inner.addView(ui.gradientTile(glyph, 36, 16f, 11))
            val names = ui.column()
            names.addView(ui.label(title, 15f, ui.text, true))
            names.addView(ui.mutedLabel(sub, 12f))
            inner.addView(names, ui.lp(0, weight = 1f, start = 10))
            body.addView(ui.compactCard(inner) { pick(token) })
            body.addView(ui.spacer(8))
        }
        optionRow("@", "@all", "Semua anggota", "@all ")
        for (member in group.members) {
            val acc = store.account(member.accountId) ?: continue
            val inner = ui.row()
            inner.addView(ui.accountAvatar(acc, 36))
            val names = ui.column()
            names.addView(ui.label("@" + acc.name, 15f, ui.text, true))
            names.addView(ui.mutedLabel(
                store.quota[acc.id]?.planRemainingPercent?.let { "$it% tersisa" } ?: "Anggota grup", 12f))
            inner.addView(names, ui.lp(0, weight = 1f, start = 10))
            body.addView(ui.compactCard(inner) { pick("@" + acc.name + " ") })
            body.addView(ui.spacer(8))
        }
        body.addView(ui.button("Batal") { dialog.dismiss() }, ui.lp(ui.match))
        val scroll = android.widget.ScrollView(this)
        val pad = ui.column(body)
        pad.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(14))
        scroll.addView(pad)
        dialog = AlertDialog.Builder(this).setView(scroll).create()
        styleDialog(dialog).show()
    }

    // ---- Group settings: members, roles, context, skills, mode ----

    private fun groupSettingsScreen(groupId: String?): View {
        val existing = groupId?.let { store.group(it) }
        val group = existing ?: GroupChatGroup()
        val col = ui.column()
        col.addView(header(if (existing == null) "Grup baru" else "Pengaturan grup") {
            if (existing != null) show(Screen.Thread(group.id)) else show(Screen.Groups)
        })
        col.addView(ui.spacer(16))
        val nameInput = ui.input("Nama grup", group.name)
        val modeInner = ui.column()
        modeInner.addView(nameInput)
        modeInner.addView(ui.spacer(12))
        modeInner.addView(ui.divider())
        modeInner.addView(ui.spacer(12))
        modeInner.addView(ui.mutedLabel("Parallel: semua menjawab prompt yang sama. Review: satu draf, yang lain meninjau, lalu sintesis akhir. A2A relay: anggota bisa oper tugas ke anggota lain lewat @mention.", 13f))
        modeInner.addView(ui.spacer(10))
        var mode = group.workflowMode
        val modeRow = ui.row()
        fun drawModes() {
            modeRow.removeAllViews()
            for (m in GroupWorkflowMode.values()) {
                modeRow.addView(ui.chip(m.label, mode == m) { mode = m; drawModes() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawModes()
        modeInner.addView(modeRow)
        col.addView(ui.spacer(10))
        var hops = group.maxRelayHops
        val hopRow = ui.row()
        fun drawHops() {
            hopRow.removeAllViews()
            hopRow.addView(ui.mutedLabel("Estafet A2A maks:  "), ui.lp(ui.wrap))
            for (h in 1..3) {
                hopRow.addView(ui.chip(h.toString(), hops == h) { hops = h; drawHops() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawHops()
        modeInner.addView(hopRow)
        col.addView(ui.sectionCard("\u2699", "#5856D6", "Mode kerja",
            "Nama grup + cara anggota bekerja", modeInner))
        col.addView(ui.spacer(16))

        val membersInner = ui.column()
        membersInner.addView(ui.mutedLabel("Maks ${GroupEngine.MAX_CONCURRENT} anggota jalan bersamaan; tiap akun memakai kuotanya sendiri.", 12f))
        membersInner.addView(ui.spacer(8))
        val memberBoxes = mutableListOf<Triple<MuseAccount, android.widget.CheckBox, EditText>>()
        for (acc in store.accounts) {
            val member = group.members.firstOrNull { it.accountId == acc.id }
            val box = ui.check(acc.name, member != null)
            val role = ui.input("Peran (opsional)", member?.role ?: "")
            role.visibility = if (member?.role.isNullOrEmpty()) View.GONE else View.VISIBLE
            val roleToggle = ui.chip("Peran", role.visibility == View.VISIBLE) {
                role.visibility = if (role.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
            val memberRow = ui.row()
            memberRow.addView(ui.accountAvatar(acc, 30))
            memberRow.addView(box, ui.lp(0, weight = 1f, start = 6))
            memberRow.addView(roleToggle, ui.lp(ui.wrap))
            membersInner.addView(memberRow)
            membersInner.addView(role)
            membersInner.addView(ui.spacer(8))
            memberBoxes.add(Triple(acc, box, role))
        }

        col.addView(ui.sectionCard("\uD83D\uDC65", "#007AFF", "Anggota",
            "Akun yang ikut grup ini", membersInner))
        col.addView(ui.spacer(16))

        val ctxInner = ui.column()
        ctxInner.addView(ui.mutedLabel("Dikirim ke tiap anggota di giliran pertamanya. Maks 8000 karakter.", 12f))
        ctxInner.addView(ui.spacer(8))
        val contextInput = ui.input("Hal yang perlu diketahui grup ini…", group.sharedContext,
            multiline = true, minLines = 4)
        ctxInner.addView(contextInput)
        col.addView(ui.sectionCard("\uD83D\uDCDD", "#FF9F0A", "Konteks bersama",
            "Bekal awal untuk semua anggota", ctxInner))
        col.addView(ui.spacer(16))

        val skillInner = ui.column()
        skillInner.addView(ui.mutedLabel("Teks instruksi yang dibagikan ke semua anggota grup.", 12f))
        skillInner.addView(ui.spacer(8))
        val skillsCol = ui.column()
        skillInner.addView(skillsCol)
        fun drawSkills() {
            skillsCol.removeAllViews()
            for (skill in group.skills) {
                val r = ui.row()
                val box = ui.check(skill.name.ifEmpty { "Skill" }, skill.enabled)
                box.setOnCheckedChangeListener { _, checked -> skill.enabled = checked }
                r.addView(box, ui.lp(0, weight = 1f))
                r.addView(ui.button("Edit") { editSkill(skill) { drawSkills() } }, ui.lp(ui.wrap, end = 6))
                r.addView(ui.button("✕", dangerBtn = true) {
                    group.skills.remove(skill); drawSkills()
                }, ui.lp(ui.wrap))
                skillsCol.addView(r)
                skillsCol.addView(ui.spacer(6))
            }
            if (group.skills.isEmpty()) skillsCol.addView(ui.mutedLabel("Belum ada skill."))
        }
        drawSkills()
        skillInner.addView(ui.spacer(6))
        skillInner.addView(ui.button("+ Tambah skill") {
            val skill = GroupSharedSkill()
            editSkill(skill) {
                if (skill.name.isNotEmpty() || skill.content.isNotEmpty()) group.skills.add(skill)
                drawSkills()
            }
        })

        col.addView(ui.sectionCard("\uD83E\uDDE0", "#64D2FF", "Skill grup",
            "Instruksi bersama tiap ronde", skillInner))
        col.addView(ui.spacer(16))
        col.addView(ui.button(if (existing == null) "Buat grup" else "Simpan", primary = true) {
            val members = memberBoxes.filter { it.second.isChecked }.map {
                GroupChatMember(it.first.id, it.third.text.toString().trim().ifEmpty { null })
            }
            if (members.isEmpty()) { toast("Pilih minimal satu anggota."); return@button }
            group.name = nameInput.text.toString().trim().ifEmpty { "Group" }
            group.workflowMode = mode
            group.maxRelayHops = hops.coerceIn(1, 3)
            group.members = members.toMutableList()
            group.sharedContext = contextInput.text.toString().take(8000)
            if (existing == null) store.groups.add(group)
            store.saveGroups()
            engine.invalidateKnowledge(group.id)
            show(Screen.Thread(group.id))
        })

        if (existing != null) {
            col.addView(ui.spacer(22))
            col.addView(ui.button("Add last round summary to shared context") {
                val summary = GroupLogic.summarizeLatestRound(group.messages)
                if (summary == null) toast("No finished round to summarize yet.")
                else {
                    group.sharedContext =
                        (group.sharedContext.trim() + "\n\n" + summary).trim().take(8000)
                    store.saveGroups(); engine.invalidateKnowledge(group.id)
                    toast("Summary added. Members get it on the next round.")
                    show(Screen.GroupSettings(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("New topic (clear messages)") {
                confirm("Clear this group's messages?",
                    "“${group.name}” starts over: its messages here are cleared and every member is re-briefed on the next send. Members, roles and skills stay. Nothing is deleted inside the accounts' own muse.ai chats.",
                    "Clear") {
                    group.messages.clear(); store.saveGroups()
                    engine.invalidateKnowledge(group.id)
                    show(Screen.Thread(group.id))
                }
            })
            col.addView(ui.spacer(10))
            col.addView(ui.button("Delete group", dangerBtn = true) {
                confirm("Delete “${group.name}”?",
                    "The group and its whole message history (${group.messages.size} message(s)), shared context and skills are removed from this phone. The accounts themselves, and the chats inside muse.ai, are untouched. This cannot be undone.",
                    "Delete") {
                    store.groups.remove(group); store.saveGroups()
                    show(Screen.Groups)
                }
            })
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun editSkill(skill: GroupSharedSkill, done: () -> Unit) {
        val name = ui.input("Skill name", skill.name)
        val desc = ui.input("Description (optional)", skill.description)
        val content = ui.input("Skill content…", skill.content, multiline = true, minLines = 5)
        val box = ui.column(name, ui.spacer(10), desc, ui.spacer(10), content)
        box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(4))
        val scroll = ScrollView(this).apply { addView(box) }
        styleDialog(AlertDialog.Builder(this).setTitle("Skill").setView(scroll)
            .setNegativeButton("Cancel") { _, _ -> done() }
            .setPositiveButton("Save") { _, _ ->
                skill.name = name.text.toString().trim()
                skill.description = desc.text.toString().trim()
                skill.content = content.text.toString()
                done()
            }.create()).show()
    }
}
