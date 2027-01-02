// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Covers that the user chooses for a folder without one, up to the other app that shows them. The web is in the test itself. */
class CoversTest {
    private val long = "/Songs/Long"
    private val kept get() = NasLibrary.chosen(app)!!.of(long)?.readBytes()

    private fun image(color: Int, side: Int): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private val web = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        val body = if (url.host == "musicbrainz.org") """{"release-groups":[{"id":"one","title":"Test album","first-release-date":"1999-01-02","artist-credit":[{"name":"Test artist"}]}]}""".toByteArray()
        else image(Color.BLUE, url.pathSegments.last().substringAfter('-').toInt())
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("").body(body.toResponseBody("x/y".toMediaType())).build()
    }.build()

    @Before fun start() {
        Nas.works()
        Phone.logsIn()
        forget()
        NasCovers.web = WebCovers(web, "test")
    }

    @After fun end() {
        Nas.works()
        forget()
        NasCovers.web = TestRunner.noWeb
        Phone.shell("input keyevent HOME")
    }

    /** The covers chosen, and those removed for good. */
    private fun forget() = app.noBackupFilesDir.resolve("chosen-covers").deleteRecursively()

    private fun taps(text: Int) = Screen.taps(app.getString(text))

    @Test fun a_cover_found_on_the_web_reaches_the_player_in_airplane_mode_too() {
        assertEquals(null, TestPlayer.cover(long))
        Screen.opens()
        Screen.shows("Connected")
        taps(R.string.explore)
        taps(R.string.report_folders)
        Screen.taps("Songs")
        Screen.shows("Song 01")
        Thread.sleep(2000) // The answer about the cover of the folder.
        Screen.taps("Long: preload or clear")
        taps(R.string.cover_find)
        Screen.taps("Test album, Test artist, 1999")
        taps(R.string.cover_use)
        until("the cover is kept") { kept != null }
        until("the large one takes its place", 20) { NasLibrary.chosen(app)!!.small().isEmpty() }
        Screen.shows("Song 01")
        assertEquals(kept!!.size, TestPlayer.cover(long))
        Phone.airplaneMode(true)
        try {
            assertEquals(kept!!.size, TestPlayer.cover(long))
        } finally {
            Phone.airplaneMode(false)
        }
    }

    @Test fun a_song_that_plays_gets_a_cover_from_the_web_by_itself() {
        // Neither its folder nor its first song has an image. A new login forgets what was known.
        Nas.losesItsCovers()
        Phone.logsIn()
        TestPlayer.tags(1)
        Thread.sleep(2000)
        assertEquals("nothing for a scan", emptyList<Any>(), NasLibrary.bare(app)!!.all)
        TestPlayer.plays(1)
        try {
            until("the player finds a cover", 40) { TestPlayer.cover("/Songs") != null }
            until("the large one takes its place", 20) { !NasLibrary.chosen(app)!!.isSmall("/Songs") }
            TestPlayer.until("the music goes on") { it.plays && it.position > 6000 }
        } finally {
            TestPlayer.stops()
        }
        assertEquals(NasLibrary.chosen(app)!!.of("/Songs")!!.length().toInt(), TestPlayer.cover("/Songs"))
        assertEquals("it waits for a yes", listOf("/Songs"), NasLibrary.bare(app)!!.all.map { it.folder })
    }

    @Test fun an_image_shared_by_another_app_reaches_the_player() {
        with(NasLibrary) { app.coverFor = long }
        val images = app.contentResolver
        val uri: Uri = images.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "cover-test.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        })!!
        try {
            images.openOutputStream(uri)!!.use { it.write(image(Color.RED, 600)) }
            // As Android's share sheet does: by the kind of the image, not by the name of the screen.
            app.startActivity(
                Intent(Intent.ACTION_SEND).setType("image/png").setPackage(app.packageName).putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
            Screen.shows("Cover for Long")
            assertEquals(null, kept)
            taps(R.string.cover_use)
            until("the cover is kept") { kept != null }
            assertEquals(kept!!.size, TestPlayer.cover(long))
        } finally {
            images.delete(uri, null, null)
        }
    }
}
