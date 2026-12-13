package com.fallahibagaskara.museswitcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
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
    private var chipAuto = false
    private var chipGroupId: String? = null

    private var pendingExport: String? = null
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

    companion object {
        private const val REQ_IMPORT_FILE = 41
        private const val REQ_EXPORT_FILE = 42
        private const val REQ_WEB_FILE = 43
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        store = AppStore(this)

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
        webViews.protectedIds = {
            val ids = mutableSetOf<String>()
            (screen as? Screen.Account)?.let { ids.add(it.id) }
            // Auto-approve accounts stay cached while background mode is on.
            if (AutoApproveService.isEnabled(this)) {
                store.accounts.filter { it.autoApprove }.forEach { ids.add(it.id) }
            }
            store.accounts.forEach { acc ->
                val v = webViews.existing(acc.id)
                if (v != null && engine.mountedWebViews.any { it === v }) ids.add(acc.id)
            }
            ids
        }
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
        show(Screen.Dashboard)
        // Collect auto-approve clicks into the audit log.
        scope.launch {
            while (true) {
                delay(5000)
                for (id in webViews.liveIds()) {
                    webViews.drainAutoApproveLog(id)
                    AutoApproveService.saveLastUrl(
                        this@MainActivity, id, webViews.existing(id)?.url)
                }
            }
        }
    }

    override fun onDestroy() {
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
        screen = s
        threadMessages = null; threadScroll = null; threadComposer = null
        threadChips = null; threadActions = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        uiLayer.removeAllViews()
        val view = when (s) {
            Screen.Dashboard -> dashboardScreen()
            Screen.AddAccount -> addAccountScreen()
            Screen.Manage -> manageScreen()
            Screen.Tutorial -> tutorialScreen()
            Screen.ProxyTutorial -> proxyTutorialScreen()
            is Screen.Proxy -> proxyScreen(s.id)
            Screen.Groups -> groupsScreen()
            is Screen.Account -> accountScreen(s.id)
            is Screen.Thread -> threadScreen(s.groupId)
            is Screen.GroupSettings -> groupSettingsScreen(s.groupId)
        }
        uiLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
        syncWebLayer()
    }

    /** Streaming/quota updates: patch the thread in place, redraw simple screens. */
    private fun refreshSoft() {
        when (val s = screen) {
            is Screen.Thread -> updateThread(s.groupId)
            Screen.Dashboard -> if (!engine.isRunning) show(Screen.Dashboard)
            else -> { }
        }
        if (engine.isRunning) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncWebLayer() {
        // Group waves stay attached behind the UI; the account on screen
        // owns its WebView in the UI layer instead.
        val onScreen = (screen as? Screen.Account)?.let { webViews.existing(it.id) }
        val wanted = engine.mountedWebViews.filter { it !== onScreen }
        val current = (0 until webLayer.childCount).map { webLayer.getChildAt(it) }
        for (child in current) if (wanted.none { it === child }) webLayer.removeView(child)
        for (view in wanted) {
            if (view.parent !== webLayer) {
                (view.parent as? ViewGroup)?.removeView(view)
                webLayer.addView(view, FrameLayout.LayoutParams(ui.match, ui.match))
            }
            view.visibility = View.VISIBLE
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
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        val hostLabel = ui.label("Sign in", 16f, ui.text, true)
        popupHostLabel = hostLabel
        bar.addView(hostLabel, ui.lp(0, weight = 1f))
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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun alert(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("OK", null).show()
    }

    private fun confirm(title: String, message: String, action: String, onYes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton("Cancel", null)
            .setPositiveButton(action) { _, _ -> onYes() }
            .show()
    }

    private fun header(title: String, back: (() -> Unit)? = null): View {
        val row = ui.row()
        if (back != null) {
            row.addView(ui.button("‹ Back") { back() }, ui.lp(ui.wrap, end = 10))
        }
        row.addView(ui.title(title, 21f), ui.lp(0, weight = 1f))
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
                col.addView(ui.spacer(6)); col.addView(ui.quotaBar(remaining))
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

    private fun dashboardScreen(): View {
        val col = ui.column()
        // iOS navigation title + "+" toolbar button.
        val titleRow = ui.row()
        titleRow.addView(ui.title("Muse Switcher", 27f), ui.lp(0, weight = 1f))
        titleRow.addView(ui.button("+", primary = true) { show(Screen.AddAccount) }, ui.lp(ui.wrap))
        col.addView(titleRow)
        col.addView(ui.spacer(16))

        if (store.accounts.isEmpty()) {
            // iOS emptyState.
            val empty = ui.column()
            empty.gravity = Gravity.CENTER_HORIZONTAL
            empty.addView(ui.gradientTile("👥", 84, 34f, 42))
            empty.addView(ui.spacer(16))
            empty.addView(ui.label("No accounts yet", 20f, ui.text, true))
            empty.addView(ui.spacer(6))
            val desc = ui.mutedLabel(
                "Add your first Muse account and switch between accounts without logging in again. " +
                    "Each one keeps its own isolated session, with the real desktop muse.ai.", 15f)
            desc.gravity = Gravity.CENTER
            empty.addView(desc)
            empty.addView(ui.spacer(16))
            empty.addView(ui.button("+ Add account", primary = true) { show(Screen.AddAccount) }, ui.lp(ui.match))
            empty.addView(ui.spacer(8))
            empty.addView(ui.textButton("Import a backup instead") { pickImportFile() })
            col.addView(ui.cardView(empty))
            col.addView(ui.spacer(24))
        } else {
            // ---- Summary card (iOS DashboardView.summaryCard) ----
            val n = store.accounts.size
            val heroInner = ui.column()
            val headRow = ui.row()
            val headCol = ui.column()
            headCol.addView(ui.whiteLabel(if (n == 1) "1 account" else "$n accounts", 20f, bold = true))
            headCol.addView(ui.spacer(2))
            val loggedIn = store.accounts.count { it.cookies.isNotEmpty() }
            val checked = store.accounts.count { store.quota[it.id] != null }
            headCol.addView(ui.whiteLabel("$loggedIn logged in · $checked quota checked", 15f, alpha = 217))
            headRow.addView(headCol, ui.lp(0, weight = 1f))
            if (webViews.liveIds().isNotEmpty()) {
                val refreshing = store.accounts.any { webViews.quota.isRefreshing(it.id) }
                val pill = ui.ghostPillButton(if (refreshing) "↻ Refreshing…" else "↻ Quota") { refreshLiveQuota() }
                if (refreshing) { pill.isEnabled = false; pill.alpha = 0.6f }
                headRow.addView(pill)
            }
            heroInner.addView(headRow)
            heroInner.addView(ui.spacer(14))
            heroInner.addView(ui.dividerWhite())
            heroInner.addView(ui.spacer(14))
            val best = store.accounts.mapNotNull { acc ->
                store.quota[acc.id]?.planRemainingPercent?.let { acc to it }
            }.maxByOrNull { it.second }
            if (best != null) {
                val r = ui.row()
                r.addView(ui.ghostCircle("⚡", 36, 16f))
                val bestCol = ui.column()
                bestCol.addView(ui.whiteLabel("Most quota left", 12f, alpha = 217, bold = true))
                bestCol.addView(ui.spacer(1))
                bestCol.addView(ui.whiteLabel("${best.first.name} — ${best.second}% left", 17f, bold = true))
                r.addView(bestCol, ui.lp(0, weight = 1f, start = 12))
                r.addView(ui.whitePillButton("Open") { show(Screen.Account(best.first.id)) })
                heroInner.addView(r)
            } else {
                val r = ui.row()
                r.addView(ui.whiteLabel("◉", 15f, alpha = 230))
                r.addView(ui.whiteLabel(
                    "Open an account and its quota will show up here.", 15f, alpha = 230),
                    ui.lp(0, weight = 1f, start = 8))
                heroInner.addView(r)
            }
            col.addView(ui.heroCard(heroInner))
            col.addView(ui.spacer(24))

            // ---- Group Chats card (iOS DashboardView.groupChatsCard) ----
            val gcInner = ui.row()
            gcInner.addView(ui.gradientTile("👥", 52, 22f))
            val gcCol = ui.column()
            gcCol.addView(ui.label("Group Chats", 17f, ui.text, true))
            gcCol.addView(ui.spacer(2))
            gcCol.addView(ui.mutedLabel("Your groups, with @mentions, roles, review and A2A relay.", 15f))
            gcInner.addView(gcCol, ui.lp(0, weight = 1f, start = 14))
            gcInner.addView(ui.label("›", 22f, ui.muted))
            col.addView(ui.cardView(gcInner) { show(Screen.Groups) })
            col.addView(ui.spacer(24))

            // ---- Accounts header (iOS DashboardView.accountsSection) ----
            val accHead = ui.row()
            accHead.addView(ui.label("Accounts", 17f, ui.text, true))
            accHead.addView(ui.countPill("$n"), ui.lp(ui.wrap, start = 8))
            // Height must be an explicit 0, never WRAP_CONTENT: spacer() is a
            // plain View, and a plain View measured AT_MOST takes the whole
            // spec size (View.getDefaultSize), so lp(0, weight = 1f) — whose
            // height defaults to WRAP_CONTENT — inflated this row to all the
            // height left in the viewport whenever the dashboard content was
            // shorter than the screen (fillViewport remeasure), pushing the
            // account cards below the fold with no scroll range. With two
            // accounts the content exceeded the viewport, no remeasure
            // happened, and the cards appeared — the reported bug.
            accHead.addView(ui.spacer(0), ui.lp(0, 0, weight = 1f))
            accHead.addView(ui.textButton("Manage") { manageSelected.clear(); show(Screen.Manage) })
            col.addView(accHead)
            col.addView(ui.spacer(12))

            for (acc in store.accounts) {
                val inner = ui.column()
                val r = ui.row()
                r.addView(ui.avatar(acc.name, acc.colorHex, 52))
                val names = ui.column()
                names.addView(ui.label(acc.name, 17f, ui.text, true))
                names.addView(ui.mutedLabel(
                    acc.email ?: if (acc.cookies.isNotEmpty()) "Logged in" else "Not logged in", 15f))
                acc.proxy?.let { proxy ->
                    names.addView(ui.spacer(4))
                    names.addView(ui.badge(proxy.badgeText, proxy.enabled),
                        ui.lp(ui.wrap))
                }
                r.addView(names, ui.lp(0, weight = 1f, start = 12))
                if (webViews.quota.isRefreshing(acc.id)) {
                    r.addView(ui.mutedLabel("…", 17f))
                } else {
                    r.addView(ui.label("›", 22f, ui.muted))
                }
                inner.addView(r)
                if (acc.autoApprove) {
                    inner.addView(ui.spacer(8))
                    inner.addView(ui.label(
                        "🛡 Auto-approve ON — tool Allow buttons are clicked automatically",
                        13f, ui.warn, true))
                }
                inner.addView(ui.spacer(14))
                inner.addView(quotaRows(acc))
                col.addView(ui.cardView(inner) { show(Screen.Account(acc.id)) })
                col.addView(ui.spacer(12))
            }
        }

        // ---- Auto-approve audit ----
        col.addView(ui.spacer(12))
        col.addView(ui.label("Auto-approve", 17f, ui.text, true))
        col.addView(ui.spacer(12))
        val aaInner = ui.column()
        aaInner.addView(ui.mutedLabel(
            "Off by default, per account. Turn it on in Manage accounts for one account only. " +
                "Only exact one-time “Allow”/“Approve” buttons on standard tool-approval cards are clicked; " +
                "payment, sending email/messages, deleting, passwords/security, “Always allow” and anything " +
                "ambiguous always stay manual. The setting is local to this phone and is not included in cookie backups.", 13f))
        aaInner.addView(ui.spacer(10))
        val bgOn = AutoApproveService.isEnabled(this)
        val aaAccounts = store.accounts.filter { it.autoApprove }
        aaInner.addView(ui.label(
            if (bgOn) "🌙 Background mode ON — approvals keep working with the app closed"
            else "🌙 Background mode OFF", 14f, if (bgOn) ui.warn else ui.text, true))
        aaInner.addView(ui.spacer(4))
        aaInner.addView(ui.mutedLabel(
            "Keeps the pages of auto-approve accounts alive in a foreground service " +
                "(persistent notification, Stop button included), so approvals are clicked " +
                "while you are away — even after closing the app from recents. Open each " +
                "account once first so its chat page is known. Accounts with an active " +
                "proxy are skipped in background mode (Android proxy is app-wide; their " +
                "page is never fetched direct). Max ${AutoApproveService.MAX_ACCOUNTS} accounts. " +
                "Uses some battery while on.", 13f))
        aaInner.addView(ui.spacer(8))
        aaInner.addView(ui.button(
            if (bgOn) "Turn off background mode" else "Turn on background mode"
        ) { toggleBackgroundAutoApprove() }, ui.lp(ui.match))
        if (aaAccounts.isEmpty()) {
            aaInner.addView(ui.spacer(6))
            aaInner.addView(ui.mutedLabel(
                "No account has auto-approve on yet — turn it on per account in Manage first.", 13f))
        }
        if (store.autoApproveLog.isEmpty()) {
            aaInner.addView(ui.spacer(8))
            aaInner.addView(ui.mutedLabel("No auto-approvals logged yet.", 13f))
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            for (entry in store.autoApproveLog.takeLast(10).reversed()) {
                aaInner.addView(ui.spacer(8))
                aaInner.addView(ui.label(
                    "🛡 ${entry.accountName} · “${entry.label}” · ${fmt.format(Date(entry.at))}",
                    13f, ui.text))
            }
        }
        col.addView(ui.cardView(aaInner))

        // ---- Backup (iOS DashboardView.backupSection; Android's dialog covers export + import) ----
        col.addView(ui.spacer(12))
        col.addView(ui.label("Backup", 17f, ui.text, true))
        col.addView(ui.spacer(12))
        val bkInner = ui.row()
        bkInner.addView(ui.colorTile("⇪", "#007AFF", 36, 18f, 9))
        val bkCol = ui.column()
        bkCol.addView(ui.label("Export / Import backup", 15f, ui.text, true))
        bkCol.addView(ui.mutedLabel("Plain cookies backup (JSON)", 12f))
        bkInner.addView(bkCol, ui.lp(0, weight = 1f, start = 12))
        bkInner.addView(ui.label("›", 22f, ui.muted))
        col.addView(ui.cardView(bkInner) { backupMenu() })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel(
            "The backup file is unprotected — treat it like a password. It uses the same format as the Mac app, " +
                "so you can move accounts between devices. Proxy settings and passwords are not included.", 12f))

        col.addView(ui.spacer(12))
        col.addView(ui.mutedLabel("Muse Switcher 1.7.6 · Android", 11f))
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun toggleBackgroundAutoApprove() {
        if (AutoApproveService.isEnabled(this)) {
            AutoApproveService.stop(this)
            toast("Background auto-approve off.")
            show(Screen.Dashboard)
            return
        }
        if (store.accounts.none { it.autoApprove }) {
            toast("Turn on auto-approve for at least one account first (Manage accounts).")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 51)
        }
        AutoApproveService.start(this)
        toast("Background auto-approve on. A persistent notification shows it is running.")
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
        show(Screen.Dashboard)
    }

    private fun refreshLiveQuota() {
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
        for (id in live) {
            webViews.drainAutoApproveLog(id)
            if (webViews.proxyRouteReady(id)) {
                webViews.existing(id)?.let { webViews.quota.refresh(id, it, force = true) }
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
        (view.parent as? ViewGroup)?.removeView(view)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card)
            setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        bar.addView(ui.button("‹") { show(Screen.Dashboard) }, ui.lp(ui.wrap, end = 8))
        val snap = store.quota[acc.id]
        val pillText = acc.name + (snap?.planRemainingPercent?.let { " · $it%" } ?: "") + "  ▾"
        bar.addView(ui.chip(pillText, true) { quickSwitch(acc.id) }, ui.lp(0, weight = 1f, end = 8))
        bar.addView(ui.button("↻") {
            // Make sure this account's route is the applied one
            // before its page fetches quota through it.
            scope.launch {
                if (webViews.prepareProxyFor(acc)) {
                    webViews.quota.refresh(acc.id, view, force = true)
                }
            }
            toast("Checking quota…")
        }, ui.lp(ui.wrap, end = 8))
        bar.addView(ui.button("⌂") { view.loadUrl(WebViewManager.MUSE_URL) }, ui.lp(ui.wrap))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.bg)
        }
        col.addView(bar, LinearLayout.LayoutParams(ui.match, ui.wrap))
        // Current host, always visible: a contained sign-in may be on an
        // IdP host inside this view, and the user must see which one.
        val routeText = acc.proxy?.takeIf { it.isActive }?.let {
            " \u00b7 proxy ${it.type.label} ${it.host}:${it.port}"
        } ?: " \u00b7 direct"
        val hostLabel = ui.mutedLabel(
            (view.url?.let { Uri.parse(it).host } ?: "muse.ai") + routeText, 11f)
        hostLabel.setPadding(ui.dp(12), ui.dp(2), ui.dp(12), ui.dp(4))
        hostLabel.setBackgroundColor(ui.card)
        accountHostLabel = hostLabel
        accountHostAccountId = acc.id
        col.addView(hostLabel, LinearLayout.LayoutParams(ui.match, ui.wrap))
        col.addView(view, LinearLayout.LayoutParams(ui.match, 0, 1f))
        return col
    }

    private fun quickSwitch(currentId: String) {
        val names = store.accounts.map { acc ->
            val q = store.quota[acc.id]?.planRemainingPercent?.let { " · $it% left" } ?: ""
            (if (acc.id == currentId) "● " else "") + acc.name + q
        }.toTypedArray()
        AlertDialog.Builder(this).setTitle("Switch account")
            .setItems(names) { _, which -> show(Screen.Account(store.accounts[which].id)) }
            .setNegativeButton("Cancel", null).show()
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
            if (text.isEmpty()) return null to null
            val parsed = ProxyLogic.parse(text)
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5) " +
                        "or host:port:user:pass \u2014 or clear the field to use your " +
                        "normal connection. The proxy tutorial shows examples.")
                return null
            }
            return parsed.first to parsed.second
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
        col.addView(header("Add account") { show(Screen.Dashboard) })
        col.addView(ui.spacer(16))
        col.addView(nameInput); col.addView(ui.spacer(10)); col.addView(emailInput)
        col.addView(ui.spacer(10)); col.addView(proxyInput)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Optional dedicated proxy for this account only. Leave empty for your normal " +
                "connection. Never use a free proxy for a logged-in account.", 12f))
        col.addView(ui.spacer(6))
        col.addView(ui.button("How do I get a proxy?") {
            proxyTutorialReturn = Screen.AddAccount
            show(Screen.ProxyTutorial)
        }, ui.lp(ui.match))
        col.addView(ui.spacer(20))
        col.addView(ui.label("Sign in here", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("After creating the account, muse.ai opens in its own isolated view. Sign in once — your session is saved automatically."))
        col.addView(ui.spacer(10))
        col.addView(ui.button("Create and sign in", primary = true) {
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
        })
        col.addView(ui.spacer(24))
        col.addView(ui.label("Or import cookies", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("JSON array, Netscape cookies.txt, or a raw name=value; header. Cookies are your login — never send them to anyone."))
        col.addView(ui.spacer(10))
        col.addView(cookieInput)
        col.addView(ui.spacer(10))
        col.addView(ui.button("Import cookies", primary = true) {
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
        })
        col.addView(ui.spacer(10))
        val r = ui.row()
        r.addView(ui.button("Choose a file…") { pickImportFile() }, ui.lp(0, weight = 1f, end = 8))
        r.addView(ui.button("How do I get cookies?") { show(Screen.Tutorial) }, ui.lp(0, weight = 1f))
        col.addView(r)
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel("A file can be a Muse Switcher plain backup (all accounts, duplicates skipped) or one account's cookies."))
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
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
        col.addView(header("Manage accounts") { show(Screen.Dashboard) })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("Rename, set a dedicated proxy, move accounts up or down, or tick several and delete them together. Deleting wipes that account's isolated profile on this phone; the Muse account itself is untouched."))
        col.addView(ui.spacer(14))
        val top = ui.row()
        top.addView(ui.button(if (manageSelected.size == store.accounts.size && store.accounts.isNotEmpty()) "Select none" else "Select all") {
            manageSelected = if (manageSelected.size == store.accounts.size) mutableSetOf()
            else store.accounts.map { it.id }.toMutableSet()
            show(Screen.Manage)
        }, ui.lp(0, weight = 1f, end = 8))
        top.addView(ui.button("Delete selected (${manageSelected.size})", dangerBtn = true) {
            if (manageSelected.isEmpty()) { toast("Tick at least one account first."); return@button }
            val names = store.accounts.filter { it.id in manageSelected }.joinToString(", ") { it.name }
            confirm("Delete ${manageSelected.size} account(s)?",
                "$names\n\nTheir saved sessions on this phone are wiped. The Muse accounts and chats themselves stay. This cannot be undone.",
                "Delete") { deleteAccounts(manageSelected.toSet()) }
        }, ui.lp(0, weight = 1f))
        col.addView(top)
        col.addView(ui.spacer(14))

        store.accounts.forEachIndexed { index, acc ->
            val inner = ui.column()
            val r = ui.row()
            val box = ui.check("", acc.id in manageSelected)
            box.setOnCheckedChangeListener { _, checked ->
                if (checked) manageSelected.add(acc.id) else manageSelected.remove(acc.id)
            }
            r.addView(box)
            r.addView(ui.avatar(acc.name, acc.colorHex, 38))
            val nameCol = ui.column()
            nameCol.addView(ui.label("  ${acc.name}", 16f, ui.text, true))
            acc.proxy?.let { proxy ->
                nameCol.addView(ui.badge(proxy.badgeText, proxy.enabled), ui.lp(ui.wrap, start = 6, top = 3))
            }
            r.addView(nameCol, ui.lp(0, weight = 1f))
            r.addView(ui.button("↑") { moveAccount(index, -1) }, ui.lp(ui.wrap, end = 6))
            r.addView(ui.button("↓") { moveAccount(index, 1) }, ui.lp(ui.wrap))
            inner.addView(r)
            inner.addView(ui.spacer(8))
            if (acc.autoApprove) {
                inner.addView(ui.spacer(8))
                inner.addView(ui.label("🛡 Auto-approve ON", 13f, ui.warn, true))
            }
            inner.addView(ui.spacer(8))
            inner.addView(ui.button(
                if (acc.autoApprove) "Turn off auto-approve" else "Turn on auto-approve…"
            ) { toggleAutoApprove(acc) }, ui.lp(ui.match))
            inner.addView(ui.spacer(8))
            val r2 = ui.row()
            r2.addView(ui.button("Rename") { renameAccount(acc) }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Proxy") { show(Screen.Proxy(acc.id)) }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Delete", dangerBtn = true) {
                confirm("Delete ${acc.name}?",
                    "Its saved session on this phone is wiped. The Muse account itself stays.",
                    "Delete") { deleteAccounts(setOf(acc.id)) }
            }, ui.lp(0, weight = 1f))
            inner.addView(r2)
            col.addView(ui.cardView(inner))
            col.addView(ui.spacer(10))
        }
        if (store.accounts.isEmpty()) col.addView(ui.mutedLabel("No accounts yet."))
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun toggleAutoApprove(acc: MuseAccount) {
        if (acc.autoApprove) {
            acc.autoApprove = false
            store.saveAccounts()
            webViews.applyAutoApprove(acc.id, false)
            toast("Auto-approve off for ${acc.name}. Approvals wait for you again.")
            show(Screen.Manage)
            return
        }
        confirm(
            "Turn on auto-approve for ${acc.name}?",
            "One-time tool “Allow” buttons for this account only will be clicked automatically, " +
                "without waiting for you. Payment/purchase, sending email or messages to people, " +
                "deleting data, password/credential/security changes, “Always allow”, and anything " +
                "ambiguous still stay manual — but detection is text-based and cannot be perfect. " +
                "Only turn this on for an account where that trade-off is acceptable.",
            "Turn on"
        ) {
            acc.autoApprove = true
            store.saveAccounts()
            webViews.applyAutoApprove(acc.id, true)
            toast("Auto-approve ON for ${acc.name}.")
            show(Screen.Manage)
        }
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
        AlertDialog.Builder(this).setTitle("Rename account").setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    acc.name = n
                    acc.email = email.text.toString().trim().ifEmpty { null }
                    store.saveAccounts()
                }
                show(Screen.Manage)
            }.show()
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
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "Only this account uses this proxy \u2014 sign-in, chats, quota, downloads and " +
                "group chats included. If the proxy is down, this account will not load " +
                "instead of silently using your real IP."))
        col.addView(ui.spacer(8))
        col.addView(ui.cardView(ui.mutedLabel(
            "Honest Android limit: Android applies one proxy to the whole app at a time, " +
                "not per account profile. This app switches it to the account in use " +
                "before that account loads or sends, reloads a page that was loaded " +
                "under another route, and runs group turns with different proxies one " +
                "at a time so no account ever sends through another's proxy. On iPhone " +
                "and desktop each account truly has its own.", 13f)))
        col.addView(ui.spacer(14))

        val enabledCheck = ui.check(
            "Use a dedicated proxy for this account", existing?.enabled ?: false)
        col.addView(enabledCheck)
        col.addView(ui.spacer(12))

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
        }
        socksChip = ui.chip("SOCKS5", type == ProxyType.SOCKS5) {
            type = ProxyType.SOCKS5; drawTypeChips()
        }
        typeRow.addView(httpChip, ui.lp(0, weight = 1f, end = 8))
        typeRow.addView(socksChip, ui.lp(0, weight = 1f))
        col.addView(typeRow)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Android note: SOCKS5 with a username/password cannot be sent by Android's " +
                "WebView (a Chromium limit) \u2014 such a proxy will fail to load. Use the " +
                "provider's HTTP endpoint for password proxies, or IP whitelist for " +
                "SOCKS5. HTTP username/password works.", 12f))
        col.addView(ui.spacer(12))

        val hostInput = ui.input("Host (gate.example.com)", existing?.host ?: "")
        val portInput = ui.input(
            "Port (8080)", existing?.let { it.port.toString() } ?: "")
        portInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        val userInput = ui.input("Username (optional)", existing?.username ?: "")
        val passInput = ui.passwordInput(
            if (existing?.hasPassword == true) {
                "Password (saved \u2014 leave blank to keep)"
            } else "Password (optional)")
        col.addView(hostInput); col.addView(ui.spacer(10))
        col.addView(portInput); col.addView(ui.spacer(10))
        col.addView(userInput); col.addView(ui.spacer(10))
        col.addView(passInput)
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel(
            "Leave username and password empty if your provider whitelists your IP. " +
                "The password is stored encrypted with a key in this phone's keystore " +
                "\u2014 never in the cookie backup.", 12f))
        col.addView(ui.spacer(16))

        val pasteInput = ui.input("Paste protocol://user:pass@host:port")
        col.addView(pasteInput)
        col.addView(ui.spacer(8))
        val pasteRow = ui.row()
        pasteRow.addView(ui.button("Fill the fields from this") {
            val parsed = ProxyLogic.parse(pasteInput.text.toString())
            if (parsed == null) {
                alert("Proxy address not recognised",
                    "Use protocol://user:pass@host:port (protocol is http or socks5) " +
                        "or host:port:user:pass \u2014 the tutorial shows examples.")
            } else {
                enabledCheck.isChecked = true
                type = parsed.first.type; drawTypeChips()
                hostInput.setText(parsed.first.host)
                portInput.setText(parsed.first.port.toString())
                userInput.setText(parsed.first.username ?: "")
                passInput.setText(parsed.second ?: "")
                pasteInput.setText("")
                toast("Filled in. Test the connection, then Save.")
            }
        }, ui.lp(0, weight = 1f, end = 8))
        pasteRow.addView(ui.button("How do I get a proxy?") {
            proxyTutorialReturn = Screen.Proxy(acc.id)
            show(Screen.ProxyTutorial)
        }, ui.lp(0, weight = 1f))
        col.addView(pasteRow)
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

        col.addView(ui.button("Test connection") {
            val checked = validated(forTest = true) ?: return@button
            val settings = checked.first ?: return@button
            testLabel.text = "Testing\u2026"
            scope.launch {
                var message = webViews.testProxy(settings, checked.second)
                if (settings.type == ProxyType.SOCKS5 && !settings.username.isNullOrEmpty()) {
                    message += "\nNote: this test can pass while the account page still " +
                        "fails \u2014 Android's WebView cannot send a SOCKS5 password. " +
                        "Use the provider's HTTP endpoint instead."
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

        col.addView(ui.button("Save", primary = true) {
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
        col.addView(ui.spacer(10))
        col.addView(ui.mutedLabel(
            "Saving reloads this account's page next time you open it, so the new route " +
                "applies to everything. The login itself is kept.", 12f))

        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    // ---- Backup / files ----

    private fun backupMenu() {
        AlertDialog.Builder(this).setTitle("Plain cookies backup (JSON)")
            .setMessage("The same format as the Mac and iOS apps. Treat the file like a password: whoever holds it is logged in. Proxy settings and passwords are not included.")
            .setPositiveButton("Export all") { _, _ -> exportBackup() }
            .setNeutralButton("Import file…") { _, _ -> pickImportFile() }
            .setNegativeButton("Cancel", null).show()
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
        AlertDialog.Builder(this).setTitle("Name this account")
            .setMessage("${cookies.size} cookies found in the file.")
            .setView(box)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Import") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isEmpty() || store.accounts.any { it.name.equals(n, true) }) {
                    toast("That name is empty or already used.")
                } else createImportedAccount(n, null, cookies)
            }.show()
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
            col.addView(ui.spacer(20)); col.addView(ui.label(title, 17f, ui.text, true)); col.addView(ui.spacer(8))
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
            col.addView(ui.spacer(20)); col.addView(ui.label(title, 17f, ui.text, true)); col.addView(ui.spacer(8))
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
        col.addView(header("Group chats") { show(Screen.Dashboard) })
        col.addView(ui.spacer(8))
        col.addView(ui.mutedLabel("One prompt to several accounts, answers side by side. Prompts go into each account's chat that is already open, like the Mac app — a group does not start new muse.ai chats. At most ${GroupEngine.MAX_CONCURRENT} accounts run at once; the rest queue."))
        col.addView(ui.spacer(14))
        col.addView(ui.button("+ New group", primary = true) {
            if (store.accounts.isEmpty()) toast("Add at least one account first.")
            else show(Screen.GroupSettings(null))
        })
        col.addView(ui.spacer(16))
        if (store.groups.isEmpty()) col.addView(ui.mutedLabel("No groups yet."))
        for (group in store.groups) {
            val inner = ui.column()
            val r = ui.row()
            r.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true), ui.lp(0, weight = 1f))
            r.addView(ui.chip(group.workflowMode.label, false) { show(Screen.Thread(group.id)) })
            inner.addView(r)
            inner.addView(ui.spacer(6))
            val names = group.members.mapNotNull { store.account(it.accountId)?.name }
            inner.addView(ui.mutedLabel(
                "${names.size} member(s)" + if (names.isNotEmpty()) ": " + names.joinToString(", ") else ""))
            inner.addView(ui.mutedLabel("${group.messages.size} message(s)" +
                if (engine.runningGroupId == group.id) " · round running…" else "", 12f))
            col.addView(ui.cardView(inner) { show(Screen.Thread(group.id)) })
            col.addView(ui.spacer(12))
        }
        val page = ui.column(col)
        page.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(32))
        return ui.scroll(page)
    }

    private fun threadScreen(groupId: String): View {
        val group = store.group(groupId) ?: return groupsScreen()
        if (chipGroupId != groupId) {
            chipGroupId = groupId; chipTargets.clear(); chipAuto = false
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(ui.bg)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(ui.card); setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        }
        bar.addView(ui.button("‹") { show(Screen.Groups) }, ui.lp(ui.wrap, end = 8))
        val titles = ui.column()
        titles.addView(ui.label(group.name.ifEmpty { "Group" }, 17f, ui.text, true))
        titles.addView(ui.mutedLabel(
            "${group.workflowMode.label} · ${group.members.count { store.account(it.accountId) != null }} members · max ${GroupEngine.MAX_CONCURRENT} at once", 11f))
        bar.addView(titles, ui.lp(0, weight = 1f))
        bar.addView(ui.button("Settings") { show(Screen.GroupSettings(groupId)) }, ui.lp(ui.wrap))
        col.addView(bar)

        val messages = ui.column()
        messages.setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        threadMessages = messages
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

        val composer = ui.input("Message…  @all, @name, or @Muse", multiline = true, minLines = 2)
        threadComposer = composer
        val inputRow = ui.row()
        inputRow.setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(4))
        inputRow.addView(ui.button("@") { mentionPicker(groupId) }, ui.lp(ui.wrap, end = 8))
        inputRow.addView(composer, ui.lp(0, weight = 1f))
        col.addView(inputRow)

        val actions = ui.row()
        actions.setPadding(ui.dp(12), ui.dp(4), ui.dp(12), ui.dp(14))
        threadActions = actions
        col.addView(actions)

        updateThread(groupId, scrollToBottom = true)
        return col
    }

    private fun updateThread(groupId: String, scrollToBottom: Boolean = false) {
        val group = store.group(groupId) ?: return
        val messages = threadMessages ?: return
        messages.removeAllViews()
        if (group.messages.isEmpty()) {
            messages.addView(ui.mutedLabel(
                "No rounds yet. Write a prompt below. No mention sends to everyone; @name picks members, @Muse picks the account with the healthiest quota."))
        }
        for (m in group.messages) {
            messages.addView(messageView(groupId, m))
            messages.addView(ui.spacer(10))
        }
        // Chips: targets used only when the text names nobody (iOS rule).
        threadChips?.let { chips ->
            chips.removeAllViews()
            chips.addView(ui.chip("@Muse auto", chipAuto) {
                chipAuto = !chipAuto; if (chipAuto) chipTargets.clear(); updateThread(groupId)
            }, ui.lp(ui.wrap, end = 6))
            for (member in group.members) {
                val acc = store.account(member.accountId) ?: continue
                chips.addView(ui.chip(acc.name, acc.id in chipTargets) {
                    if (acc.id in chipTargets) chipTargets.remove(acc.id) else chipTargets.add(acc.id)
                    chipAuto = false; updateThread(groupId)
                }, ui.lp(ui.wrap, end = 6))
            }
        }
        threadActions?.let { actions ->
            actions.removeAllViews()
            if (engine.isRunning) {
                actions.addView(ui.button("Cancel round", dangerBtn = true) { engine.cancel() },
                    ui.lp(0, weight = 1f))
            } else {
                actions.addView(ui.button("Send", primary = true) {
                    val text = threadComposer?.text?.toString() ?: ""
                    val refusal = engine.send(groupId, text, chipTargets.toList(), chipAuto)
                    if (refusal != null) alert("Not sent", refusal)
                    else {
                        threadComposer?.setText("")
                        updateThread(groupId, scrollToBottom = true)
                    }
                }, ui.lp(0, weight = 1f))
            }
        }
        if (scrollToBottom || engine.isRunning) {
            threadScroll?.post { threadScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun messageView(groupId: String, m: GroupChatMessage): View {
        val inner = ui.column()
        val r = ui.row()
        if (m.isUser) {
            r.addView(ui.label("Me", 14f, ui.accent, true), ui.lp(0, weight = 1f))
        } else {
            r.addView(ui.avatar(m.senderName, m.colorHex ?: "#2462EA", 30))
            var head = "  " + m.senderName
            m.stageLabel?.let { head += " · $it" }
            if (m.autoRouted) head += " · @Muse"
            r.addView(ui.label(head, 14f, ui.text, true), ui.lp(0, weight = 1f))
            val statusColor = when (m.status) {
                GroupChatStatus.DONE -> ui.muted
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN,
                GroupChatStatus.TIMED_OUT -> ui.danger
                else -> ui.accent
            }
            r.addView(ui.label(m.status.label, 12f, statusColor, true))
        }
        inner.addView(r)
        val progress = engine.progressByMessage[m.id]
        if (m.content.isNotEmpty()) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label(m.content, 14f).apply { setTextIsSelectable(true) })
        } else if (!m.isUser && !m.status.isTerminal) {
            inner.addView(ui.spacer(6))
            inner.addView(ui.mutedLabel(progress ?: when (m.status) {
                GroupChatStatus.QUEUED -> "Queued — starts when a slot frees up."
                else -> "Working…"
            }, 13f))
        }
        m.error?.let {
            inner.addView(ui.spacer(6))
            inner.addView(ui.label(it, 13f, ui.danger))
        }
        val card = ui.cardView(inner)
        card.setOnLongClickListener { messageMenu(groupId, m); true }
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) {
            val wrapCol = ui.column()
            wrapCol.addView(card)
            wrapCol.addView(ui.spacer(6))
            val r2 = ui.row()
            r2.addView(ui.button("Retry") {
                engine.retry(groupId, m.id)?.let { alert("Not retried", it) }
            }, ui.lp(0, weight = 1f, end = 8))
            r2.addView(ui.button("Open account") {
                m.accountId?.let { if (store.account(it) != null) show(Screen.Account(it)) }
            }, ui.lp(0, weight = 1f))
            wrapCol.addView(r2)
            return wrapCol
        }
        return card
    }

    private fun messageMenu(groupId: String, m: GroupChatMessage) {
        val options = mutableListOf("Copy text")
        if (!m.isUser && store.account(m.accountId) != null) options.add("Continue in account")
        if (!m.isUser && m.status in listOf(
                GroupChatStatus.FAILED, GroupChatStatus.NEEDS_LOGIN, GroupChatStatus.TIMED_OUT)
        ) options.add("Retry")
        AlertDialog.Builder(this).setTitle(m.senderName.ifEmpty { "Message" })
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
            }.show()
    }

    private fun mentionPicker(groupId: String) {
        val group = store.group(groupId) ?: return
        val options = mutableListOf("@all — everyone", "@Muse — healthiest quota")
        val tokens = mutableListOf("@all ", "@Muse ")
        for (member in group.members) {
            val acc = store.account(member.accountId) ?: continue
            options.add("@" + acc.name); tokens.add("@" + acc.name + " ")
        }
        AlertDialog.Builder(this).setTitle("Mention")
            .setItems(options.toTypedArray()) { _, which ->
                val composer = threadComposer ?: return@setItems
                val at = composer.selectionStart.coerceAtLeast(0)
                composer.text.insert(at, tokens[which])
                composer.requestFocus()
            }.show()
    }

    // ---- Group settings: members, roles, context, skills, mode ----

    private fun groupSettingsScreen(groupId: String?): View {
        val existing = groupId?.let { store.group(it) }
        val group = existing ?: GroupChatGroup()
        val col = ui.column()
        col.addView(header(if (existing == null) "New group" else "Group settings") {
            if (existing != null) show(Screen.Thread(group.id)) else show(Screen.Groups)
        })
        col.addView(ui.spacer(14))
        val nameInput = ui.input("Group name", group.name)
        col.addView(nameInput)
        col.addView(ui.spacer(18))
        col.addView(ui.label("Workflow", 16f, ui.text, true))
        col.addView(ui.spacer(6))
        col.addView(ui.mutedLabel("Parallel: everyone answers the same prompt. Review: draft, cross-review, final synthesis. A2A relay: members can hand off to each other by @mention."))
        col.addView(ui.spacer(8))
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
        col.addView(modeRow)
        col.addView(ui.spacer(10))
        var hops = group.maxRelayHops
        val hopRow = ui.row()
        fun drawHops() {
            hopRow.removeAllViews()
            hopRow.addView(ui.mutedLabel("A2A hops:  "), ui.lp(ui.wrap))
            for (h in 1..3) {
                hopRow.addView(ui.chip(h.toString(), hops == h) { hops = h; drawHops() },
                    ui.lp(ui.wrap, end = 6))
            }
        }
        drawHops()
        col.addView(hopRow)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Members", 16f, ui.text, true))
        col.addView(ui.mutedLabel("No upper limit — but every member is a full desktop muse.ai, run in waves of ${GroupEngine.MAX_CONCURRENT}, and every account spends its own quota. Two to five is the sweet spot on a phone.", 12f))
        col.addView(ui.spacer(8))
        val memberBoxes = mutableListOf<Triple<MuseAccount, android.widget.CheckBox, EditText>>()
        for (acc in store.accounts) {
            val member = group.members.firstOrNull { it.accountId == acc.id }
            val box = ui.check(acc.name, member != null)
            val role = ui.input("Role (optional, e.g. skeptical reviewer)", member?.role ?: "")
            col.addView(box)
            col.addView(role)
            col.addView(ui.spacer(8))
            memberBoxes.add(Triple(acc, box, role))
        }

        col.addView(ui.spacer(10))
        col.addView(ui.label("Shared context", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Sent with a member's first turn (and again when it changes). Up to 8000 characters.", 12f))
        col.addView(ui.spacer(8))
        val contextInput = ui.input("What this group should know…", group.sharedContext,
            multiline = true, minLines = 4)
        col.addView(contextInput)

        col.addView(ui.spacer(18))
        col.addView(ui.label("Skills (this group)", 16f, ui.text, true))
        col.addView(ui.mutedLabel("Manual snippets shared with the group, like iOS — there is no skill library on the phone yet.", 12f))
        col.addView(ui.spacer(8))
        val skillsCol = ui.column()
        col.addView(skillsCol)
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
            if (group.skills.isEmpty()) skillsCol.addView(ui.mutedLabel("No skills yet."))
        }
        drawSkills()
        col.addView(ui.spacer(6))
        col.addView(ui.button("+ Add skill") {
            val skill = GroupSharedSkill()
            editSkill(skill) {
                if (skill.name.isNotEmpty() || skill.content.isNotEmpty()) group.skills.add(skill)
                drawSkills()
            }
        })

        col.addView(ui.spacer(22))
        col.addView(ui.button(if (existing == null) "Create group" else "Save", primary = true) {
            val members = memberBoxes.filter { it.second.isChecked }.map {
                GroupChatMember(it.first.id, it.third.text.toString().trim().ifEmpty { null })
            }
            if (members.isEmpty()) { toast("Pick at least one member."); return@button }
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
        AlertDialog.Builder(this).setTitle("Skill").setView(scroll)
            .setNegativeButton("Cancel") { _, _ -> done() }
            .setPositiveButton("Save") { _, _ ->
                skill.name = name.text.toString().trim()
                skill.description = desc.text.toString().trim()
                skill.content = content.text.toString()
                done()
            }.show()
    }
}
