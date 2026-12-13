package com.fallahibagaskara.museswitcher

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** One newer GitHub release, as shown on the dashboard banner. */
data class UpdateInfo(
    /** Normalised version without the leading v, e.g. "1.7.7". */
    val version: String,
    /** Release tag as published, e.g. "v1.7.7". */
    val tag: String,
    /** Direct .apk asset URL, or null when the release has no usable .apk. */
    val apkUrl: String?,
    /** Sanitised .apk file name for the Downloads folder. */
    val apkName: String?,
    /** Release page, the fallback for every failure path. */
    val releaseUrl: String
)

/**
 * Android update check against the public GitHub Releases API.
 *
 * Privacy / routing, deliberately:
 *  - No token, no account cookies, no Authorization header: this is a
 *    public endpoint and the request carries nothing but a User-Agent.
 *  - It must NOT travel through an account's dedicated proxy. The
 *    account proxy is applied only through androidx.webkit's
 *    ProxyController (WebViewManager.prepareProxyFor), which overrides
 *    WebView traffic only; it does not affect a plain
 *    HttpURLConnection or the system DownloadManager, and nothing in
 *    this app installs a JVM-wide proxy. So opening the connection
 *    with no proxy argument here is a direct connection, exactly like
 *    the update download in MainActivity. (The temporary
 *    Authenticator in WebViewManager.openProxiedConnection exists only
 *    while a proxied connection is being opened and only answers that
 *    proxy's challenge; this request sends no credentials at all.)
 *  - At most one network check per day: the attempt time is cached in
 *    SharedPreferences and stamped even when the check fails, so a
 *    dead network cannot turn every app open into a retry. Failure is
 *    silent — no banner, no toast; the previously cached result (if
 *    any) simply stays as it was.
 *  - A found update is cached too, so the banner can be drawn on
 *    later opens the same day without another network check. A
 *    dismissed version is remembered and never shown again by the
 *    automatic check; the next version is a different string, so it
 *    shows normally.
 *  - The dashboard's manual "Check for updates" button ([checkNow])
 *    skips the once-a-day throttle and reports its result to the
 *    user instead of staying silent. It uses the exact same public
 *    endpoint and direct connection, and a manual check that finds
 *    the dismissed version still returns it so the banner can be
 *    shown for that explicit tap; the dismissal itself is kept, so
 *    later automatic checks go on hiding that version.
 */
object UpdateCheck {
    const val TAG = "MuseSwitcherUpdate"
    const val APK_MIME = "application/vnd.android.package-archive"

    // rzbal fork: updates come from our own fork releases only.
    private const val API_URL =
        "https://api.github.com/repos/0xRzbal/muse-switcher/releases/latest"
    private const val RELEASES_URL =
        "https://github.com/0xRzbal/muse-switcher/releases/latest"
    private const val RELEASE_URL_PREFIX =
        "https://github.com/0xRzbal/muse-switcher/releases/"
    private const val APK_URL_PREFIX =
        "https://github.com/0xRzbal/muse-switcher/releases/download/"

    private const val PREFS = "update_check"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val KEY_CACHED_VERSION = "cached_version"
    private const val KEY_CACHED_APK_URL = "cached_apk_url"
    private const val KEY_CACHED_APK_NAME = "cached_apk_name"
    private const val KEY_CACHED_RELEASE_URL = "cached_release_url"
    private const val KEY_DISMISSED_VERSION = "dismissed_version"
    private const val KEY_PENDING_DOWNLOAD_ID = "pending_download_id"
    private const val KEY_PENDING_DOWNLOAD_VERSION = "pending_download_version"

    private const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_BODY_BYTES = 512 * 1024

    private val lock = Any()
    @Volatile private var checking = false

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Installed versionName from PackageManager, e.g. "1.7.6". */
    fun installedVersion(context: Context): String? = try {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            // Deprecated on newer SDKs, still the only form on API 26-32.
            context.packageManager.getPackageInfo(context.packageName, 0)
        }
        info.versionName?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        null
    }

    /**
     * Strict version parse: optional leading v, then dot-separated
     * numbers only ("v1.7.10"). Anything else — "release-1",
     * "v1.7.7-beta", "1..2", "" — is unrecognised and ignored, so a
     * weirdly named tag can never produce a banner.
     */
    fun parseVersion(raw: String?): List<Long>? {
        val text = raw?.trim() ?: return null
        val match = Regex("^v?(\\d+(?:\\.\\d+)*)$", RegexOption.IGNORE_CASE)
            .matchEntire(text) ?: return null
        val parts = match.groupValues[1].split(".")
        if (parts.size > 6) return null
        val numbers = ArrayList<Long>(parts.size)
        for (part in parts) {
            if (part.length > 9) return null
            numbers.add(part.toLongOrNull() ?: return null)
        }
        return numbers
    }

    /** Numeric component-wise compare; missing components count as 0. */
    fun compareVersions(a: List<Long>, b: List<Long>): Int {
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val x = a.getOrElse(i) { 0L }
            val y = b.getOrElse(i) { 0L }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /** True only when [candidate] parses and is strictly newer. */
    fun isNewer(candidate: String?, current: String?): Boolean {
        val a = parseVersion(candidate) ?: return false
        val b = parseVersion(current) ?: return false
        return compareVersions(a, b) > 0
    }

    /**
     * Picks the Android asset: name ending in .apk (so .ipa, .exe and
     * .apk.sha256 never qualify) with a download URL under this repo's
     * releases. Prefers a name containing MuseSwitcher / muse-switcher
     * and the version; ties keep the first asset. Returns name to URL.
     */
    fun pickApkAsset(assets: JSONArray?, version: String): Pair<String, String>? {
        if (assets == null) return null
        var best: Pair<String, String>? = null
        var bestScore = -1
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            val url = asset.optString("browser_download_url", "")
            val lower = name.lowercase(Locale.ROOT)
            if (!lower.endsWith(".apk")) continue
            if (!url.startsWith(APK_URL_PREFIX)) continue
            var score = 0
            if (lower.contains("museswitcher") || lower.contains("muse-switcher")) score += 2
            if (name.contains(version)) score += 1
            if (score > bestScore) {
                bestScore = score
                best = name to url
            }
        }
        return best
    }

    /** Safe Downloads file name for an asset name from the API. */
    fun sanitizeApkName(name: String?, version: String): String {
        val base = (name ?: "").substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (base.length > 4 && base.lowercase(Locale.ROOT).endsWith(".apk")) {
            base
        } else {
            "MuseSwitcher-$version.apk"
        }
    }

    private fun validReleaseUrl(url: String?): String =
        if (url != null && url.startsWith(RELEASE_URL_PREFIX)) url else RELEASES_URL

    /**
     * The cached update to show right now, or null: nothing cached,
     * no longer newer than the installed version (e.g. the update was
     * installed), or this exact version was dismissed with Later.
     */
    fun cachedInfo(context: Context): UpdateInfo? {
        val current = installedVersion(context) ?: return null
        val p = prefs(context)
        val version = p.getString(KEY_CACHED_VERSION, null) ?: return null
        if (!isNewer(version, current)) {
            clearCached(context)
            return null
        }
        if (version == p.getString(KEY_DISMISSED_VERSION, null)) return null
        val apkUrl = p.getString(KEY_CACHED_APK_URL, null)
            ?.takeIf { it.startsWith(APK_URL_PREFIX) }
        return UpdateInfo(
            version = version,
            tag = "v$version",
            apkUrl = apkUrl,
            apkName = if (apkUrl == null) null else sanitizeApkName(
                p.getString(KEY_CACHED_APK_NAME, null), version),
            releaseUrl = validReleaseUrl(p.getString(KEY_CACHED_RELEASE_URL, null))
        )
    }

    private fun clearCached(context: Context) {
        prefs(context).edit()
            .remove(KEY_CACHED_VERSION)
            .remove(KEY_CACHED_APK_URL)
            .remove(KEY_CACHED_APK_NAME)
            .remove(KEY_CACHED_RELEASE_URL)
            .apply()
    }

    private fun storeCached(context: Context, info: UpdateInfo?) {
        if (info == null) {
            clearCached(context)
            return
        }
        val edit = prefs(context).edit()
            .putString(KEY_CACHED_VERSION, info.version)
            .putString(KEY_CACHED_RELEASE_URL, info.releaseUrl)
        if (info.apkUrl == null) {
            edit.remove(KEY_CACHED_APK_URL).remove(KEY_CACHED_APK_NAME)
        } else {
            edit.putString(KEY_CACHED_APK_URL, info.apkUrl)
                .putString(KEY_CACHED_APK_NAME, info.apkName)
        }
        edit.apply()
    }

    /** Later: never show this version again; the next one still shows. */
    fun dismiss(context: Context, version: String) {
        prefs(context).edit().putString(KEY_DISMISSED_VERSION, version).apply()
    }

    // ---- Pending update download (survives process death) ----
    // The download id is kept so that if the app is closed or killed
    // while DownloadManager works, the next launch can still offer
    // the installer instead of downloading the same .apk again.

    fun setPendingDownload(context: Context, id: Long, version: String) {
        prefs(context).edit()
            .putLong(KEY_PENDING_DOWNLOAD_ID, id)
            .putString(KEY_PENDING_DOWNLOAD_VERSION, version)
            .apply()
    }

    fun pendingDownloadId(context: Context): Long =
        prefs(context).getLong(KEY_PENDING_DOWNLOAD_ID, -1L)

    fun pendingDownloadVersion(context: Context): String? =
        prefs(context).getString(KEY_PENDING_DOWNLOAD_VERSION, null)

    fun clearPendingDownload(context: Context) {
        prefs(context).edit()
            .remove(KEY_PENDING_DOWNLOAD_ID)
            .remove(KEY_PENDING_DOWNLOAD_VERSION)
            .apply()
    }

    /**
     * Atomically forgets the pending download if it is [id]; true for
     * the one caller that claimed it. The completion receiver and the
     * on-resume recovery can both notice a finished download — only
     * the claim winner may open the installer.
     */
    fun claimPendingDownload(context: Context, id: Long): Boolean =
        synchronized(lock) {
            if (pendingDownloadId(context) != id) {
                false
            } else {
                clearPendingDownload(context)
                true
            }
        }

    /**
     * Runs the network check if a day has passed since the last
     * attempt; otherwise returns immediately. Returns true when a
     * check actually ran. Read the result back with [cachedInfo].
     * Never throws for network/parse problems: failure is silent and
     * leaves any previously cached update untouched.
     */
    suspend fun checkIfDue(context: Context): Boolean {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (checking) return false
            val last = p.getLong(KEY_LAST_CHECK, 0L)
            // A last-check in the future (clock moved back) is not
            // "within a day": fall through and check.
            if (last > 0L && now - last in 0L until CHECK_INTERVAL_MS) return false
            checking = true
        }
        try {
            val current = installedVersion(context)
            if (current == null || parseVersion(current) == null) {
                Log.d(TAG, "decision=update-check skipped reason=no-version")
                return true
            }
            try {
                val info = withContext(Dispatchers.IO) { fetchLatest(current) }
                storeCached(context, info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Silent by design. Exception class only: no URL, no
                // response body, nothing account-related in the log.
                Log.d(TAG, "decision=update-check failed type=${e.javaClass.simpleName}")
            }
            return true
        } finally {
            // Stamp the attempt, success or failure: at most one
            // network check per day, even on a dead network.
            p.edit().putLong(KEY_LAST_CHECK, now).apply()
            synchronized(lock) { checking = false }
        }
    }

    /** Outcome of a manual [checkNow], for the dashboard row. */
    sealed class ManualResult {
        /** A strictly newer release exists; show the banner, even
         *  when this version was dismissed with Later before. */
        data class UpdateAvailable(val info: UpdateInfo) : ManualResult()
        /** The latest release is not newer than the installed one. */
        object UpToDate : ManualResult()
        /** Network/HTTP/parse failure, or no readable installed
         *  version. Cache and throttle are left untouched. */
        object Failed : ManualResult()
        /** Another check (automatic or manual) is already running. */
        object Busy : ManualResult()
    }

    /**
     * Manual check from the dashboard button: runs now, ignoring
     * the once-a-day throttle, and reports the outcome instead of
     * failing silently. On success the cached banner state and the
     * throttle stamp are refreshed exactly like an automatic check
     * (a not-newer result clears any cached update). On failure
     * neither is touched, so a previously cached banner survives
     * and the next automatic check is not pushed a day out by a
     * manual tap on a dead network. The dismissed version is NOT
     * cleared: [ManualResult.UpdateAvailable] carries it back for
     * this tap, while [cachedInfo] keeps hiding it afterwards.
     * Never throws for network/parse problems.
     */
    suspend fun checkNow(context: Context): ManualResult {
        synchronized(lock) {
            if (checking) return ManualResult.Busy
            checking = true
        }
        try {
            val current = installedVersion(context)
            if (current == null || parseVersion(current) == null) {
                Log.d(TAG, "decision=update-check manual skipped reason=no-version")
                return ManualResult.Failed
            }
            val info = try {
                withContext(Dispatchers.IO) { fetchLatest(current) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "decision=update-check manual failed " +
                    "type=${e.javaClass.simpleName}")
                return ManualResult.Failed
            }
            storeCached(context, info)
            prefs(context).edit()
                .putLong(KEY_LAST_CHECK, System.currentTimeMillis())
                .apply()
            return if (info != null) {
                ManualResult.UpdateAvailable(info)
            } else {
                ManualResult.UpToDate
            }
        } finally {
            synchronized(lock) { checking = false }
        }
    }

    /**
     * Fetches /releases/latest and returns the update to show, or
     * null when the latest release is not newer (including an
     * unrecognised tag). Throws on network/HTTP/parse failure so the
     * caller can keep the old cache instead of clearing it.
     */
    private fun fetchLatest(current: String): UpdateInfo? {
        var connection: HttpURLConnection? = null
        try {
            // Plain openConnection with no proxy argument: direct.
            // ProxyController overrides WebView traffic only (see the
            // class comment), so no account proxy is used here.
            connection = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "MuseSwitcher-Android")
                // No Authorization, no cookies: public endpoint.
            }
            val code = connection.responseCode
            if (code != 200) throw IllegalStateException("http $code")
            val body = connection.inputStream.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_BODY_BYTES) {
                        throw IllegalStateException("response too large")
                    }
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
            val json = JSONObject(body)
            // /releases/latest already excludes drafts and
            // prereleases; refuse them anyway if that ever changes.
            if (json.optBoolean("draft", false) ||
                json.optBoolean("prerelease", false)
            ) {
                Log.d(TAG, "decision=update-check tag=draft-or-prerelease newer=false")
                return null
            }
            val tag = json.optString("tag_name", "")
            val parts = parseVersion(tag)
            if (parts == null) {
                // Do not log the raw tag: it is unrecognised input.
                Log.d(TAG, "decision=update-check tag=unrecognised newer=false")
                return null
            }
            val version = parts.joinToString(".")
            val newer = isNewer(version, current)
            // Verification log: tag, installed version, verdict only.
            // With 1.7.6 installed and v1.7.5 latest this reads
            // newer=false and no banner is shown.
            Log.d(TAG, "decision=update-check tag=v$version current=v$current newer=$newer")
            if (!newer) return null
            val asset = pickApkAsset(json.optJSONArray("assets"), version)
            return UpdateInfo(
                version = version,
                tag = "v$version",
                apkUrl = asset?.second,
                apkName = asset?.let { sanitizeApkName(it.first, version) },
                releaseUrl = validReleaseUrl(json.optString("html_url", ""))
            )
        } finally {
            connection?.disconnect()
        }
    }
}
