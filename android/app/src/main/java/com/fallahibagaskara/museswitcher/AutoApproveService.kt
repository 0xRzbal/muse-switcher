package com.fallahibagaskara.museswitcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray

/**
 * Foreground service that keeps auto-approve alive while the user is
 * away from the phone. It owns up to [MAX_ACCOUNTS] hidden WebViews
 * (one per auto-approve account, bound to that account's profile,
 * laid out at phone size so approval buttons have real geometry),
 * loads the muse.ai root page — the global shell whose Approvals
 * panel surfaces pending cards from every chat, not just the last
 * chat the user happened to open — and lets the watcher script
 * (Filtered or Full, per account; "Always allow" never clicked) open
 * that panel itself and click one-time Allow buttons. When more
 * than [MAX_ACCOUNTS] accounts are ON, the watched batch rotates
 * every 60 seconds.
 *
 * Accounts with an active proxy are skipped: Android's proxy is
 * app-wide and this service must never fetch an account's page
 * direct, bypassing its proxy with its cookies attached.
 */
class AutoApproveService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val views = linkedMapOf<String, WebView>()
    private lateinit var store: AppStore
    private var ticking = false
    private var rotation = 0
    private var tickCount = 0
    private var wakeLock: PowerManager.WakeLock? = null

    // Without a partial wake lock the CPU sleeps when the screen is
    // off: the 5s tick handler and the hidden pages' JS timers freeze,
    // so approvals only get clicked after the user opens the app and
    // wakes the process. Held only while background mode is watching.
    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "museswitcher:auto-approve"
            ).apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { CrashLog.write(this, "wakeLock acquire", e) }
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (ignored: Exception) { }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.fallahibagaskara.museswitcher.AA_START"
        const val ACTION_STOP = "com.fallahibagaskara.museswitcher.AA_STOP"
        const val MAX_ACCOUNTS = 3
        private const val CHANNEL_ID = "auto_approve"
        private const val NOTIF_ID = 4711
        private const val PREFS = "auto_approve_bg"
        private const val KEY_ENABLED = "enabled"

        @Volatile var running: Boolean = false
            private set

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, false)

        fun lastUrlKey(accountId: String) = "last_url_$accountId"

        fun saveLastUrl(context: Context, accountId: String, url: String?) {
            if (url.isNullOrEmpty() || !url.startsWith("https://")) return
            val host = try { android.net.Uri.parse(url).host ?: "" } catch (e: Exception) { "" }
            if (host != "muse.ai" && !host.endsWith(".muse.ai")) return
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(lastUrlKey(accountId), url).apply()
        }

        fun start(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, true).apply()
            val intent = Intent(context, AutoApproveService::class.java)
                .setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun stop(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
            val intent = Intent(context, AutoApproveService::class.java)
                .setAction(ACTION_STOP)
            try { context.startService(intent) } catch (e: Exception) {
                context.stopService(Intent(context, AutoApproveService::class.java))
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Channel only: the store parse waits until after
        // startForeground (the 5s FGS deadline starts ticking at
        // startForegroundService, before onCreate even runs).
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(
                CHANNEL_ID, "Auto-approve", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Keeps auto-approve running in the background" })
        }
    }

    private fun ensureStore(): Boolean {
        if (::store.isInitialized) return true
        return try {
            // Light parse: the service needs accounts only. The full
            // parse (groups history etc.) on the main thread is what
            // blew the foreground deadline on the user's phone.
            store = AppStore(this, accountsOnly = true)
            true
        } catch (e: Exception) {
            CrashLog.write(this, "service store init", e)
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            return onStartCommandInner(intent, flags, startId)
        } catch (e: Exception) {
            CrashLog.write(this, "service onStartCommand", e)
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (ignored: Exception) { }
            stopSelf()
            return START_NOT_STICKY
        }
    }

    private fun onStartCommandInner(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        // Foreground first: the system kills the app if startForeground
        // does not land within ~5s of startForegroundService.
        try {
            startForegroundCompat(notification(emptyList()))
        } catch (e: Exception) {
            CrashLog.write(this, "service early startForeground", e)
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!ensureStore()) {
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (ignored: Exception) { }
            stopSelf()
            return START_NOT_STICKY
        }
        val accounts = watchedAccounts()
        if (accounts.isEmpty()) {
            // Nothing to watch: never linger as a foreground service.
            getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, false).apply()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (ignored: Exception) { }
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        acquireWakeLock()
        try { syncViews(accounts) } catch (e: Exception) {
            CrashLog.write(this, "service syncViews", e)
        }
        startTicking()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiped from recents: the whole point is to keep watching.
        if (isEnabled(this) && ensureStore() && watchedAccounts().isNotEmpty()) {
            try { start(this) } catch (e: Exception) { /* system refused; stay stopped */ }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        releaseWakeLock()
        handler.removeCallbacksAndMessages(null)
        views.values.forEach { v ->
            try { v.stopLoading(); v.destroy() } catch (e: Exception) { }
        }
        views.clear()
        super.onDestroy()
    }

    private fun shutdown() {
        running = false
        releaseWakeLock()
        handler.removeCallbacksAndMessages(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun eligibleAccounts(): List<MuseAccount> =
        store.accounts.filter { it.autoApprove && it.proxy?.isActive != true }

    /** The batch watched right now: max [MAX_ACCOUNTS], rotating. */
    private fun watchedAccounts(): List<MuseAccount> {
        val all = eligibleAccounts()
        if (all.size <= MAX_ACCOUNTS) return all
        val start = (rotation * MAX_ACCOUNTS) % all.size
        return (0 until MAX_ACCOUNTS).map { all[(start + it) % all.size] }
    }

    private fun syncViews(accounts: List<MuseAccount>) {
        val wanted = accounts.map { it.id }.toSet()
        val gone = views.keys.filter { it !in wanted }
        for (id in gone) {
            views.remove(id)?.let { v ->
                try { v.stopLoading(); v.destroy() } catch (e: Exception) { }
            }
        }
        for (acc in accounts) {
            if (views.containsKey(acc.id)) continue
            try { views[acc.id] = makeView(acc) } catch (e: Exception) {
                CrashLog.write(this@AutoApproveService, "service makeView", e)
            }
        }
        // Refresh notification text with current account names.
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, notification(accounts.map { it.name }))
    }

    @Suppress("SetJavaScriptEnabled")
    private fun makeView(account: MuseAccount): WebView {
        val view = WebView(applicationContext)
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.setProfile(view, account.id)
            }
        } catch (e: Exception) {
            CrashLog.write(this, "service setProfile", e)
        }
        val s = view.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.userAgentString = WebViewManager.DESKTOP_UA
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        try {
            val profile = ProfileStore.getInstance().getOrCreateProfile(account.id)
            profile.cookieManager.setAcceptCookie(true)
            profile.cookieManager.setAcceptThirdPartyCookies(view, true)
        } catch (e: Exception) { }
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(
                    view, Scripts(this).autoApprove(true, account.autoApproveFull),
                    setOf("https://muse.ai", "https://*.muse.ai")
                )
            }
        } catch (e: Exception) {
            CrashLog.write(this, "service doc-start script", e)
        }
        view.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(
                v: WebView?, detail: android.webkit.RenderProcessGoneDetail?
            ): Boolean {
                // A dead renderer (OOM etc.) must not take the app
                // down: drop the view, the tick rebuilds it.
                CrashLog.write(this@AutoApproveService, "service renderer gone",
                    RuntimeException("didCrash=" + (detail?.didCrash() ?: false)))
                views.remove(account.id)
                try { v?.destroy() } catch (e: Exception) { }
                return true
            }

            override fun onPageFinished(v: WebView?, url: String?) {
                // Fallback injection + flag re-apply, same as foreground.
                try {
                    val full = store.account(account.id)?.autoApproveFull ?: false
                    v?.evaluateJavascript(
                        Scripts(this@AutoApproveService).autoApprove(true, full), null)
                } catch (e: Exception) {
                    CrashLog.write(this@AutoApproveService, "service onPageFinished", e)
                }
            }
        }
        // Real geometry, never attached: the watcher's visibility and
        // size checks need a laid-out page, not a 0x0 view.
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(720, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(1280, android.view.View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, 720, 1280)
        // Root, not the last-open chat: pending approvals from other
        // chats/agents only surface in the global Approvals panel,
        // which the hidden watcher opens itself. Loading a single
        // chat page was why cards outside that chat never appeared.
        view.loadUrl(WebViewManager.MUSE_URL)
        return view
    }

    private fun startTicking() {
        if (ticking) return
        ticking = true
        val tick = object : Runnable {
            override fun run() {
                try { tick() } catch (e: Exception) {
                    CrashLog.write(this@AutoApproveService, "service tick", e)
                }
                if (running) handler.postDelayed(this, 5000) else ticking = false
            }

            private fun tick() {
                if (!running) { ticking = false; return }
                // Accounts/settings may have changed while backgrounded.
                store.reloadAccounts()
                tickCount++
                if (tickCount % 12 == 0) rotation++ // rotate batch / 60s
                val accounts = watchedAccounts()
                if (accounts.isEmpty()) { shutdown(); ticking = false; return }
                syncViews(accounts)
                for ((id, view) in views) {
                    try {
                        view.onResume()
                        view.resumeTimers()
                        val full = store.account(id)?.autoApproveFull ?: false
                        view.evaluateJavascript(
                            "window.__museAutoApprove = true;" +
                            "window.__museAutoApproveFull = $full;" +
                            "window.__museAutoApproveHidden = true;" +
                            "if (typeof window.__museScanAutoApprove === 'function')" +
                            " window.__museScanAutoApprove();", null)
                        drainLog(id, view)
                    } catch (e: Exception) { }
                }
            }
        }
        handler.postDelayed(tick, 5000)
    }

    private fun drainLog(accountId: String, view: WebView) {
        val account = store.account(accountId) ?: return
        view.evaluateJavascript(
            "JSON.stringify((typeof window.__museAutoApproveDrainLog === 'function')" +
            " ? window.__museAutoApproveDrainLog() : [])"
        ) { raw ->
            try {
                val text = org.json.JSONTokener(raw ?: "[]").nextValue() as? String ?: return@evaluateJavascript
                val arr = JSONArray(text)
                if (arr.length() == 0) return@evaluateJavascript
                val entries = mutableListOf<AutoApproveLogEntry>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    entries.add(AutoApproveLogEntry(
                        accountId = accountId,
                        accountName = account.name,
                        at = item.optLong("at", System.currentTimeMillis()),
                        label = item.optString("label", "Allow").take(32)
                    ))
                }
                if (entries.isNotEmpty()) store.appendAutoApproveLog(entries)
            } catch (e: Exception) { }
        }
    }

    private fun notification(names: List<String>): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AutoApproveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (names.isEmpty()) "Watching for approvals"
            else "Watching: " + names.joinToString(", ")
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setContentTitle("Muse Switcher — auto-approve active")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_aa_notification)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(
                null, "Stop", stopIntent).build())
            .build()
    }

    private fun startForegroundCompat(notif: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID, notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }
}
