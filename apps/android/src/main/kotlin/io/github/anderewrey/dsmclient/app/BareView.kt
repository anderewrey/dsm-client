// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows [BareFolders], each with a cover from the web to accept. [open] shows more for one of them. */
@SuppressLint("ViewConstructor")
class BareView(activity: Activity, private val scope: CoroutineScope, private val open: (folder: String, sought: Sought) -> Unit) : ExplorePage(activity) {
    private val folders = NasLibrary.bare(context)
    private var bare = emptyList<BareFolders.One>()
    /** Those whose cover is in use already, and waits for a yes. */
    private var used = emptySet<String>()
    private val images = HashMap<Found, Bitmap?>()
    private val status = context.text("", 14f)
    private val use = context.choice("", first = true) { use() }
    private val rows = Rows()
    private var saving = false
    private var seen = -1
    private var seenChosen = -1
    private var startedAt = 0L

    init {
        orientation = VERTICAL
        val side = context.dp(16)
        addView(context.text(resources.getString(R.string.bare), 20f, strong = true).apply { setPadding(side, context.dp(8), side, 0) })
        addView(status.apply { setPadding(side, context.dp(4), side, context.dp(8)) })
        addView(ListView(context).apply {
            divider = null
            adapter = rows
            setOnItemClickListener { _, _, at, _ -> bare[at].let { open(it.folder, it.sought) } }
        }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(context.text(resources.getString(R.string.cover_sources), 14f).apply { setPadding(side, context.dp(8), side, 0) })
        addView(use, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { setMargins(side - context.dp(4), 0, side - context.dp(4), context.dp(8)) })
        tick()
    }

    private fun use() {
        val chosen = NasLibrary.chosen(context) ?: return
        val folders = folders ?: return
        val wanted = bare.filter { it.ticked }
        saving = true
        refresh()
        scope.launch {
            for (one in wanted) {
                try {
                    withContext(Dispatchers.IO) {
                        if (!chosen.approve(one.folder, one.found!!)) chosen.keep(one.folder, Pictures.jpeg(NasCovers.web(context).large(one.found)))
                    }
                    AppLog.add("covers: folder #${ScanStore.hash(one.folder)}: chosen on the web")
                    folders.remove(listOf(one.folder))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    folders.failed(one.folder)
                    AppLog.add("covers: web, ${e::class.simpleName}")
                }
                refresh()
            }
            saving = false
            refresh()
        }
    }

    private fun refresh() {
        val folders = folders ?: return
        seen = folders.version
        val chosen = NasLibrary.chosen(context)
        seenChosen = chosen?.version ?: -1
        bare = folders.all
        used = bare.filter { chosen?.of(it.folder) != null }.mapTo(HashSet()) { it.folder }
        val progress = folders.progress
        val left = bare.count { it.state == BareFolders.State.WAITS }
        status.text = when {
            progress.seen < progress.of && progress.running -> resources.getString(R.string.bare_looking, progress.seen, progress.of)
            progress.stopped == BareFolders.Stop.NAS -> resources.getString(R.string.bare_failed)
            progress.stopped == BareFolders.Stop.WEB -> resources.getString(R.string.bare_web_failed)
            bare.isEmpty() -> if (progress.running || progress.of == 0) "" else resources.getString(R.string.bare_none)
            left > 0 -> resources.getQuantityString(R.plurals.bare_left, bare.size, bare.size, left)
            else -> resources.getQuantityString(R.plurals.bare_count, bare.size, bare.size)
        }
        val ticked = bare.count { it.ticked }
        use.visibility = if (ticked > 0) View.VISIBLE else View.GONE
        use.isEnabled = !saving
        use.text = if (saving) resources.getString(R.string.cover_saving) else resources.getQuantityString(R.plurals.bare_use, ticked, ticked)
        rows.notifyDataSetChanged()
    }

    /** What is new, and the look goes on by itself when something stopped it. */
    override fun tick() {
        val folders = folders ?: return
        val chosen = NasLibrary.chosen(context) ?: return
        if (NasLibrary.catalog(context) == null) return status.setText(R.string.report_no_list)
        // One may have got its cover on its own page.
        if (!saving) bare.filter { chosen.isApproved(it.folder) }.let { if (it.isNotEmpty()) folders.remove(it.map { one -> one.folder }) }
        val now = SystemClock.elapsedRealtime()
        if (startedAt == 0L || folders.progress.stopped != null && now - startedAt > AGAIN_MS) {
            startedAt = now
            NasLibrary.lookForBare(context)
        }
        if (folders.version != seen || chosen.version != seenChosen) refresh()
    }

    private fun image(one: BareFolders.One): Bitmap? = one.found?.let { found ->
        images.getOrPut(found) { folders?.image(one.folder)?.let { Pictures.decode(it, 250) } }
    }

    private inner class Rows : BaseAdapter() {
        override fun getCount() = bare.size
        override fun getItem(position: Int) = bare[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val row = old as? LinearLayout ?: LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dp(16), context.dp(6), context.dp(4), context.dp(6))
                minimumHeight = context.dp(66)
                addView(ImageView(context).apply { setBackgroundColor(context.tint(0x14)) }, LayoutParams(context.dp(54), context.dp(54)).apply { marginEnd = context.dp(12) })
                addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(context.text("", 16f).apply { setTextColor(context.themed(android.R.attr.textColorPrimary)) })
                    addView(context.text("", 14f))
                }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(CheckBox(context).apply { isFocusable = false; gravity = Gravity.CENTER }, LayoutParams(context.dp(48), context.dp(48)))
            }
            val one = bare[position]
            (row.getChildAt(0) as ImageView).setImageBitmap(image(one))
            val texts = row.getChildAt(1) as LinearLayout
            val name = one.folder.substringAfterLast('/')
            (texts.getChildAt(0) as TextView).text = name
            (texts.getChildAt(1) as TextView).text = when (one.state) {
                BareFolders.State.WAITS -> resources.getString(R.string.bare_waits)
                BareFolders.State.NOTHING -> resources.getString(R.string.bare_nothing)
                BareFolders.State.FAILED -> resources.getString(R.string.bare_no_answer)
                BareFolders.State.FOUND -> one.found!!.run { listOf(title, artist, year).filter { it.isNotEmpty() }.joinToString(", ") }
                    .let { if (one.folder in used) resources.getString(R.string.bare_in_use, it) else it }
            }
            (row.getChildAt(2) as CheckBox).apply {
                setOnCheckedChangeListener(null)
                visibility = if (one.state == BareFolders.State.FOUND) View.VISIBLE else View.INVISIBLE
                isChecked = one.ticked
                isEnabled = !saving
                contentDescription = resources.getString(R.string.bare_take, name)
                jumpDrawablesToCurrentState()
                setOnCheckedChangeListener { _, on -> folders?.tick(one.folder, on); refresh() }
            }
            row.setBackgroundColor(if (one.ticked) context.tint(0x1F) else 0)
            return row
        }
    }

    private companion object {
        const val AGAIN_MS = 30_000L
    }
}
