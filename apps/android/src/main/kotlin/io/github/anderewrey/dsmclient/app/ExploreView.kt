// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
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
import java.io.IOException

/**
 * The Explore screen: shows what Audio Station answers right now, and for a folder or a song puts beside it what this app offers to the
 * players and what they last asked for: to tell where a problem is. Tells which songs are on the phone, downloads those that the user
 * chooses, or removes them. Changes nothing on the NAS and plays nothing.
 */
@SuppressLint("ViewConstructor")
class ExploreView(private val activity: Activity, private val scope: CoroutineScope) : LinearLayout(activity) {
    private class Page(val of: Told, val compares: Boolean, val screen: ExplorePage? = null) {
        /** What it showed, and where the list was: to find both again on the way back. */
        var answer: Timed? = null
        var rows: List<Row>? = null
        var place = 0
        var top = 0

        /** Held by the user, to preload or to clear. */
        val chosen = LinkedHashSet<Told>()

        /** The songs of each row, and of the page. */
        val songs = HashMap<Told, List<NasItem>>()
        var songsOf: Catalog? = null

        /** From the list on the phone: the NAS did not answer. */
        var local = false
    }

    private sealed interface Row {
        class Text(val text: String) : Row
        class Compare(val of: Told, var brief: String) : Row
        class Item(val told: Told) : Row
    }

    private var job: Job? = null
    private val pages = ArrayDeque<Page>()
    private val covers = HashMap<CoverOf, Bitmap?>()
    private val asking = HashSet<CoverOf>()
    private val turns = Semaphore(4)
    private val rows = Rows()

    private val heading by lazy { TextView(context).apply { textSize = 20f; typeface = Typeface.DEFAULT_BOLD; setTextColor(themed(android.R.attr.textColorPrimary)) } }
    private val list by lazy { ListView(context) }
    private val held by lazy { TextView(context) }
    private val cancel by lazy { Button(context, null, android.R.attr.borderlessButtonStyle).apply { setText(R.string.cancel); setTextColor(themed(android.R.attr.colorAccent)); setOnClickListener { unchoose() } } }
    private val art by lazy { Art() }
    private val more by lazy { more().apply { setOnClickListener { act() } } }
    private val head by lazy {
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(4), dp(8))
            addView(art, LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(8) })
            addView(LinearLayout(context).apply { orientation = VERTICAL; addView(heading); addView(held) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(cancel)
            addView(more, LayoutParams(dp(48), dp(48)))
        }
    }
    private val progress by lazy { TextView(context).apply { textSize = 15f; setTextColor(themed(android.R.attr.textColorPrimary)) } }
    private val stop by lazy { Button(context, null, android.R.attr.borderlessButtonStyle).apply { setText(R.string.sync_stop); setTextColor(themed(android.R.attr.colorAccent)); setOnClickListener { PreloadJob.cancel(context); scope.launch { tick() } } } }
    private val remains by lazy { TextView(context) }
    private val bar by lazy { ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal) }
    private val working by lazy {
        LinearLayout(context).apply {
            orientation = VERTICAL
            setBackgroundColor(tint(0x1A))
            addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, dp(6)))
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(4), dp(4), dp(4))
                addView(LinearLayout(context).apply { orientation = VERTICAL; addView(progress); addView(remains) }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(stop)
            })
        }
    }

    /** What to do with the rows chosen. */
    private val actions by lazy { LinearLayout(context).apply { setPadding(dp(12), dp(6), dp(12), dp(6)) } }
    private val note by lazy { TextView(context).apply { setText(R.string.from_phone); setPadding(dp(16), dp(8), dp(16), dp(8)); setBackgroundColor(themed(android.R.attr.textColorSecondary) and 0xFFFFFF or 0x1F000000) } }

    /** What is on the phone of each row of the page shown. */
    private var here = emptyMap<Told, OnPhone>()
    private val finding = HashSet<Told>()
    private var offered: Pair<Set<Told>, OnPhone?>? = null
    private val report by lazy { LinearLayout(context).apply { orientation = VERTICAL; pad(16) } }
    private val reportScroll by lazy { ScrollView(context).apply { addView(report) } }

    init {
        orientation = VERTICAL
        addView(note)
        addView(head)
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(reportScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(actions)
        addView(working)
        list.divider = null
        working.visibility = View.GONE
        list.adapter = rows
        list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> rows.placed() }
        list.setOnItemClickListener { _, _, position, _ ->
            val row = rows.items[position]
            if (pages.last().chosen.isNotEmpty()) {
                if (row is Row.Item) choose(row.told)
            } else when (row) {
                is Row.Item -> if (row.told.kind == Told.Kind.BARE) openBare(row.told) else open(Page(row.told, compares = row.told.kind == Told.Kind.SONG))
                is Row.Compare -> open(Page(row.of, compares = true))
                is Row.Text -> Unit
            }
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            val row = rows.items[position]
            (row is Row.Item && pages.last().of.kind != Told.Kind.TOP).also { if (it) choose((row as Row.Item).told) }
        }
        pages += Page(Told(Told.Kind.TOP, getString(R.string.report_title)), compares = false)
        show()
    }

    /** False when there is nothing to go back to. */
    fun back(): Boolean {
        if (pages.last().chosen.isNotEmpty()) {
            unchoose()
            return true
        }
        if (pages.size <= 1) return false
        pages.removeLast().screen?.leave()
        show()
        return true
    }

    private fun getString(id: Int, vararg with: Any?): String = resources.getString(id, *with)

    private fun openBare(of: Told) = open(Page(of, compares = false, BareView(activity, scope, ::openCover)))

    /** To look for a cover of this folder, until it has one. */
    private fun openCover(folder: String, sought: Sought) {
        lateinit var page: Page
        page = Page(Told(Told.Kind.BARE, ""), compares = false, CoverView(activity, scope, folder, sought) { if (pages.last() === page) back() })
        open(page)
    }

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
        here = emptyMap()
        for (at in childCount - 1 downTo 0) if (getChildAt(at) is ExplorePage) removeViewAt(at)
        if (page.screen != null) {
            for (view in listOf(note, head, list, reportScroll, actions, working)) view.visibility = View.GONE
            addView(page.screen, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
            return page.screen.tick()
        }
        head.visibility = View.VISIBLE
        actions.visibility = View.VISIBLE
        showHead()
        list.visibility = if (page.compares) View.GONE else View.VISIBLE
        reportScroll.visibility = if (page.compares) View.VISIBLE else View.GONE
        if (page.of.kind == Told.Kind.TOP) return place(page, page.rows ?: top())
        val kept = page.rows
        if (page.compares) report.show(getString(R.string.report_asking)) else if (kept != null) place(page, kept) else rows.show(listOf(Row.Text(getString(R.string.report_asking))))
        job = scope.launch {
            try {
                if (page.compares) {
                    tick()
                    compare(page.of)
                } else {
                    val answer = page.answer ?: ask(page)
                    val content = kept ?: content(page, answer).also { place(page, it) }
                    page.answer = answer
                    showHead()
                    tick()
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
        Row.Item(Told(Told.Kind.BARE, getString(R.string.bare))),
    )

    private suspend fun <T> nas(work: suspend (DsmClient) -> T): T =
        withContext(Dispatchers.IO) { SharedNas.call(context, work) }

    private class Timed(val answer: Answer, val milliseconds: Long) {
        val items get() = answer.items
    }

    private suspend fun ask(of: Told): Timed {
        val start = SystemClock.elapsedRealtime()
        return Timed(nas { NasReport.inside(it, of) }, SystemClock.elapsedRealtime() - start)
    }

    /** Of the NAS, or of the list on the phone without it. */
    private suspend fun ask(page: Page): Timed {
        // A folder from that list has no id.
        val known = page.of.kind != Told.Kind.FOLDER || page.of.path.isEmpty() || page.of.id.isNotEmpty()
        val cause = if (!known || SharedNas.cutOff(context)) null else try {
            return ask(page.of).also { page.local = false }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        val answer = NasLibrary.catalog(context)?.let { withContext(Dispatchers.Default) { NasReport.local(it, page.of) } }
            ?.takeIf { cause == null || it.items.isNotEmpty() } ?: throw cause ?: IOException(getString(R.string.no_network))
        page.local = true
        return Timed(answer, 0)
    }

    private fun content(page: Page, answer: Timed): List<Row> = buildList {
        answer.items.mapTo(this) { Row.Item(it) }
        if (!page.local) addAll(about(page.of, answer))
        else if (isEmpty()) add(Row.Text(getString(R.string.report_nothing)))
    }

    /** To tell where a problem is: after the list. */
    private fun about(of: Told, answer: Timed): List<Row> = buildList {
        add(Row.Text(summary(answer)))
        if (of.kind == Told.Kind.FOLDER) add(Row.Compare(of, getString(R.string.report_asking)))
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

    // -- What is on the phone, and what the user wants there.

    /** Shows again what may have changed on the phone. Every second or so. */
    suspend fun tick() {
        val page = pages.last()
        if (page.screen != null) return page.screen.tick()
        val status = PreloadJob.status(context)
        working.visibility = if (status == null) View.GONE else View.VISIBLE
        stop.visibility = if ((NasLibrary.preloads(context)?.left ?: 0) > 0) View.VISIBLE else View.GONE
        if (progress.text.toString() != status.orEmpty()) progress.text = status.orEmpty()
        val catalog = NasLibrary.catalog(context) ?: return
        val cache = NasLibrary.cache(context) ?: return
        if (page.songsOf !== catalog) {
            page.songsOf = catalog
            page.songs.clear()
        }
        val known = HashMap(page.songs)
        val shown = listOf(page.of) + page.rows.orEmpty().filterIsInstance<Row.Item>().map { it.told }
        var toGo = 0L
        val now = withContext(Dispatchers.Default) {
            for (told in shown) if (told !in known) songs(catalog, told)?.let { known[told] = it }
            // An album or a playlist that is open is what the list shows.
            if (page.of.kind == Told.Kind.ALBUM || page.of.kind == Told.Kind.PLAYLIST) known[page.of] = (shown - page.of).flatMap { known[it].orEmpty() }
            val list = NasLibrary.preloads(context)
            toGo = list?.let { OnPhone.of(it.songs().mapNotNull(catalog::song), cache, null).missing } ?: 0
            known.filterValues { it.isNotEmpty() }.mapValues { OnPhone.of(it.value, cache, list, PreloadJob.running?.current.orEmpty()) }
        }
        NasLibrary.preloads(context)?.let {
            bar.max = it.asked
            bar.progress = it.asked - it.left
            bar.visibility = if (it.left > 0) View.VISIBLE else View.GONE
            remains.visibility = bar.visibility
            remains.text = getString(R.string.preload_left, size(toGo))
        }
        if (pages.last() !== page || page.songsOf !== catalog) return
        for ((told, songs) in known) if (told !in page.songs || told == page.of) page.songs[told] = songs
        if (now == here) return
        here = now
        showHead()
        rows.refresh()
    }

    /** The songs of a row, from the list on the phone: no call for each row. Null when only the NAS can tell. */
    private fun songs(catalog: Catalog, of: Told): List<NasItem>? = when (of.kind) {
        Told.Kind.SONG -> listOfNotNull(catalog.song(of.id))
        Told.Kind.FOLDER -> if (of.path.isEmpty()) catalog.files else catalog.folderOf("${of.path}/x")?.let(catalog::within).orEmpty()
        Told.Kind.ALBUM -> catalog.album(of.title, of.albumArtist).ifEmpty { null }
        Told.Kind.ARTIST -> catalog.artist(of.title).ifEmpty { null }
        Told.Kind.PLAYLIST -> null
        Told.Kind.TOP, Told.Kind.ALBUMS, Told.Kind.ARTISTS, Told.Kind.PLAYLISTS, Told.Kind.BARE -> emptyList()
    }

    private suspend fun ask(catalog: Catalog, of: Told): List<NasItem> = songs(catalog, of)
        ?: nas { NasReport.inside(it, of) }.items.flatMap { ask(catalog, it) }.distinctBy(NasItem::key)

    /** For a row on the screen whose songs are not known from here. Once. */
    private fun findSongs(of: Told) {
        val page = pages.last()
        val catalog = page.songsOf ?: return
        if (of in page.songs || !finding.add(of)) return
        scope.launch {
            try {
                val songs = turns.withPermit { ask(catalog, of) }
                if (page.songsOf === catalog) page.songs[of] = songs
                tick()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Its mark stays away.
            }
        }
    }

    private fun choose(told: Told) {
        val chosen = pages.last().chosen
        if (!chosen.remove(told)) chosen += told
        showHead()
        rows.refresh()
    }

    private fun unchoose() {
        pages.last().chosen.clear()
        showHead()
        rows.refresh()
    }

    /** The songs of the rows chosen, or of the whole page. */
    private fun meant(page: Page) = page.chosen.ifEmpty { listOf(page.of) }.flatMap { page.songs[it].orEmpty() }.distinctBy(NasItem::key)

    /** About the page, or about the rows chosen in it. */
    private fun showHead() {
        val page = pages.last()
        val cache = NasLibrary.cache(context)
        val state = when {
            page.chosen.isEmpty() -> here[page.of]
            cache == null -> null
            else -> meant(page).takeIf { it.isNotEmpty() }?.let { OnPhone.of(it, cache, NasLibrary.preloads(context)) }
        }
        heading.text = if (page.chosen.isNotEmpty()) getString(R.string.chosen, page.chosen.size) else page.of.title.ifEmpty { getString(R.string.report_untitled) }
        cancel.visibility = if (page.chosen.isNotEmpty()) View.VISIBLE else View.GONE
        held.text = state?.let(::describe).orEmpty()
        held.visibility = if (state == null) View.GONE else View.VISIBLE
        held.append(if (state == null || state.songs == 1) "" else ", " + if (state.empty || state.full) size(state.bytes + state.missing) else getString(R.string.here_size, size(state.bytes), size(state.bytes + state.missing)))
        more.about(state, heading.text)
        art.show(page.of, state)
        if (state == null || page.chosen.isNotEmpty()) art.visibility = View.GONE
        if (page.chosen.isNotEmpty()) more.visibility = View.GONE
        note.visibility = if (page.local) View.VISIBLE else View.GONE
        val shown = if (page.chosen.isEmpty()) null else page.chosen.toSet() to state
        if (shown == offered) return
        offered = shown
        actions.removeAllViews()
        if (shown != null) for (choice in choices(heading.text, meant(page))) {
            actions.addView(button(choice) {}, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
    }

    private fun describe(state: OnPhone): String {
        val what = when {
            state.songs > 1 && state.whole == 0 -> getString(R.string.here_none, state.songs)
            state.songs > 1 -> getString(R.string.here_count, state.whole, state.songs)
            state.full -> getString(R.string.here_whole)
            state.empty -> getString(R.string.here_not)
            else -> getString(R.string.here_part, (state.part * 100).toInt())
        }
        return if (state.waiting == 0) what else if (state.songs == 1) if (state.empty && !state.running) getString(R.string.here_waits) else what else getString(R.string.here_wait, what, state.waiting)
    }

    private fun ring(onCover: Boolean = false) =
        RingView(context, themed(android.R.attr.colorAccent), themed(android.R.attr.textColorSecondary), themed(android.R.attr.colorBackground), onCover)

    /** What can be done with a row: the mark on its cover is too small for a finger. */
    private fun more() = ImageView(context).apply {
        setImageResource(R.drawable.ic_more)
        imageTintList = ColorStateList.valueOf(themed(android.R.attr.textColorSecondary))
        scaleType = ImageView.ScaleType.CENTER
        // Or the row could not be tapped any more.
        isFocusable = false
    }

    private fun ImageView.about(state: OnPhone?, name: CharSequence) {
        visibility = if (state == null) View.INVISIBLE else View.VISIBLE
        contentDescription = getString(R.string.more, name)
    }

    /** The cover of something, or a drawing of what it is, with its mark in the corner. */
    private inner class Art : FrameLayout(context) {
        private val picture = ImageView(context).apply { setBackgroundColor(tint(0x14)) }
        private val mark = ring(onCover = true)

        init {
            addView(picture, LayoutParams(dp(48), dp(48)))
            addView(mark, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END))
        }

        fun show(of: Told, state: OnPhone?, absent: Boolean = false) {
            visibility = View.VISIBLE
            val cover = chosenArt(of) ?: of.cover?.let { covers[it] }
            picture.imageTintList = if (cover == null) ColorStateList.valueOf(themed(android.R.attr.textColorSecondary) and 0xFFFFFF or 0x77000000) else null
            if (cover != null) picture.setImageBitmap(cover) else picture.setImageResource(drawing(of.kind))
            picture.alpha = if (absent) 0.4f else 1f
            mark.state = state
            mark.visibility = if (state == null) View.GONE else View.VISIBLE
            mark.contentDescription = state?.let(::describe)
            of.cover?.let { if (it !in covers && !pages.last().local) fetch(it) }
        }

        private fun drawing(kind: Told.Kind) = when (kind) {
            Told.Kind.ALBUM, Told.Kind.ALBUMS -> R.drawable.ic_album
            Told.Kind.ARTIST, Told.Kind.ARTISTS -> R.drawable.ic_artist
            Told.Kind.PLAYLIST, Told.Kind.PLAYLISTS -> R.drawable.ic_playlist
            Told.Kind.SONG -> R.drawable.ic_song
            Told.Kind.FOLDER, Told.Kind.TOP, Told.Kind.BARE -> R.drawable.ic_folder
        }
    }

    /** The covers that the user chose, by folder, as long as none changes. */
    private val chosenArts = HashMap<String, Bitmap?>()
    private var chosenOf = -1

    private fun chosenFolder(of: Told): String? = if (of.kind != Told.Kind.FOLDER || of.path.isEmpty()) null else idOf(of)

    private fun chosenArt(of: Told): Bitmap? {
        val chosen = NasLibrary.chosen(context) ?: return null
        val folder = chosenFolder(of) ?: return null
        if (chosenOf != chosen.version) {
            chosenOf = chosen.version
            chosenArts.clear()
        }
        if (folder in chosenArts) return chosenArts[folder]
        chosenArts[folder] = null
        val file = chosen.of(folder) ?: return null
        scope.launch {
            val art = withContext(Dispatchers.IO) { runCatching { Pictures.decode(file.readBytes(), 250) }.getOrNull() } ?: return@launch
            chosenArts[folder] = Bitmap.createScaledBitmap(art, dp(48), dp(48), true)
            showHead()
            rows.refresh()
        }
        return null
    }

    private fun fetch(cover: CoverOf) {
        if (!asking.add(cover)) return
        scope.launch {
            val result = try {
                val reply = turns.withPermit { cover(cover) }
                val bitmap = if (reply.mime == null) null else withContext(Dispatchers.Default) { Pictures.decode(reply.bytes) }
                bitmap?.let { Bitmap.createScaledBitmap(it, dp(48), dp(48), true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            covers[cover] = result
            showHead()
            rows.refresh()
        }
    }

    private fun themed(attribute: Int) = context.themed(attribute)

    private fun tint(alpha: Int) = context.tint(alpha)

    // -- What can be done with them.

    private fun act() {
        val page = pages.last()
        offer(heading.text, meant(page), page.of)
    }

    private class Choice(val text: String, val first: Boolean, val work: () -> Unit)

    /** What would change something for these [songs], with how much. */
    private fun choices(name: CharSequence, songs: List<NasItem>): List<Choice> = buildList {
        val cache = NasLibrary.cache(context) ?: return@buildList
        val list = NasLibrary.preloads(context) ?: return@buildList
        val state = OnPhone.of(songs, cache, list)
        val one = songs.size == 1
        val missing = state.songs - state.whole - state.waiting
        if (missing > 0) {
            val text = when {
                missing == 1 -> getString(R.string.preload_one, size(state.toAsk))
                else -> getString(R.string.preload_some, missing, size(state.toAsk))
            }
            add(Choice(text, first = true) { if (NasLibrary.above(context, songs) == null) preload(songs) else offer(name, songs) })
        }
        if (state.waiting > 0) {
            add(Choice(if (state.waiting == 1) getString(R.string.unwait_one) else getString(R.string.unwait_some, state.waiting), first = false) { change { list.remove(songs.map(NasItem::key)) } })
        }
        if (!state.empty) {
            val present = state.whole.takeIf { it > 0 } ?: songs.count { cache.here(it) != SongCache.Here.NOT }
            val text = if (present == 1) getString(R.string.clear_one, size(state.bytes)) else getString(R.string.clear_some, present, size(state.bytes))
            add(Choice(text, first = false) { if (one) clear(songs) else ask("$name: $text", getString(R.string.clear_ask)) { clear(songs) } })
        }
    }

    private fun preload(songs: List<NasItem>, before: () -> Unit = {}) = change {
        before()
        PreloadJob.add(context, songs)
    }

    /** What the user can do for a preload that would pass what is set in "Clean up above". */
    private fun decisions(above: Above, songs: List<NasItem>): List<Choice> = listOfNotNull(
        above.raise?.let { gb ->
            Choice(getString(R.string.above_raise, gb), first = true) {
                preload(songs) {
                    NasLibrary.Sync(context).limitGb = gb
                    AppLog.add("settings: cleans up above $gb GB, for a preload")
                }
            }
        },
        above.unused?.let { unused ->
            Choice(getString(R.string.above_clear, unused.names.size, size(unused.bytes)), first = above.raise == null) {
                preload(songs) {
                    NasLibrary.cache(context)?.clear(unused)
                    AppLog.add("cache: ${unused.names.size} unused songs cleared for a preload, ${unused.bytes / 1_000_000} MB")
                }
            }
        },
    )

    private fun button(choice: Choice, before: () -> Unit) = context.choice(choice.text, choice.first) { before(); choice.work() }

    /** For a folder that holds songs, and that Audio Station gives no cover for. */
    private fun coverChoices(of: Told?): List<Choice> {
        val folder = of?.let(::chosenFolder) ?: return emptyList()
        val songs = NasLibrary.catalog(context)?.songsIn(folder).orEmpty()
        val chosen = NasLibrary.chosen(context) ?: return emptyList()
        if (songs.isEmpty()) return emptyList()
        fun look(text: Int) = Choice(getString(text), first = false) { openCover(folder, Sought.of(folder.substringAfterLast('/'), songs)) }
        if (chosen.of(folder) != null) return listOf(
            look(R.string.cover_change),
            Choice(getString(R.string.cover_remove), first = false) {
                chosen.remove(folder)
                AppLog.add("covers: folder #${ScanStore.hash(folder)}: the one chosen is removed")
                showHead()
                rows.refresh()
            },
        )
        return if (of.cover in covers && covers[of.cover] == null) listOf(look(R.string.cover_find)) else emptyList()
    }

    /** The choices for [songs], from the bottom of the screen. */
    private fun offer(name: CharSequence, songs: List<NasItem>, of: Told? = null) {
        val cache = NasLibrary.cache(context) ?: return
        if (songs.isEmpty()) return
        val state = OnPhone.of(songs, cache, NasLibrary.preloads(context), PreloadJob.running?.current.orEmpty())
        val sheet = Dialog(context)
        val content = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(24))
            background = GradientDrawable().apply { setColor(themed(android.R.attr.colorBackground)); dp(16).toFloat().let { cornerRadii = floatArrayOf(it, it, it, it, 0f, 0f, 0f, 0f) } }
        }
        fun text(text: String, size: Float, strong: Boolean = false) = context.text(text, size, strong)
        content.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(text(name.toString(), 19f, strong = true))
                addView(text(describe(state) + if (state.empty) "" else ", ${size(state.bytes)}", 14f))
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(ring().apply { this.state = state; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO })
        })
        fun show(choices: List<Choice>) {
            for (choice in choices) content.addView(button(choice, sheet::dismiss), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        fun tell(text: String, size: Float, strong: Boolean = false) = content.addView(text(text, size, strong).apply { setPadding(0, dp(12), 0, 0) })
        val above = if (state.toAsk > 0) NasLibrary.above(context, songs) else null
        if (above == null) show(choices(name, songs) + coverChoices(of)) else {
            val limit = getString(R.string.sync_limit, (above.threshold / Above.GB).toInt())
            tell(if (above.total > above.threshold) getString(R.string.above, size(above.total), size(above.threshold)) else getString(R.string.above_phone, size(above.adds)), 15f, strong = true)
            content.addView(GaugeView(context, above, limit, themed(android.R.attr.colorAccent), themed(android.R.attr.textColorPrimary)), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            content.addView(LinearLayout(context).apply {
                addView(text(getString(R.string.above_here, size(above.used)), 14f), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(text(getString(R.string.above_adds, size(above.adds)), 14f))
            })
            show(decisions(above, songs))
            tell(
                listOfNotNull(
                    above.unused?.let { getString(R.string.above_unused, English.day(it.usedAt)) } ?: getString(R.string.above_not_enough),
                    if (above.raise == null) getString(R.string.above_no_room) else null,
                ).joinToString(" "), 14f,
            )
            // Not to preload, but to clear these songs or to take them off the list.
            show(choices(name, songs).filterNot(Choice::first) + coverChoices(of) + Choice(getString(R.string.cancel), first = false) {})
        }
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE)
        sheet.setContentView(ScrollView(context).apply { addView(content) })
        sheet.window?.run {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        sheet.show()
    }

    private fun size(bytes: Long) = English.size(context, bytes)

    /** The sound leaves, and does not come back by itself. */
    private fun clear(songs: List<NasItem>) = change {
        val cache = NasLibrary.cache(context) ?: return@change
        NasLibrary.preloads(context)?.remove(songs.map(NasItem::key))
        val before = cache.media.used
        songs.forEach(cache::clear)
        PreloadJob.seen()
        AppLog.add("cache: ${songs.size} songs cleared in Explore, ${(before - cache.media.used) / 1_000_000} MB")
    }

    private fun change(work: () -> Unit) {
        unchoose()
        scope.launch {
            withContext(Dispatchers.IO) { work() }
            tick()
        }
    }

    private fun ask(title: String, text: String, go: () -> Unit) {
        AlertDialog.Builder(context).setTitle(title).setMessage(text).setNegativeButton(R.string.cancel, null).setPositiveButton(R.string.clear) { _, _ -> go() }.show()
    }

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
        val bitmap = bytes?.let { Pictures.decode(it) }
        line("$name\n$about" + if (bitmap != null) ", ${bitmap.width} × ${bitmap.height}" else "")
        if (bitmap != null) report.addView(ImageView(context).apply { setImageBitmap(bitmap); contentDescription = name }, LinearLayout.LayoutParams(dp(160), dp(160)))
    }

    private fun LinearLayout.show(text: String) {
        removeAllViews()
        line(text)
    }

    private fun View.pad(by: Int) = setPadding(dp(by), dp(by), dp(by), dp(by))

    private fun dp(size: Int) = context.dp(size)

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
                setPadding(dp(16), dp(8), dp(4), dp(4))
                minimumHeight = dp(66)
                addView(Art(), LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginEnd = dp(8) })
                addView(LinearLayout(context).apply {
                    orientation = VERTICAL
                    addView(TextView(context).apply { textSize = 16f })
                    addView(TextView(context).apply { textSize = 14f })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(more(), LinearLayout.LayoutParams(dp(48), dp(48)))
                addView(CheckBox(context).apply { isClickable = false; isFocusable = false; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(48), dp(48)))
            }
            val page = pages.last()
            val item = items[position]
            val of = (item as? Row.Item)?.told
            val state = of?.let { here[it] }
            val choosing = page.chosen.isNotEmpty()
            (row.getChildAt(3) as CheckBox).apply {
                visibility = if (of != null && choosing) View.VISIBLE else View.GONE
                isChecked = of != null && of in page.chosen
                jumpDrawablesToCurrentState() // The row may have been of another song.
            }
            val texts = row.getChildAt(1) as LinearLayout
            val first = texts.getChildAt(0) as TextView
            val second = texts.getChildAt(1) as TextView
            first.text = when (item) {
                is Row.Text -> item.text
                is Row.Compare -> item.brief
                is Row.Item -> title(page, item.told)
            }
            first.textSize = if (of == null) 14f else 16f
            second.text = when (item) {
                is Row.Text -> ""
                is Row.Compare -> getString(R.string.report_compare)
                is Row.Item -> listOfNotNull(about(item.told), state?.takeIf { it.songs > 1 || it.waiting > 0 || !it.full && !it.empty }?.let(::describe)).joinToString(" · ")
            }
            second.visibility = if (second.text.isEmpty()) View.GONE else View.VISIBLE
            // Cannot be heard for now.
            val absent = page.local && state != null && state.empty
            first.setTextColor(themed(if (of == null || absent) android.R.attr.textColorSecondary else android.R.attr.textColorPrimary))
            (row.getChildAt(0) as Art).apply { if (of == null) visibility = View.GONE else show(of, state, absent) }
            (row.getChildAt(2) as ImageView).apply {
                about(state, first.text)
                if (of == null || choosing) visibility = View.GONE
                setOnClickListener { if (of != null) offer(first.text, page.songs[of].orEmpty(), of) }
            }
            row.setBackgroundColor(if (of != null && of in page.chosen) tint(0x1F) else 0)
            if (of != null && state == null) findSongs(of)
            return row
        }

        /** In a folder, the name of the file, as the players see it: the tags may say anything. */
        private fun title(page: Page, told: Told) =
            (if (told.kind == Told.Kind.SONG && page.of.kind == Told.Kind.FOLDER) told.name else told.title).ifEmpty { getString(R.string.report_untitled) }

        private fun about(told: Told): String? = when (told.kind) {
            // What the app looked for while the music played too.
            Told.Kind.BARE -> NasLibrary.bare(context)?.all?.count { it.state == BareFolders.State.FOUND }?.takeIf { it > 0 }
                ?.let { resources.getQuantityString(R.plurals.bare_found, it, it) }
            Told.Kind.ALBUM -> told.albumArtist.takeIf { it.isNotEmpty() && pages.last().of.kind != Told.Kind.ARTIST }
            else -> null
        }
    }

    private companion object {
        const val FOLDERS = "/"
        const val MAX_CALLS = 40
    }
}
