// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import io.github.anderewrey.dsmclient.CoverOf
import io.github.anderewrey.dsmclient.DsmClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * The Explore screen: shows what Audio Station answers right now, and for a folder or a song puts beside it what this app offers to the
 * players and what they last asked for: to tell where a problem is. Changes nothing and plays nothing.
 */
@SuppressLint("ViewConstructor")
class ExploreView(activity: Activity, private val scope: CoroutineScope) : LinearLayout(activity) {
    private class Page(val of: Told, val compares: Boolean) {
        /** What it showed, and where the list was: to find both again on the way back. */
        var answer: Timed? = null
        var rows: List<Row>? = null
        var place = 0
        var top = 0
    }

    private sealed interface Row {
        class Text(val text: String) : Row
        class Compare(val of: Told, var brief: String) : Row
        class Item(val told: Told) : Row
    }

    private var job: Job? = null
    private val pages = ArrayDeque<Page>()
    private val covers = HashMap<CoverOf, Pair<Bitmap?, String>>()
    private val asking = HashSet<CoverOf>()
    private val turns = Semaphore(4)
    private val rows = Rows()

    private val heading by lazy { TextView(context).apply { textSize = 20f; typeface = Typeface.DEFAULT_BOLD; pad(12) } }
    private val list by lazy { ListView(context) }
    private val report by lazy { LinearLayout(context).apply { orientation = VERTICAL; pad(16) } }
    private val reportScroll by lazy { ScrollView(context).apply { addView(report) } }

    init {
        orientation = VERTICAL
        addView(heading)
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(reportScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        list.adapter = rows
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> rows.placed() }
        list.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows.items[position]) {
                is Row.Item -> open(Page(row.told, compares = row.told.kind == Told.Kind.SONG))
                is Row.Compare -> open(Page(row.of, compares = true))
                is Row.Text -> Unit
            }
        }
        pages += Page(Told(Told.Kind.TOP, getString(R.string.report_title)), compares = false)
        show()
    }

    /** False when there is nothing to go back to. */
    fun back(): Boolean {
        if (pages.size <= 1) return false
        pages.removeLast()
        show()
        return true
    }

    private fun getString(id: Int, vararg with: Any?): String = resources.getString(id, *with)

    private fun open(page: Page) {
        pages.lastOrNull()?.let {
            it.place = list.firstVisiblePosition
            it.top = list.getChildAt(0)?.top ?: 0
        }
        pages += page
        show()
    }

    /** Asks when a page is opened. On the way back, it is as it was left, with the time of its answer. */
    private fun show() {
        val page = pages.last()
        job?.cancel()
        heading.text = page.of.title.ifEmpty { getString(R.string.report_untitled) }
        list.visibility = if (page.compares) View.GONE else View.VISIBLE
        reportScroll.visibility = if (page.compares) View.VISIBLE else View.GONE
        if (page.of.kind == Told.Kind.TOP) return place(page, page.rows ?: top())
        val kept = page.rows
        if (page.compares) report.show(getString(R.string.report_asking)) else if (kept != null) place(page, kept) else rows.show(listOf(Row.Text(getString(R.string.report_asking))))
        job = scope.launch {
            try {
                if (page.compares) compare(page.of) else {
                    val answer = page.answer ?: ask(page.of)
                    val content = kept ?: content(page.of, answer).also { place(page, it) }
                    page.answer = answer
                    content.filterIsInstance<Row.Compare>().forEach {
                        it.brief = brief(page.of, answer)
                        rows.refresh()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val text = getString(R.string.report_failed, "${e::class.simpleName} ${e.message.orEmpty()}")
                if (page.compares) report.show(text) else rows.show(listOf(Row.Text(text)))
            }
        }
    }

    private fun place(page: Page, content: List<Row>) {
        page.rows = content
        rows.show(content)
        list.setSelectionFromTop(page.place, page.top)
    }

    private fun top() = listOf(
        Row.Text(getString(R.string.report_help)),
        Row.Item(Told(Told.Kind.FOLDER, getString(R.string.report_folders))),
        Row.Item(Told(Told.Kind.ALBUMS, getString(R.string.report_albums))),
        Row.Item(Told(Told.Kind.ARTISTS, getString(R.string.report_artists))),
        Row.Item(Told(Told.Kind.PLAYLISTS, getString(R.string.report_playlists))),
    )

    private suspend fun <T> nas(work: suspend (DsmClient) -> T): T =
        withContext(Dispatchers.IO) { work(SharedNas.open(context)) }

    private class Timed(val answer: Answer, val milliseconds: Long) {
        val items get() = answer.items
    }

    private suspend fun ask(of: Told): Timed {
        val start = SystemClock.elapsedRealtime()
        return Timed(nas { NasReport.inside(it, of) }, SystemClock.elapsedRealtime() - start)
    }

    private fun content(of: Told, answer: Timed): List<Row> = buildList {
        add(Row.Text(summary(answer)))
        if (of.kind == Told.Kind.FOLDER) add(Row.Compare(of, getString(R.string.report_asking)))
        answer.items.mapTo(this) { Row.Item(it) }
    }

    /** The three sides in three lines. */
    private suspend fun brief(of: Told, answer: Timed): String {
        val song = answer.items.firstOrNull { it.kind == Told.Kind.SONG }
        val ofFolder = of.cover?.let { cover(it).mime != null } == true
        val ofSong = song?.cover?.let { cover(it).mime != null } == true
        val station = when {
            ofFolder -> R.string.brief_folder_cover
            ofSong -> R.string.brief_song_cover
            else -> R.string.brief_no_cover
        }
        val id = withContext(Dispatchers.IO) { idOf(of) }
        val offered = if (id == null) null else withContext(Dispatchers.IO) { read(within(id, FolderCovers.NAME)) }
        val calls = if (id == null) emptyList() else PlayerCalls.about(id)
        val image = calls.firstOrNull { it.id.endsWith("/${FolderCovers.NAME}") }
        val call = image ?: calls.firstOrNull()
        val player = when (call) {
            null -> getString(R.string.brief_not_asked, clock(PlayerCalls.since))
            else -> getString(R.string.brief_asked, call.player.substringAfterLast('.'), if (call.id == id) getString(R.string.brief_this_folder) else call.id.substringAfterLast('/'), clock(call.at))
        }
        return listOf(getString(station), getString(if (offered != null) R.string.brief_offered else R.string.brief_not_offered), player).joinToString("\n")
    }

    private fun summary(answer: Timed): String {
        val counts = answer.items.groupingBy { it.kind }.eachCount().map { (kind, count) -> "$count ${getString(kindName(kind))}" }
        val got = counts.joinToString(", ").ifEmpty { getString(R.string.report_nothing) }
        val lines = mutableListOf(getString(R.string.report_answer, clock(System.currentTimeMillis()), answer.milliseconds, got))
        if (answer.answer.total != answer.items.size) lines += getString(R.string.report_total, answer.answer.total)
        return lines.joinToString("\n")
    }

    private fun kindName(kind: Told.Kind) = when (kind) {
        Told.Kind.FOLDER -> R.string.report_kind_folder
        Told.Kind.ALBUM, Told.Kind.ALBUMS -> R.string.report_kind_album
        Told.Kind.ARTIST, Told.Kind.ARTISTS -> R.string.report_kind_artist
        Told.Kind.PLAYLIST, Told.Kind.PLAYLISTS -> R.string.report_kind_playlist
        else -> R.string.report_kind_song
    }

    private fun clock(at: Long): String = English.clock(at)

    // -- One folder or song, seen from the three sides.

    private suspend fun compare(of: Told) {
        val answer = if (of.kind == Told.Kind.FOLDER) ask(of) else null
        val firstSong = answer?.items?.firstOrNull { it.kind == Told.Kind.SONG }
        val station = buildList {
            if (answer != null) add(summary(answer)) else add(getString(R.string.report_listed))
            if (of.facts.isNotEmpty()) add(of.facts.joinToString("\n") { (name, value) -> getString(R.string.report_fact, getString(name), value.ifEmpty { "–" }) })
        }
        val images = buildList {
            of.cover?.let { add(getString(R.string.report_cover) to cover(it)) }
            firstSong?.cover?.let { add(getString(R.string.report_cover_song, firstSong.name) to cover(it)) }
        }
        val id = withContext(Dispatchers.IO) { idOf(of) }
        val mine = withContext(Dispatchers.IO) { offered(of, id, answer) }
        val folderImage = withContext(Dispatchers.IO) {
            val folder = if (of.kind == Told.Kind.FOLDER) id else id?.substringBeforeLast('/')?.ifEmpty { FOLDERS }
            folder?.let { read(within(it, FolderCovers.NAME)) }
        }
        val calls = if (id == null) emptyList() else PlayerCalls.about(id).take(MAX_CALLS)
        val asked = if (calls.isEmpty()) getString(R.string.report_no_call, clock(PlayerCalls.since)) else calls.joinToString("\n") {
            "${clock(it.at)}  ${it.player.substringAfterLast('.')}: ${word(it.what)} « ${it.id.substringAfterLast('/')} » → ${word(it.answer)}"
        }

        val text = buildString {
            appendLine("== ${of.title}").appendLine("-- Audio Station").appendLine(station.joinToString("\n"))
            images.forEach { (name, reply) -> appendLine("$name: $reply") }
            appendLine("-- app").appendLine(mine).appendLine("${FolderCovers.NAME}: ${folderImage?.size ?: "none"} bytes")
            appendLine("-- player").append(asked)
        }
        report.removeAllViews()
        report.addView(Button(context).apply {
            setText(R.string.report_copy)
            setOnClickListener {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("report", text))
                setText(R.string.report_copied)
            }
        })
        section(R.string.report_side_station)
        station.forEach(::line)
        for ((name, reply) in images) image(name, reply.takeIf { it.mime != null }?.bytes, reply.toString())
        section(R.string.report_side_app)
        line(mine)
        image(getString(R.string.report_folder_image), folderImage, folderImage?.let { "${it.size}" } ?: getString(R.string.report_no_folder_image))
        section(R.string.report_side_player)
        line(asked)
    }

    /** Its name in the storage, if the list on the phone knows its folder. */
    private fun idOf(of: Told): String? {
        if (of.kind == Told.Kind.FOLDER && of.path.isEmpty()) return FOLDERS
        val catalog = NasLibrary.catalog(context) ?: return null
        return if (of.kind == Told.Kind.FOLDER) catalog.folderOf("${of.path}/x")?.ifEmpty { FOLDERS } else catalog.folderOf(of.path)?.let { "$it/${of.name}" }
    }

    private fun within(folder: String, name: String) = "${folder.removeSuffix("/")}/$name"

    /** What a player gets, by the way a player takes. */
    private fun offered(of: Told, id: String?, answer: Timed?): String {
        val catalog = NasLibrary.catalog(context) ?: return getString(R.string.report_no_list)
        if (id == null) return getString(R.string.report_elsewhere)
        val lines = mutableListOf(getString(R.string.report_from_list, English.date(catalog.at)), id)
        val about = query(DocumentsContract.buildDocumentUri(authority, id))?.firstOrNull()
        if (about == null) return (lines + getString(R.string.report_not_offered)).joinToString("\n")
        if (answer == null) {
            lines += "${about[1]}, ${about[2]}"
            val store = NasLibrary.store(context)
            val item = catalog.files.find { it.key == of.id }
            if (store != null && item != null) {
                lines += getString(
                    if (NasLibrary.media(context)?.hasWhole(item) == true) R.string.report_whole
                    else if (store.has(item)) R.string.report_prepared else R.string.report_not_prepared,
                )
                if (store.wasScanned(item)) lines += getString(R.string.report_scanned)
            }
            return lines.joinToString("\n")
        }
        val children = query(DocumentsContract.buildChildDocumentsUri(authority, id)).orEmpty()
        val told = answer.items.map { it.name }
        val (missing, more) = NasReport.differences(told, children.map { it[0] })
        lines += getString(R.string.report_offers, children.count { it[1] == Document.MIME_TYPE_DIR }, children.count { it[1] != Document.MIME_TYPE_DIR })
        if (missing.isEmpty() && more.isEmpty()) lines += getString(R.string.report_same)
        if (missing.isNotEmpty()) lines += getString(R.string.report_missing, missing.joinToString("\n"))
        if (more.isNotEmpty()) lines += getString(R.string.report_more, more.joinToString("\n"))
        return lines.joinToString("\n")
    }

    private val authority get() = "${context.packageName}.nas"

    private fun query(uri: android.net.Uri): List<List<String>>? = try {
        context.contentResolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE), null, null)?.use { cursor ->
            buildList { while (cursor.moveToNext()) add(List(3) { cursor.getString(it).orEmpty() }) }
        }
    } catch (e: Exception) {
        null
    }

    private fun read(id: String): ByteArray? = try {
        context.contentResolver.openInputStream(DocumentsContract.buildDocumentUri(authority, id))?.use { it.readBytes() }
    } catch (e: Exception) {
        null
    }

    private fun word(told: String) = when (told) {
        "type" -> getString(R.string.report_call_type)
        "list" -> getString(R.string.report_call_list)
        "open" -> getString(R.string.report_call_open)
        "not found" -> getString(R.string.report_call_not_found)
        "failed" -> getString(R.string.report_call_failed)
        else -> told
    }

    private suspend fun cover(of: CoverOf): CoverReply = nas { SharedNas.cover(it, of) }

    // -- Views

    private fun section(name: Int) = report.addView(TextView(context).apply {
        setText(name)
        textSize = 18f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(24), 0, dp(4))
    })

    private fun line(text: String) = report.addView(TextView(context).apply {
        this.text = text
        setTextIsSelectable(true)
        setPadding(0, dp(4), 0, dp(4))
    })

    private fun image(name: String, bytes: ByteArray?, about: String) {
        val bitmap = bytes?.let(::decode)
        line("$name\n$about" + if (bitmap != null) ", ${bitmap.width} × ${bitmap.height}" else "")
        if (bitmap != null) report.addView(ImageView(context).apply { setImageBitmap(bitmap); contentDescription = name }, LinearLayout.LayoutParams(dp(160), dp(160)))
    }

    private fun LinearLayout.show(text: String) {
        removeAllViews()
        line(text)
    }

    private fun View.pad(by: Int) = setPadding(dp(by), dp(by), dp(by), dp(by))

    private fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()

    /** Small enough for the screen, whatever the image. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        var part = 1
        while (maxOf(size.outWidth, size.outHeight) / part > 1024) part *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = part })
    }

    private inner class Rows : BaseAdapter() {
        var items = emptyList<Row>()
            private set
        private var placing = false

        fun show(rows: List<Row>) {
            items = rows
            placing = true
            notifyDataSetChanged()
        }

        /** Until the list has drawn new rows, telling it again makes it forget the place it was given, and it draws the latest anyway. */
        fun refresh() {
            if (!placing) notifyDataSetChanged()
        }

        fun placed() {
            placing = false
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun isEnabled(position: Int) = items[position] !is Row.Text

        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val row = old as? LinearLayout ?: LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                pad(12)
                minimumHeight = dp(56)
                addView(ImageView(context), LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(12) })
                addView(TextView(context).apply { textSize = 16f }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            val picture = row.getChildAt(0) as ImageView
            val text = row.getChildAt(1) as TextView
            val of = (items[position] as? Row.Item)?.told
            val cover = of?.cover
            val known = cover?.let { covers[it] }
            picture.visibility = if (cover == null) View.GONE else View.VISIBLE
            picture.setImageBitmap(known?.first)
            text.text = when (val item = items[position]) {
                is Row.Text -> item.text
                is Row.Compare -> item.brief + "\n" + getString(R.string.report_compare)
                is Row.Item -> listOfNotNull(item.told.title.ifEmpty { getString(R.string.report_untitled) }, about(item.told), known?.second).joinToString("\n")
            }
            if (cover != null && known == null) fetch(cover)
            return row
        }

        private fun about(told: Told): String? = when (told.kind) {
            Told.Kind.SONG -> told.name
            Told.Kind.ALBUM -> told.albumArtist.ifEmpty { null }
            else -> null
        }

        private fun fetch(cover: CoverOf) {
            if (!asking.add(cover)) return
            scope.launch {
                val result = try {
                    val reply = turns.withPermit { cover(cover) }
                    val bitmap = if (reply.mime == null) null else withContext(Dispatchers.Default) { decode(reply.bytes) }
                    bitmap?.let { Bitmap.createScaledBitmap(it, dp(48), dp(48), true) } to
                        if (reply.mime == null) getString(R.string.report_no_cover, reply.status) else getString(R.string.report_has_cover, reply.bytes.size / 1000)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null to getString(R.string.report_failed, e::class.simpleName)
                }
                covers[cover] = result
                refresh()
            }
        }
    }

    private companion object {
        const val FOLDERS = "/"
        const val MAX_CALLS = 40
    }
}
