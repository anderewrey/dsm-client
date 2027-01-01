// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.IOException

/** The tools to look for a problem: the log, to read here or to save and share, and [SpeedActivity]. */
class DebugActivity : Activity() {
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
        findViewById<View>(R.id.speed).setOnClickListener { startActivity(Intent(this, SpeedActivity::class.java)) }
    }

    override fun onStart() {
        super.onStart()
        AppLog.changed = adapter::notifyDataSetChanged
        adapter.notifyDataSetChanged()
    }

    override fun onStop() {
        super.onStop()
        AppLog.changed = null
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
}
