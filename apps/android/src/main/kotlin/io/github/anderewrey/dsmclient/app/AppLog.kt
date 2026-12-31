// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * What the app and dsm-client do, one file per day kept 7 days, saved as a zip. Made to be shared in a public issue: the
 * addresses of the NAS and session ids are masked, and dsm-client itself never logs a secret.
 */
object AppLog {
    private const val MAX_LINES = 500
    private const val MAX_SHOWN = 500 // On the screen. The file has it all.
    private const val KEEP_DAYS = 7L
    private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    @Volatile private var hidden = ""

    private val main = Handler(Looper.getMainLooper())
    private var dir: File? = null
    private var build = ""

    /** Newest first. Changed on the main thread only. */
    val lines = ArrayDeque<String>()

    /** Told on the main thread that [lines] changed. */
    var changed: (() -> Unit)? = null

    @Synchronized
    fun init(context: Context) {
        if (dir != null) return
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        build = "${context.packageName} ${info.versionName}, commit ${context.getString(R.string.commit)}, " +
            "${Build.MODEL}, Android ${Build.VERSION.RELEASE}"
        dir = File(context.filesDir, "logs").apply { mkdirs() }
        val oldest = LocalDate.now().minusDays(KEEP_DAYS - 1).toString()
        dir?.listFiles()?.filter { it.name.removeSuffix(".txt") < oldest }?.forEach { it.delete() }
        add("app start: $build")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            add("CRASH on ${thread.name}: ${error.stackTraceToString().take(8000)}")
            previous?.uncaughtException(thread, error)
        }
    }

    /** What the user typed to name the NAS is not written either. */
    fun hide(nas: String) {
        hidden = nas.trim().substringAfter("://").substringBefore('/').substringBefore(':')
    }

    /** Callable from any thread. */
    @Synchronized
    fun add(message: String) {
        val now = LocalDateTime.now()
        val line = "${now.format(TIME)}  ${mask(message, hidden)}"
        dir?.let { runCatching { File(it, "${now.toLocalDate()}.txt").appendText(line + "\n") } }
        main.post {
            lines.addFirst(line.take(MAX_SHOWN))
            if (lines.size > MAX_LINES) lines.removeLast()
            changed?.invoke()
        }
    }

    /** Writes every kept day into one zip in the Downloads folder. Returns its name. */
    @TargetApi(Build.VERSION_CODES.Q)
    fun saveToDownloads(context: Context): String {
        val name = "nas-log-${LocalDateTime.now().format(STAMP)}.zip"
        download(context, name, "application/zip") { writeZip(it) }
        return name
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun download(context: Context, name: String, type: String, write: (OutputStream) -> Unit) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, type)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Downloads refused the file")
        val output = resolver.openOutputStream(uri) ?: throw IOException("Downloads cannot be written")
        output.use(write)
    }

    @Synchronized
    private fun writeZip(output: OutputStream) = ZipOutputStream(output).use { zip ->
        zip.putNextEntry(ZipEntry("build.txt"))
        zip.write("$build\n".toByteArray())
        zip.closeEntry()
        for (file in dir?.listFiles()?.sortedBy { it.name }.orEmpty()) {
            zip.putNextEntry(ZipEntry(file.name))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
    }
}

private val SESSION_ID = Regex("""(_sid=)[^&\s"]+""")
private val URL_HOST = Regex("""(https?://)[^/\s"]+""")
private val HOST = Regex("""(?i)\b[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:quickconnect\.(?:to|cn)|synology\.me|synology\.com|myds\.me|local|lan)\b""")
private val IPV4 = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")
private val IPV6 = Regex("""(?i)\b(?:[0-9a-f]{1,4}:){3,7}(?::?[0-9a-f]{1,4})+\b""")

/** [line] without what opens the NAS, or tells where it is. [nas] is its name as the user typed it. */
internal fun mask(line: String, nas: String): String {
    val masked = line.replace(SESSION_ID, "$1***").replace(URL_HOST, "$1***").replace(HOST, "***").replace(IPV4, "***").replace(IPV6, "***")
    return if (nas.length < 3) masked else masked.replace(nas, "***", ignoreCase = true)
}
