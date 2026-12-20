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

    /** Legacy hash port (v1.12.76); only a fallback before allocation. */
    /** Legacy hash port (v1.12.76); only a fallback before allocation. */
    fun portFor(accountId: String): Int =
        18100 + (accountId.hashCode() and 0x7fffffff) % 400

    /**
     * Lowest free tunnel port >= 18100 not in [usedPorts]. Ports must
     * be unique per account: a shared port would route one account
     * through another account's tunnel.
     */
    fun allocatePort(usedPorts: Set<Int>, probeOpen: Boolean): Int {
        var p = 18100
        while (p < 20100) {
            if (p !in usedPorts && (!probeOpen || !isPortOpen(p))) return p
            p++
        }
        return p
    }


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
        // Its netstack is happiest IPv4-only on Android: drop v6
        // addresses/DNS/routes from Proton-style dual-stack configs.
        val v4 = raw.lines().joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.startsWith("Address", true) && t.contains('=') ->
                    "Address = " + t.substringAfter('=').split(',').map { it.trim() }
                        .filter { !it.contains(':') }.joinToString(", ")
                t.startsWith("DNS", true) && t.contains('=') ->
                    "DNS = " + t.substringAfter('=').split(',').map { it.trim() }
                        .filter { !it.contains(':') }.joinToString(", ")
                t.startsWith("AllowedIPs", true) && t.contains('=') ->
                    "AllowedIPs = " + t.substringAfter('=').split(',').map { it.trim() }
                        .filter { !it.contains(':') }.joinToString(", ")
                else -> line
            }
        }
        val adapted = v4.trimEnd() + "\n\n[Socks5]\nBindAddress = 127.0.0.1:$port\n"
        val f = File(File(context.filesDir, "wg").apply { mkdirs() }, "$accountId.wireproxy.conf")
        f.writeText(adapted)
        return f
    }

    /** Start the tunnel for an account on its unique [port]; true when SOCKS5 answers. */
    fun start(context: Context, accountId: String, port: Int): Boolean {
        if (isRunning(accountId) && isPortOpen(port)) return true
        // A wireproxy from a previous app process can outlive it and
        // still serve this account's unique port: adopt it instead of
        // launching a duplicate that fails to bind.
        if (!processes.containsKey(accountId) && isPortOpen(port)) return true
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
            val deadline = System.currentTimeMillis() + 15000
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

    // ---- Config library (Settings-managed, bal 20 Dec): import once,
    // assign to any account without re-uploading. ----
    fun libDir(context: Context): File =
        File(File(context.filesDir, "wg"), "lib").apply { mkdirs() }

    fun listLib(context: Context): List<String> =
        (libDir(context).listFiles { f -> f.name.endsWith(".conf") } ?: emptyArray())
            .map { it.name.removeSuffix(".conf") }.sorted()

    fun saveToLib(context: Context, name: String, raw: String): String? {
        val clean = name.removeSuffix(".conf").replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifEmpty { "wireguard" }
        val err = validate(raw) ?: return null.also {
            File(libDir(context), "$clean.conf").writeText(raw.trim())
        }
        return err
    }

    fun validate(raw: String): String? {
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
        return null
    }

    fun deleteLib(context: Context, name: String) {
        File(libDir(context), "$name.conf").delete()
    }

    /** Copy a library config onto an account (its tunnel reads this copy). */
    fun assignLib(context: Context, accountId: String, libName: String): Boolean {
        val src = File(libDir(context), "$libName.conf")
        if (!src.exists()) return false
        confFile(context, accountId).writeText(src.readText())
        return true
    }

    /** One-time: lift a per-account conf into the library. */
    fun liftToLib(context: Context, accountId: String, name: String) {
        val src = confFile(context, accountId)
        if (!src.exists()) return
        val clean = name.removeSuffix(".conf").replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifEmpty { "wireguard" }
        val dst = File(libDir(context), "$clean.conf")
        if (!dst.exists()) dst.writeText(src.readText())
    }

    fun logTail(context: Context, accountId: String): String {
        val f = File(context.filesDir, "wg/$accountId.log")
        if (!f.exists()) return ""
        return try { f.readLines().takeLast(12).joinToString("\n") } catch (e: Exception) { "" }
    }
}
