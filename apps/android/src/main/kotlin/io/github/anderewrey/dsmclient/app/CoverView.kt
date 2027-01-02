// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.anderewrey.dsmclient.app.NasLibrary.coverFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Looks on the web for the cover of a [folder], where the user chooses. When nothing fits, an image comes from the phone or from the
 * browser, through [PictureActivity].
 */
@SuppressLint("ViewConstructor")
class CoverView(private val activity: Activity, private val scope: CoroutineScope, private val folder: String, sought: Sought, private val done: () -> Unit) : ExplorePage(activity) {
    private val album = field(R.string.cover_album, sought.name)
    private val artist = field(R.string.cover_artist, sought.artist)
    private val status = context.text("", 14f)
    private val grid = LinearLayout(context).apply { orientation = VERTICAL }
    private val use = context.choice(getString(R.string.cover_use), first = true) { use() }
    private val none = context.choice(getString(R.string.cover_none), first = false) { elsewhere(getString(R.string.cover_or)) }
    private val others = LinearLayout(context).apply { orientation = VERTICAL }
    private val cells = HashMap<Found, View>()
    /** As they came from the web. */
    private val images = HashMap<Found, ByteArray>()
    private var chosen: Found? = null
    private var job: Job? = null
    private val before = NasLibrary.chosen(context)?.approvedAt(folder)

    init {
        orientation = VERTICAL
        val all = LinearLayout(context).apply { orientation = VERTICAL; dp(16).let { setPadding(it, dp(8), it, it) } }
        addView(ScrollView(context).apply { addView(all) }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        all.addView(context.text(getString(R.string.cover_for, folder.substringAfterLast('/')), 20f, strong = true))
        all.addView(album)
        all.addView(artist)
        for (view in listOf(context.choice(getString(R.string.cover_search), first = false) { search() }, status, grid, use, none, others)) all.addView(view)
        all.addView(context.text(getString(R.string.cover_source), 14f).apply { setPadding(0, dp(12), 0, 0) })
        others.addView(context.choice(getString(R.string.cover_phone), first = false) { fromPhone() })
        others.addView(context.choice(getString(R.string.cover_browser), first = false) { fromBrowser() })
        others.addView(context.text(getString(R.string.cover_share, getString(R.string.app_name)), 14f))
        search()
    }

    private fun field(name: Int, value: String) = EditText(context).apply {
        hint = getString(name)
        setText(value)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        setOnEditorActionListener { _, _, _ -> search(); true }
    }

    private fun sought() = Sought(album.text.toString().trim(), artist.text.toString().trim())

    private fun show(text: String, found: Boolean, elsewhere: Boolean) {
        status.text = text
        status.shown = text.isNotEmpty()
        for (view in listOf(grid, use, none)) view.shown = found
        others.shown = elsewhere
    }

    private fun elsewhere(text: String) = show(text, found = false, elsewhere = true)

    private fun search() {
        val sought = sought()
        job?.cancel()
        cells.clear()
        grid.removeAllViews()
        choose(null)
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
        show(getString(R.string.cover_searching), found = false, elsewhere = false)
        job = scope.launch {
            try {
                val web = NasCovers.web(context)
                val found = withContext(Dispatchers.IO) { web.search(sought, first = true) }
                // Only those with an image, in their order.
                val images = coroutineScope {
                    found.map { async(Dispatchers.IO) { web.image(it, 250)?.let { bytes -> Pictures.decode(bytes, 500)?.let { image -> bytes to image } } } }.awaitAll()
                }
                val shown = found.zip(images).mapNotNull { (one, got) -> got?.let { one to it } }
                for ((one, got) in shown) this@CoverView.images[one] = got.first
                if (shown.isEmpty()) return@launch elsewhere(getString(R.string.cover_nothing))
                for (pair in shown.chunked(2)) grid.addView(LinearLayout(context).apply {
                    for ((one, image) in pair) addView(cell(one, image.second), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    if (pair.size == 1) addView(View(context), LayoutParams(0, 1, 1f))
                })
                show("", found = true, elsewhere = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e)
            }
        }
    }

    private fun failed(e: Exception) {
        AppLog.add("covers: web, ${e::class.simpleName} ${(e as? IOException)?.message?.takeIf { "MusicBrainz" in it || "Cover Art" in it }.orEmpty()}")
        elsewhere(getString(if (SharedNas.cutOff(context)) R.string.cover_offline else R.string.cover_failed))
    }

    private fun cell(one: Found, image: android.graphics.Bitmap) = LinearLayout(context).apply {
        orientation = VERTICAL
        dp(6).let { setPadding(it, it, it, it) }
        val about = listOf(one.artist, one.year).filter { it.isNotEmpty() }.joinToString(", ")
        addView(ImageView(context).apply { setImageBitmap(image); adjustViewBounds = true }, LayoutParams(dp(120), dp(120)))
        addView(context.text(one.title, 14f, strong = true))
        addView(context.text(about, 14f))
        contentDescription = "${one.title}, $about"
        setOnClickListener { choose(one) }
        cells[one] = this
    }

    private fun choose(one: Found?) {
        chosen = one
        for ((found, cell) in cells) {
            cell.isSelected = found == one
            cell.setBackgroundColor(if (found == one) context.tint(0x33) else 0)
        }
        use.isEnabled = one != null
        use.alpha = if (one != null) 1f else 0.5f
    }

    private fun use() {
        val one = chosen ?: return
        val covers = NasLibrary.chosen(context) ?: return
        show(getString(R.string.cover_saving), found = false, elsewhere = false)
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) { covers.keepSmall(folder, Pictures.jpeg(images.getValue(one)), one) }
                NasLibrary.enlargeCovers(context)
                AppLog.add("covers: folder #${ScanStore.hash(folder)}: chosen on the web")
                tick()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed(e)
                show(status.text.toString(), found = true, elsewhere = false)
            }
        }
    }

    private fun fromPhone() {
        context.coverFor = folder
        activity.startActivity(Intent(activity, PictureActivity::class.java))
    }

    private fun fromBrowser() {
        context.coverFor = folder
        val words = sought().run { "$artist $name" }.trim()
        val page = Uri.parse("https://duckduckgo.com/").buildUpon().appendQueryParameter("q", words).appendQueryParameter("iax", "images").appendQueryParameter("ia", "images").build()
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, page))
        } catch (e: ActivityNotFoundException) {
            elsewhere(getString(R.string.cover_no_browser))
        }
    }

    /** Over once the folder has a new cover, from here or from [PictureActivity]. */
    override fun tick() {
        val covers = NasLibrary.chosen(context) ?: return
        if (covers.approvedAt(folder).let { it != null && it != before }) done()
    }

    override fun leave() {
        job?.cancel()
    }
}
