// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** The folders without a cover, each with one from the web to accept. [open] shows more for one of them. */
@SuppressLint("ViewConstructor")
class BareView(activity: Activity, private val scope: CoroutineScope, private val open: (folder: String, sought: Sought) -> Unit) : ExplorePage(activity) {
    private enum class State { WAITS, NOTHING, FAILED, FOUND }

    private class Bare(val folder: String, val sought: Sought) {
        var state = State.WAITS
        var found: Found? = null
        var image: Bitmap? = null
        var ticked = false
    }

    private val bare = ArrayList<Bare>()
    private val status = context.text("", 14f)
    private val use = context.choice("", first = true) { use() }
    private val rows = Rows()
    private var job: Job? = null
    private var saving = false
    private var seen = NasLibrary.chosen(context)?.version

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
        refresh()
        look()
    }

    private fun look() {
        job = scope.launch {
            val catalog = NasLibrary.catalog(context)
            if (catalog == null) {
                status.setText(R.string.report_no_list)
                return@launch
            }
            val chosen = NasLibrary.chosen(context) ?: return@launch
            val folders = withContext(Dispatchers.IO) { catalog.holders.filter { chosen.of(it) == null } }
            val toSearch = Channel<Bare>(Channel.UNLIMITED)
            launch { for (one in toSearch) propose(one) }
            try {
                var looked = 0
                for (some in folders.chunked(AT_ONCE)) {
                    status.text = resources.getString(R.string.bare_looking, looked, folders.size)
                    val are = coroutineScope { some.map { async(Dispatchers.IO) { NasCovers.isBare(context, catalog, it) } }.awaitAll() }
                    for ((folder, isBare) in some.zip(are)) if (isBare) {
                        val one = Bare(folder, Sought.of(folder.substringAfterLast('/'), catalog.songsIn(folder)))
                        bare += one
                        toSearch.send(one)
                    }
                    looked += some.size
                    refresh()
                }
                status.text = if (bare.isEmpty()) resources.getString(R.string.bare_none) else resources.getQuantityString(R.plurals.bare_count, bare.size, bare.size)
            } catch (e: IOException) {
                status.setText(R.string.bare_failed)
            } finally {
                toSearch.close()
            }
        }
    }

    private suspend fun propose(one: Bare) {
        if (one !in bare) return
        try {
            val proposal = withContext(Dispatchers.IO) { NasCovers.web(context).propose(one.sought)?.let { it to Pictures.decode(it.image, 250) } }
            one.found = proposal?.first?.of
            one.image = proposal?.second
            one.state = if (one.image == null) State.NOTHING else State.FOUND
            // The others may be another album: the user looks first.
            one.ticked = one.image != null && proposal!!.first.sure
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            one.state = State.FAILED
            AppLog.add("covers: web, ${e::class.simpleName}")
        }
        refresh()
    }

    private fun use() {
        val chosen = NasLibrary.chosen(context) ?: return
        val wanted = bare.filter { it.ticked }
        saving = true
        refresh()
        scope.launch {
            for (one in wanted) {
                try {
                    withContext(Dispatchers.IO) { chosen.keep(one.folder, Pictures.jpeg(NasCovers.web(context).large(one.found!!))) }
                    AppLog.add("covers: folder #${ScanStore.hash(one.folder)}: chosen on the web")
                    bare -= one
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    one.ticked = false
                    one.state = State.FAILED
                    AppLog.add("covers: web, ${e::class.simpleName}")
                }
                refresh()
            }
            saving = false
            refresh()
        }
    }

    private fun refresh() {
        val ticked = bare.count { it.ticked }
        use.visibility = if (ticked > 0) View.VISIBLE else View.GONE
        use.isEnabled = !saving
        use.text = if (saving) resources.getString(R.string.cover_saving) else resources.getQuantityString(R.plurals.bare_use, ticked, ticked)
        rows.notifyDataSetChanged()
    }

    /** One may have got its cover on its own page. */
    override fun tick() {
        val chosen = NasLibrary.chosen(context) ?: return
        if (saving || chosen.version == seen) return
        seen = chosen.version
        if (bare.removeAll { chosen.of(it.folder) != null }) refresh()
    }

    override fun leave() {
        job?.cancel()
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
            (row.getChildAt(0) as ImageView).setImageBitmap(one.image)
            val texts = row.getChildAt(1) as LinearLayout
            val name = one.folder.substringAfterLast('/')
            (texts.getChildAt(0) as TextView).text = name
            (texts.getChildAt(1) as TextView).text = when (one.state) {
                State.WAITS -> resources.getString(R.string.cover_searching)
                State.NOTHING -> resources.getString(R.string.bare_nothing)
                State.FAILED -> resources.getString(R.string.bare_no_answer)
                State.FOUND -> one.found!!.run { listOf(title, artist, year).filter { it.isNotEmpty() }.joinToString(", ") }
            }
            (row.getChildAt(2) as CheckBox).apply {
                setOnCheckedChangeListener(null)
                visibility = if (one.state == State.FOUND) View.VISIBLE else View.INVISIBLE
                isChecked = one.ticked
                isEnabled = !saving
                contentDescription = resources.getString(R.string.bare_take, name)
                jumpDrawablesToCurrentState()
                setOnCheckedChangeListener { _, on -> one.ticked = on; refresh() }
            }
            row.setBackgroundColor(if (one.ticked) context.tint(0x1F) else 0)
            return row
        }
    }

    private companion object {
        const val AT_ONCE = 4
    }
}
