// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import io.github.anderewrey.dsmclient.app.NasLibrary.coverFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Takes an image for the folder chosen just before in [CoverView], once the user has seen it: one that another app shares, or, opened
 * without any, one picked on this phone.
 */
class PictureActivity : Activity(), CoroutineScope by MainScope() {
    private lateinit var content: LinearLayout
    private var from: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; dp(16).let { setPadding(it, it, it, it) } }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(content) })
        from = savedInstanceState?.getString("from")?.let(Uri::parse) ?: if (intent.action == Intent.ACTION_SEND) shared() else null
        when {
            intent.action == Intent.ACTION_SEND || from != null -> show()
            savedInstanceState == null -> try {
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 0)
            } catch (e: ActivityNotFoundException) {
                tell(R.string.picture_failed)
            }
        }
    }

    private fun shared(): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("from", from?.toString())
    }

    @Deprecated("Without AndroidX")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        from = data?.data
        if (from == null) finish() else show()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancel()
    }

    private fun show() {
        launch {
            val folder = withContext(Dispatchers.IO) { coverFor } ?: return@launch tell(R.string.picture_for_none)
            val jpeg = try {
                withContext(Dispatchers.IO) { Pictures.jpeg(read(from)) }
            } catch (e: Exception) {
                AppLog.add("covers: image not read, ${e::class.simpleName}")
                return@launch tell(R.string.picture_failed)
            }
            val image = withContext(Dispatchers.Default) { Pictures.decode(jpeg) }
            content.removeAllViews()
            content.addView(text(getString(R.string.cover_for, folder.substringAfterLast('/')), 20f, strong = true))
            content.addView(
                ImageView(this@PictureActivity).apply { setImageBitmap(image); adjustViewBounds = true; contentDescription = getString(R.string.picture) },
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(280)).apply { setMargins(0, dp(16), 0, dp(16)) },
            )
            content.addView(choice(getString(R.string.cover_use), first = true) { use(folder, jpeg) })
            content.addView(choice(getString(R.string.cancel), first = false) { finish() })
        }
    }

    /** What another app has the right to give: never a file of this app. */
    private fun read(from: Uri?): ByteArray {
        if (from?.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("not from another app")
        return contentResolver.openInputStream(from)?.use(Pictures::read) ?: throw IOException("nothing")
    }

    private fun use(folder: String, jpeg: ByteArray) {
        launch {
            try {
                withContext(Dispatchers.IO) {
                    (NasLibrary.chosen(this@PictureActivity) ?: throw IOException("logged out")).keep(folder, jpeg)
                    coverFor = null
                }
            } catch (e: IOException) {
                return@launch tell(R.string.picture_failed)
            }
            AppLog.add("covers: folder #${ScanStore.hash(folder)}: image chosen by the user")
            // Back to where the user was, from the browser too.
            startActivity(Intent(this@PictureActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
        }
    }

    private fun tell(text: Int) {
        content.removeAllViews()
        content.addView(text(getString(text), 16f))
        content.addView(choice(getString(R.string.cancel), first = false) { finish() }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.visibility = View.VISIBLE
    }
}
