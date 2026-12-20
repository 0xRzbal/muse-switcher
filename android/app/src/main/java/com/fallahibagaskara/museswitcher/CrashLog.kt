package com.fallahibagaskara.museswitcher

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * On-device crash capture: uncaught exceptions and guarded failures
 * are appended to filesDir/crash.log so a crash on the user's phone
 * can be read back in Settings instead of guessed at.
 */
object CrashLog {
    private const val FILE = "crash.log"
    private const val MAX_CHARS = 24000

    fun write(context: Context, where: String, e: Throwable) {
        try {
            val sw = StringWriter()
            e.printStackTrace(PrintWriter(sw))
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                .format(Date())
            val entry = "[$stamp] $where\n$sw\n"
            val f = File(context.filesDir, FILE)
            val old = if (f.exists()) f.readText() else ""
            val merged = (entry + old).take(MAX_CHARS)
            f.writeText(merged)
        } catch (ignored: Exception) { }
    }

    fun read(context: Context): String = try {
        val f = File(context.filesDir, FILE)
        if (f.exists()) f.readText() else ""
    } catch (e: Exception) { "" }

    fun clear(context: Context) {
        try { File(context.filesDir, FILE).delete() } catch (e: Exception) { }
    }
}
