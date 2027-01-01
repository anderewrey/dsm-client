// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException
import java.net.InetAddress
import kotlin.concurrent.thread

/** The tools to look for a problem: the log, to read here or to save and share, and a measure of the speed of the NAS. */
class DebugActivity : Activity() {
    private var test: SpeedTest? = null

    private val adapter = object : BaseAdapter() {
        override fun getCount() = AppLog.lines.size

        override fun getItem(position: Int) = AppLog.lines[position]

        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, old: View?, parent: ViewGroup): View =
            (old ?: layoutInflater.inflate(R.layout.log_line, parent, false)).also { (it as TextView).text = getItem(position) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        setContentView(R.layout.debug)
        findViewById<ListView>(R.id.lines).adapter = adapter
        findViewById<View>(R.id.save).setOnClickListener { save() }
        findViewById<View>(R.id.forget).setOnClickListener {
            SharedNas.blocks.clear()
            AppLog.add("memory: forgotten, the next scan downloads everything")
        }
        findViewById<View>(R.id.speed).setOnClickListener { test?.stop() ?: askSpeed() }
    }

    override fun onStart() {
        super.onStart()
        AppLog.changed = adapter::notifyDataSetChanged
        adapter.notifyDataSetChanged()
    }

    override fun onStop() {
        super.onStop()
        AppLog.changed = null
        // Android may slow down an app that is not on the screen: the figures would mean nothing.
        test?.stop()
    }

    private fun askSpeed() {
        AlertDialog.Builder(this)
            .setTitle(R.string.speed)
            .setMessage(R.string.speed_help)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.speed_start) { _, _ -> measureSpeed() }
            .show()
    }

    private fun measureSpeed() {
        if (test != null) return
        if (NasLibrary.sync != null || PreloadJob.running != null) return tell(getString(R.string.speed_busy))
        val app = applicationContext
        val files = NasLibrary.catalog(app)?.files.orEmpty()
        // Short songs would measure the start of each download more than its speed.
        val songs = files.filter { (it.size ?: 0) >= LONG }.ifEmpty { files }.shuffled().take(SONGS).map(NasItem::key)
        if (songs.isEmpty()) return tell(getString(R.string.report_no_list))
        val test = SpeedTest(SharedNas.http, songs, AppLog::add) { runBlocking { SharedNas.open(app) }.streamUrl(it) }
        this.test = test
        val button = findViewById<Button>(R.id.speed)
        button.setText(R.string.speed_running)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread(name = "nas-speed-test") {
            val start = SystemClock.elapsedRealtime()
            val report = try {
                val host = runBlocking { SharedNas.open(app) }.streamUrl(songs[0]).toHttpUrl().host
                val way = if (InetAddress.getByName(host).isSiteLocalAddress) "a private address" else "a public address"
                AppLog.add("speed: starts, through $way, ${if (SharedNas.unmetered(app)) "unmetered" else "metered"} network")
                val results = test.run()
                val player = if (SharedNas.readAt > start) "\n\n" + getString(R.string.speed_player) else ""
                if (player.isNotEmpty()) AppLog.add("speed: a player was reading meanwhile")
                "NAS at $way\n\n" + results.joinToString("\n\n") + player
            } catch (e: Exception) {
                // The kind only: a message can quote the URL, which carries the session.
                AppLog.add("speed: ${e::class.simpleName}")
                getString(R.string.report_failed, e::class.simpleName)
            }
            runOnUiThread {
                this.test = null
                button.setText(R.string.speed)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (!isFinishing && !isDestroyed) tell(report)
            }
        }
    }

    private fun tell(text: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.speed)
            .setMessage(text)
            .setNegativeButton(R.string.report_copy) { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("speed", text))
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun save() {
        val message = try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IOException("Android 10")
            getString(R.string.saved, AppLog.saveToDownloads(this))
        } catch (e: Exception) {
            getString(R.string.not_saved, e.message)
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val SONGS = 80
        const val LONG = 3_000_000L
    }
}
