package com.fallahibagaskara.museswitcher

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Cookie parsing / Set-Cookie building / backup format. Pure logic, ported
 * from iOS CookieSync.swift (itself the Mac app's logic), plus the Android
 * halves iOS did not need: building a full Set-Cookie string for
 * CookieManager.setCookie and parsing one back out of
 * CookieManagerCompat.getCookieInfo.
 */
object CookieLogic {

    fun isAuthCookieName(name: String): Boolean {
        val lower = name.trim().lowercase()
        val authKw = listOf("session", "sess", "token", "auth", "jwt", "refresh",
            "oauth", "oidc", "sso", "login", "credential", "bearer")
        if (authKw.any { lower.contains(it) }) return true
        return lower in listOf("sid", "c_user", "xs") ||
            lower.endsWith(".sid") || lower.endsWith("_sid") || lower.endsWith("-sid") ||
            lower.startsWith("__secure-") || lower.startsWith("__host-")
    }

    // ---- Pasted cookie text: JSON array / Netscape / raw header ----

    fun parseCookieInput(text: String): List<StoredCookie> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()
        if (trimmed.startsWith("[")) {
            val c = parseJsonCookies(trimmed)
            if (c.isNotEmpty()) return c
        }
        if (trimmed.contains("\t")) {
            val c = parseNetscapeCookies(trimmed)
            if (c.isNotEmpty()) return c
        }
        return parseRawHeaderCookies(trimmed)
    }

    fun parseJsonCookies(text: String): List<StoredCookie> = try {
        val a = JSONArray(text)
        val out = mutableListOf<StoredCookie>()
        for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
            StoredCookie.fromJson(o)?.let { out.add(it) }
        }
        out
    } catch (e: Exception) { emptyList() }

    fun parseNetscapeCookies(text: String): List<StoredCookie> {
        val cookies = mutableListOf<StoredCookie>()
        for (raw in text.lines()) {
            var line = raw.trim()
            // Netscape files mark HttpOnly cookies with a "#HttpOnly_" prefix;
            // treating those lines as comments would throw away exactly the
            // login cookies (iOS comment, kept because it matters).
            var httpOnly = false
            if (line.startsWith("#HttpOnly_")) {
                httpOnly = true
                line = line.removePrefix("#HttpOnly_")
            }
            if (line.isEmpty() || line.startsWith("#")) continue
            val fields = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (fields.size < 7) continue
            // Expiration 0 means "session cookie", not 1 January 1970.
            val rawExpires = fields[4].toDoubleOrNull()
            val expires = if (rawExpires != null && rawExpires > 0) rawExpires else null
            cookies.add(StoredCookie(
                name = fields[5], value = fields[6], domain = fields[0], path = fields[2],
                expirationDate = expires,
                secure = fields[3].uppercase() == "TRUE",
                httpOnly = httpOnly,
                sameSite = null,
                hostOnly = fields[1].uppercase() != "TRUE",
                session = expires == null
            ))
        }
        return cookies
    }

    fun parseRawHeaderCookies(text: String): List<StoredCookie> {
        val cookies = mutableListOf<StoredCookie>()
        for (part in text.split(";")) {
            val pair = part.trim()
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).trim()
            val value = pair.substring(eq + 1).trim()
            if (name.isEmpty()) continue
            cookies.add(StoredCookie(name = name, value = value, domain = ".muse.ai", path = "/"))
        }
        return cookies
    }

    // ---- Set-Cookie building (import into a profile) ----

    fun isExpired(c: StoredCookie, nowSeconds: Double = System.currentTimeMillis() / 1000.0): Boolean =
        c.session != true && c.expirationDate != null && c.expirationDate!! <= nowSeconds

    private fun clean(s: String): String = s.replace("\r", "").replace("\n", "")

    private fun gmtFormat(): SimpleDateFormat =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).also {
            it.timeZone = TimeZone.getTimeZone("GMT")
        }

    /**
     * The (url, Set-Cookie string) pair for CookieManager.setCookie.
     * Chromium rules honoured here, because it rejects or silently drops
     * cookies that break them:
     *  - __Host- : Secure, Path=/, and NO Domain attribute at all.
     *  - __Secure- : Secure.
     *  - Secure cookies are set against an https URL.
     *  - host-only cookies carry no Domain attribute (the URL host binds them).
     *  - SameSite=None requires Secure.
     * Expired cookies are filtered by the caller and reported, since
     * Chromium would ignore them without a word.
     */
    fun setCookiePair(c: StoredCookie): Pair<String, String> {
        val isHost = c.name.startsWith("__Host-")
        val sameSite = c.sameSite?.trim()?.lowercase()
        val secure = c.secure || isHost || c.name.startsWith("__Secure-") || sameSite == "none"
        val path = if (isHost) "/" else c.path.ifEmpty { "/" }
        val host = c.domain.trimStart('.').ifEmpty { "muse.ai" }
        val sb = StringBuilder()
        sb.append(clean(c.name)).append('=').append(clean(c.value))
        if (!isHost && c.hostOnly != true) {
            sb.append("; Domain=").append(clean(c.domain.ifEmpty { ".muse.ai" }))
        }
        sb.append("; Path=").append(clean(path))
        if (c.session != true && c.expirationDate != null) {
            sb.append("; Expires=").append(gmtFormat().format(Date((c.expirationDate!! * 1000).toLong())))
        }
        if (secure) sb.append("; Secure")
        if (c.httpOnly) sb.append("; HttpOnly")
        when (sameSite) {
            "lax" -> sb.append("; SameSite=Lax")
            "strict" -> sb.append("; SameSite=Strict")
            "none", "no_restriction" -> sb.append("; SameSite=None")
            else -> { /* unspecified: let Chromium default, like the Mac app */ }
        }
        // muse.ai is https-only, and plain cookies set fine against an
        // https URL too — one scheme, no cleartext anywhere.
        return Pair("https://$host$path", sb.toString())
    }

    // ---- Set-Cookie parsing (export out of a profile) ----

    /**
     * Parses one getCookieInfo entry back to a [StoredCookie].
     * Honest limit: when Chromium omits the Domain attribute we cannot
     * always tell a host-only cookie from a domain cookie whose domain
     * equals the host, so absence of Domain is recorded as host-only for
     * the queried host. That is the safe direction for muse.ai (one
     * host), but an export is not claimed bit-exact.
     */
    fun parseSetCookie(header: String, requestHost: String, nowSeconds: Double = System.currentTimeMillis() / 1000.0): StoredCookie? {
        val parts = header.split(";").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val eq = parts[0].indexOf('=')
        if (eq <= 0) return null
        val name = parts[0].substring(0, eq).trim()
        val value = parts[0].substring(eq + 1).trim()
        if (name.isEmpty()) return null
        var domain: String? = null
        var path = "/"
        var expires: Double? = null
        var secure = false
        var httpOnly = false
        var sameSite: String? = null
        for (attr in parts.drop(1)) {
            val aeq = attr.indexOf('=')
            val key = (if (aeq >= 0) attr.substring(0, aeq) else attr).trim().lowercase()
            val v = if (aeq >= 0) attr.substring(aeq + 1).trim() else ""
            when (key) {
                "domain" -> domain = v.ifEmpty { null }
                "path" -> path = v.ifEmpty { "/" }
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "samesite" -> sameSite = v.lowercase().ifEmpty { null }
                "max-age" -> v.toLongOrNull()?.let { expires = nowSeconds + it }
                "expires" -> if (expires == null) expires = parseCookieDate(v)
            }
        }
        return StoredCookie(
            name = name, value = value,
            domain = domain ?: requestHost,
            path = path,
            expirationDate = expires,
            secure = secure, httpOnly = httpOnly, sameSite = sameSite,
            hostOnly = domain == null,
            session = expires == null
        )
    }

    fun parseCookieDate(s: String): Double? {
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEE, dd-MMM-yyyy HH:mm:ss 'GMT'",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (p in patterns) {
            try {
                val f = SimpleDateFormat(p, Locale.US)
                f.timeZone = TimeZone.getTimeZone("GMT")
                return f.parse(s.trim())!!.time / 1000.0
            } catch (e: Exception) { /* try the next shape */ }
        }
        return null
    }

    fun cookieKey(c: StoredCookie): String {
        val host = c.domain.lowercase().trimStart('.')
        val path = if (c.name.startsWith("__Host-")) "/" else c.path.ifEmpty { "/" }
        return "$host|$path|${c.name}"
    }

    // ---- Backup (Mac/iOS PlainCookieBackup) ----

    fun exportBackup(accounts: List<MuseAccount>): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        val o = JSONObject()
        o.put("app", "Muse Switcher")
        o.put("version", 1)
        o.put("exportedAt", fmt.format(Date()))
        o.put("accounts", JSONArray().also { a ->
            for (acc in accounts) a.put(JSONObject().also { x ->
                x.put("name", acc.name)
                acc.email?.let { x.put("email", it) }
                x.put("cookies", JSONArray().also { cs -> acc.cookies.forEach { cs.put(it.toJson()) } })
            })
        })
        return o.toString(2)
    }

    data class BackupImport(val added: List<MuseAccount>, val skipped: Int, val valid: Boolean)

    /** Skips accounts whose name or email already exists (desktop/iOS dedup). */
    fun importBackup(text: String, existing: List<MuseAccount>): BackupImport {
        val root = try { JSONObject(text) } catch (e: Exception) {
            return BackupImport(emptyList(), 0, false)
        }
        val arr = root.optJSONArray("accounts") ?: return BackupImport(emptyList(), 0, false)
        val added = mutableListOf<MuseAccount>()
        var skipped = 0
        val knownNames = existing.map { it.name.trim().lowercase() }.toMutableSet()
        val knownEmails = existing.mapNotNull { it.email?.trim()?.lowercase() }.toMutableSet()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val name = item.optString("name").ifEmpty { "Account" }
            val email = item.optString("email").ifEmpty { null }
            val nameKey = name.trim().lowercase()
            val emailKey = email?.trim()?.lowercase()
            if (nameKey in knownNames || (emailKey != null && emailKey in knownEmails)) {
                skipped++; continue
            }
            knownNames.add(nameKey); emailKey?.let { knownEmails.add(it) }
            val cookies = mutableListOf<StoredCookie>()
            item.optJSONArray("cookies")?.let { cs ->
                for (j in 0 until cs.length()) cs.optJSONObject(j)?.let { c ->
                    StoredCookie.fromJson(c)?.let { cookies.add(it) }
                }
            }
            added.add(MuseAccount(
                name = name, email = email,
                colorHex = accountPalette[(existing.size + added.size) % accountPalette.size],
                cookies = cookies,
                // rzbal fork: imported accounts ride the FR relay by
                // default so they never load direct from Indonesia.
                proxy = if (RelayDefaults.available) RelayDefaults.settings(false) else null
            ))
        }
        return BackupImport(added, skipped, true)
    }
}
