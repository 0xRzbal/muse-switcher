package com.fallahibagaskara.museswitcher

import android.content.Context
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-account WireGuard via wireproxy (userspace WireGuard -> local
 * SOCKS5). Android's VpnService is one tunnel for the whole app, so
 * per-account exits need a userspace tunnel per account: wireproxy
 * dials the WireGuard peer and exposes SOCKS5 on 127.0.0.1:<port>,
 * and the account's WebView proxy points there. Fail-closed: if the
 * tunnel is down the local port refuses, nothing leaks direct.
 */
object WireGuardManager {
    private val processes = ConcurrentHashMap<String, Process>()

    fun confFile(context: Context, accountId: String): File =
        File(File(context.filesDir, "wg").apply { mkdirs() }, "$accountId.conf")

    fun portFor(accountId: String): Int =
        18100 + (accountId.hashCode() and 0x7fffffff) % 400

    fun isPortOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 400); true }
    } catch (e: Exception) { false }

    fun isRunning(accountId: String): Boolean {
        val p = processes[accountId] ?: return false
        return try { p.exitValue(); false } catch (e: IllegalThreadStateException) { true }
    }

    /** Validate + store a raw WireGuard .conf. Returns error or null. */
    fun saveConf(context: Context, accountId: String, raw: String): String? {
        val text = raw.trim()
        if (!text.contains("[Interface]") || !text.contains("[Peer]")) {
            return "File bukan config WireGuard (tidak ada [Interface]/[Peer])."
        }
        if (!Regex("(?m)^\\s*PrivateKey\\s*=").containsMatchIn(text)) {
            return "Config tidak punya PrivateKey."
        }
        if (!Regex("(?m)^\\s*Endpoint\\s*=").containsMatchIn(text)) {
            return "Config tidak punya Endpoint."
        }
        confFile(context, accountId).writeText(text)
        return null
    }

    private fun wireproxyConfig(context: Context, accountId: String, port: Int): File {
        val raw = confFile(context, accountId).readText()
        // wireproxy wants the WG sections plus a [Socks5] section.
        val adapted = raw.trimEnd() + "\n\n[Socks5]\nBindAddress = 127.0.0.1:$port\n"
        val f = File(File(context.filesDir, "wg").apply { mkdirs() }, "$accountId.wireproxy.conf")
        f.writeText(adapted)
        return f
    }

    /** Start the tunnel for an account; true when SOCKS5 answers. */
    fun start(context: Context, accountId: String): Boolean {
        val port = portFor(accountId)
        if (isRunning(accountId) && isPortOpen(port)) return true
        stop(accountId)
        if (!confFile(context, accountId).exists()) return false
        val bin = File(context.applicationInfo.nativeLibraryDir, "libwireproxy.so")
        if (!bin.exists()) return false
        return try {
            val cfg = wireproxyConfig(context, accountId, port)
            val pb = ProcessBuilder(bin.absolutePath, "-c", cfg.absolutePath)
            pb.redirectErrorStream(true)
            pb.redirectOutput(File(context.filesDir, "wg/$accountId.log"))
            val proc = pb.start()
            processes[accountId] = proc
            val deadline = System.currentTimeMillis() + 8000
            while (System.currentTimeMillis() < deadline) {
                if (isPortOpen(port)) return true
                if (!isRunning(accountId)) return false
                Thread.sleep(250)
            }
            isPortOpen(port)
        } catch (e: Exception) {
            false
        }
    }

    fun stop(accountId: String) {
        processes.remove(accountId)?.let {
            try { it.destroy() } catch (e: Exception) { }
        }
    }

    fun remove(context: Context, accountId: String) {
        stop(accountId)
        confFile(context, accountId).delete()
        File(File(context.filesDir, "wg"), "$accountId.wireproxy.conf").delete()
    }

    fun logTail(context: Context, accountId: String): String {
        val f = File(context.filesDir, "wg/$accountId.log")
        if (!f.exists()) return ""
        return try { f.readLines().takeLast(4).joinToString("\n") } catch (e: Exception) { "" }
    }
}
