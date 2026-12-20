package com.fallahibagaskara.museswitcher

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * Android's evaluateJavascript returns a JSON-encoded value: a JS string
 * comes back as a string inside a string ("\"hello\""), undefined/null as
 * the literal "null", booleans/numbers bare. iOS handed the native value
 * over directly, so every script result goes through this one decoder —
 * never ad-hoc unquoting at call sites.
 */
object JsResult {
    /** Decoded value: String / Boolean / Number / JSONObject / JSONArray / null. */
    fun decode(raw: String?): Any? {
        if (raw == null) return null
        val t = raw.trim()
        if (t.isEmpty() || t == "null" || t == "undefined") return null
        return try {
            val v = JSONTokener(t).nextValue()
            if (v == JSONObject.NULL) null else v
        } catch (e: Exception) {
            null
        }
    }

    fun asString(raw: String?): String? = decode(raw) as? String
    fun asBoolean(raw: String?): Boolean = decode(raw) as? Boolean ?: false

    /** Scripts return JSON.stringify(...), i.e. a JSON string holding JSON. */
    fun asJsonObject(raw: String?): JSONObject? {
        val s = asString(raw) ?: return decode(raw) as? JSONObject
        return try { JSONObject(s) } catch (e: Exception) { null }
    }
}

/** evaluateJavascript as a cancellable suspend call; null on any failure. */
suspend fun WebView.evalJs(script: String): String? = suspendCancellableCoroutine { cont ->
    try {
        evaluateJavascript(script) { value ->
            if (cont.isActive) cont.resume(value)
        }
    } catch (e: Exception) {
        if (cont.isActive) cont.resume(null)
    }
}

suspend fun WebView.evalJson(script: String): JSONObject? = JsResult.asJsonObject(evalJs(script))

/**
 * The desktop/iOS scripts, extracted programmatically from the iOS sources
 * into assets (never retyped): quota.js is Quota.swift's document-start
 * runtime, group-send/group-poll are GroupChatScripts' builders with their
 * three interpolations left as __MUSE_*_JSON__ placeholders, adapter.json
 * is the muse.ai site adapter with its Mandarin matchers verbatim.
 */
class Scripts(private val context: Context) {
    private fun asset(name: String): String =
        context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    val quota: String = asset("quota.js")
    private val autoApproveTemplate: String = asset("auto-approve.js")

    /**
     * Per-account auto-approve watcher with this account's mode baked
     * in (identical script to iOS). Native code can flip
     * window.__museAutoApprove / __museAutoApproveFull live when the
     * user changes the mode.
     */
    fun autoApprove(enabled: Boolean, full: Boolean = false): String = autoApproveTemplate
        .replace("__MUSE_AUTO_APPROVE_INITIAL__", if (enabled) "true" else "false")
        .replace("__MUSE_AUTO_APPROVE_FULL__",
            if (enabled && full) "true" else "false")
    val raf: String = asset("raf.js")
    val netHook: String = asset("nethook.js")
    val wake: String = asset("wake.js")
    val heartbeat: String = asset("heartbeat.js")
    private val sendTemplate: String = asset("group-send.js")
    private val pollTemplate: String = asset("group-poll.js")
    val adapterJson: String = asset("adapter.json").trim()

    private val standbyTemplate: String = asset("rzbal-standby.js")

    /**
     * rzbal fork: standby browser profile matching the account's relay
     * exit ("us" -> New York, "nl" -> Amsterdam, relay default -> Paris)
     * plus the per-message "..." hider. [exit] is null for Direct
     * accounts: the geo profile is then skipped entirely so their
     * browser signals stay native and match their real IP; only the
     * "..." hider runs.
     */
    fun standbyProfile(tz: String?, lat: Double, lng: Double, langsJson: String): String =
        standbyTemplate
            .replace("__RZ_GEO__", if (tz == null) "false" else "true")
            .replace("__RZ_TZ__", tz ?: "Europe/Paris")
            .replace("__RZ_LAT__", lat.toString())
            .replace("__RZ_LNG__", lng.toString())
            .replace("__RZ_LANGS__", langsJson)

    fun standby(exit: String?): String = when (exit) {
        null -> standbyProfile(null, 0.0, 0.0, "[\"en-US\",\"en\"]")
        "us" -> standbyProfile("America/New_York", 40.7128, -74.0060, "[\"en-US\",\"en\"]")
        "nl" -> standbyProfile("Europe/Amsterdam", 52.3676, 4.9041, "[\"en-US\",\"en\",\"nl-NL\",\"nl\"]")
        else -> standbyProfile("Europe/Paris", 48.8566, 2.3522, "[\"en-US\",\"en\",\"fr-FR\",\"fr\"]")
    }

    fun groupSend(jobId: String, promptText: String): String = sendTemplate
        .replace("__MUSE_ADAPTER_JSON__", adapterJson)
        .replace("__MUSE_JOB_JSON__", JSONObject.quote(jobId))
        .replace("__MUSE_PROMPT_JSON__", JSONObject.quote(promptText))

    fun groupPoll(jobId: String, memberAlias: String): String = pollTemplate
        .replace("__MUSE_ADAPTER_JSON__", adapterJson)
        .replace("__MUSE_JOB_JSON__", JSONObject.quote(jobId))
        .replace("__MUSE_ALIAS_JSON__", JSONObject.quote(memberAlias))

    /** iOS composerHasDraft, adapter injected the same way. */
    fun composerDraft(): String = """
        (() => { try {
          const adapter = $adapterJson;
          const usable = (el) => {
            if (!el || el.disabled || el.readOnly) return false;
            const r = el.getBoundingClientRect();
            if (r.width < 80 || r.height < 16) return false;
            const ph = ((el.getAttribute('placeholder') || el.getAttribute('aria-label') || '') + '').toLowerCase();
            if (/\b(search|filter)\b|搜索|筛选/.test(ph)) return false;
            return true;
          };
          for (const sel of (adapter.composerSelectors || [])) {
            try {
              const matched = Array.from(document.querySelectorAll(sel)).filter(usable);
              if (matched.length > 0) {
                matched.sort((a, b) => b.getBoundingClientRect().bottom - a.getBoundingClientRect().bottom);
                const el = matched[0];
                return JSON.stringify({ draft: ((el.value || el.innerText || '') + '').trim().length > 0 });
              }
            } catch (_) {}
          }
          return JSON.stringify({ draft: false });
        } catch (_) { return JSON.stringify({ draft: false }); } })();
    """.trimIndent()
}
