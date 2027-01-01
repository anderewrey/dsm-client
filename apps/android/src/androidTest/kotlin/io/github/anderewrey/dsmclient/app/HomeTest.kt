// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.MessageDigest

/** The screens of the app, and those of Android's own Files, touched as by a person. */
class HomeTest {
    @Before fun start() {
        Nas.works()
        Phone.logsIn()
    }

    @After fun end() {
        PreloadJob.cancel(app)
        Nas.works()
        Nas.password(null)
        Phone.airplaneMode(false)
        if (!Phone.onWifi) Phone.wifi(true)
        Phone.shell("input keyevent HOME")
    }

    private fun taps(text: Int) = Screen.taps(app.getString(text))

    private fun shows(text: Int, vararg with: Any) = Screen.shows(app.getString(text, *with))

    private fun opensSongsInExplore() {
        taps(R.string.explore)
        taps(R.string.report_folders)
        Screen.taps("Songs")
        Screen.shows("Song 01")
    }

    @Test fun opened_without_the_NAS_the_app_shows_the_list_of_the_phone_then_connects() {
        // As after a restart of the phone: nothing is open yet.
        SharedNas.forget(SharedNas.client!!)
        Nas.goesDown()
        Screen.opens()
        shows(R.string.away)
        opensSongsInExplore()
        taps(R.string.home)
        Nas.works()
        taps(R.string.retry)
        Screen.shows("Connected")
    }

    @Test fun a_login_refused_asks_for_the_password_on_Home_and_the_songs_stay() {
        Phone.preloads(5)
        Screen.opens()
        Screen.shows("Connected")
        Nas.password("another")
        Nas.endsSessions()
        TestPlayer.failure(1)
        shows(R.string.error_credentials)
        TestPlayer.reads(5, 0L to Nas.file(5).size)
        taps(R.string.password)
        Screen.types("another")
        taps(R.string.log_in)
        // This phone never gave a code for the screen.
        shows(R.string.error_otp)
        taps(R.string.otp)
        Screen.types("123456")
        taps(R.string.log_in)
        Screen.shows("Connected")
        assertTrue(Phone.keepsWhole(5))
        TestPlayer.reads(1, 0L to 300_000)
    }

    @Test fun a_NAS_without_its_songs_empties_nothing_until_the_user_takes_the_new_list() {
        Phone.preloads(5)
        val song = Phone.item(5)
        Screen.opens()
        Screen.shows("Connected")
        Nas.losesItsSongs()
        runBlocking { NasLibrary.update(app) }
        shows(R.string.doubt, 0, 12)
        assertEquals(11, TestPlayer.list("/Songs").size)
        TestPlayer.reads(5, 0L to Nas.file(5).size)
        taps(R.string.doubt_accept)
        until("the songs leave") { NasLibrary.catalog(app)!!.files.isEmpty() && !NasLibrary.media(app)!!.hasWhole(song) }
    }

    @Test fun a_preload_asked_in_Explore_waits_for_Wi_Fi_until_Settings_allows_mobile_data() {
        Phone.wifi(false)
        Screen.opens()
        opensSongsInExplore()
        Screen.taps(Regex("Song 05.*: preload or clear"))
        Screen.taps(Regex("Preload, .*"))
        shows(R.string.preload_wifi, 1)
        Thread.sleep(3000)
        assertFalse(Phone.keepsWhole(5))
        taps(R.string.settings)
        taps(R.string.sync_wifi)
        until("the song is whole", 60, { PreloadJob.status(app) }) { Phone.keepsWhole(5) }
        assertFalse("still on mobile data", Phone.onWifi)
    }

    @Test fun whole_songs_are_copied_with_Files_in_airplane_mode_under_their_names_and_folders() {
        Phone.shell("rm -rf /sdcard/Download/Long '/sdcard/Download/Song 05.mp3'")
        Phone.preloads(5, 11, 12)
        Nas.goesDown()
        Phone.airplaneMode(true)
        Phone.shell("am start -W -a android.intent.action.VIEW -t vnd.android.document/root -d content://${app.packageName}.nas/root/nas")
        Screen.taps("Songs")
        Screen.taps("Long", long = true)
        Screen.shows("1 selected")
        Screen.taps("Song 05.mp3")
        Screen.taps("More options")
        Screen.taps(Regex("Copy to.*"))
        Screen.taps("Show roots")
        Screen.taps("Downloads")
        Screen.taps(Regex("Copy", RegexOption.IGNORE_CASE))
        for ((song, path) in listOf(5 to "Song 05.mp3", 11 to "Long/Song 11.mp3", 12 to "Long/Song 12.mp3")) {
            val right = MessageDigest.getInstance("MD5").digest(Nas.file(song)).joinToString("") { "%02x".format(it) }
            until("$path is copied", 60, { Screen.texts() }) { Phone.shell("md5sum '/sdcard/Download/$path'").startsWith(right) }
        }
    }
}
