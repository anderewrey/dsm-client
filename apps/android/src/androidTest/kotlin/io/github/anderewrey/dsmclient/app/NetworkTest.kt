// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.os.SystemClock
import io.github.anderewrey.dsmclient.Route
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The phone leaves home and comes back: from Wi-Fi to mobile data, with a NAS that has an address at home, which says nothing
 * elsewhere, and another one that answers everywhere.
 */
class NetworkTest {
    private val route get() = SharedNas.client?.route()

    @Before fun start() {
        Nas.works()
        if (!Phone.onWifi) Phone.wifi(true)
        Phone.logsIn(twoAddresses = true)
        until("the address at home is used", 20, { route }) { route == Route.LAN }
        Nas.asked()
    }

    @After fun end() {
        TestPlayer.stops()
        PreloadJob.cancel(app)
        Nas.works()
        if (!Phone.onWifi) Phone.wifi(true)
    }

    @Test fun a_song_goes_on_when_the_phone_leaves_Wi_Fi_then_comes_back() {
        Nas.works(delayMs = 700)
        TestPlayer.plays(11)
        TestPlayer.until("it plays") { it.position > 4000 }
        for (wifi in listOf(false, true)) {
            Phone.wifi(wifi)
            Nas.asked()
            val at = TestPlayer.state().position
            TestPlayer.until("it goes on, Wi-Fi $wifi", 50) { it.position > at + 25_000 }
            AppLog.add("RESULT song, Wi-Fi $wifi: by $route, asked ${Nas.asked().size} parts, ${TestPlayer.state()}")
        }
        assertEquals(listOf("opens 0", "start 0"), TestPlayer.state().told)
    }

    @Test fun a_song_opened_just_after_the_change_does_not_wait_long() {
        for ((song, wifi) in listOf(1 to false, 2 to true)) {
            Phone.wifi(wifi)
            // The time to take the phone out and choose a song.
            Thread.sleep(3000)
            val start = SystemClock.elapsedRealtime()
            TestPlayer.reads(song, 0L to 300_000)
            val ms = SystemClock.elapsedRealtime() - start
            AppLog.add("RESULT song opened, Wi-Fi $wifi: $ms ms, by $route")
            assertTrue("$ms ms", ms < 2000)
        }
    }

    @Test fun the_address_in_use_is_the_right_one_after_each_change() {
        for ((wifi, wanted) in listOf(false to Route.DIRECT, true to Route.LAN)) {
            Phone.wifi(wifi)
            // By itself: nothing else asks the NAS for anything.
            until("the address is $wanted", 15, { route }) { route == wanted }
            val before = Phone.log().size
            // Opened anew: a screen that was only hidden tells nothing again.
            Phone.shell("am start -W --activity-clear-task -n ${app.packageName}/${MainActivity::class.java.name}")
            until("the screen tells the address", 20, { Phone.log().drop(before) }) { Phone.log().drop(before).any { "connected by" in it } }
            val told = Phone.log().drop(before).last { "connected by" in it }.substringAfter("connected by ")
            AppLog.add("RESULT address, Wi-Fi $wifi: told $told, then $route")
            Phone.shell("input keyevent HOME")
            assertEquals("$wanted", told)
        }
    }

    @Test fun a_login_is_not_taken_for_refused_when_the_network_changes_or_a_player_asks_before_its_end() {
        Phone.logsIn(twoAddresses = true) {
            Phone.wifi(false)
            assertTrue("no session yet", runCatching { SharedNas.answers(app) }.isFailure)
            Thread.sleep(1000) // What the change of network starts is over.
        }
        assertEquals(null, SharedNas.refusal)
        TestPlayer.reads(1, 0L to 300_000)
    }

    @Test fun preload_stops_on_mobile_data_and_goes_on_at_home() {
        Nas.works(delayMs = 8000) // Four songs at once, each in one request: still at it when the network changes.
        PreloadJob.add(app, (1..12).map(Phone::item))
        until("one song is whole", 60, { PreloadJob.status(app) }) { Phone.keepsWhole(1) }
        Phone.wifi(false)
        until("it stops", 20, { PreloadJob.status(app) }) { PreloadJob.running == null }
        Nas.asked()
        Thread.sleep(5000)
        assertEquals("nothing on mobile data", emptyList<Nas.Asked>(), Nas.asked())
        val left = NasLibrary.preloads(app)!!.left
        assertTrue("$left left", left > 0)
        assertEquals(app.getString(R.string.preload_wifi, left), PreloadJob.status(app))
        Nas.works()
        Phone.wifi(true)
        until("all are whole", 90, { PreloadJob.status(app) }) { (1..12).all(Phone::keepsWhole) }
    }

    /** As when songs are chosen just as the app connects: each start may meet the one before at any moment. */
    @Test fun a_preload_asked_for_again_while_it_starts_comes_to_its_end() {
        for (song in 1..8) {
            PreloadJob.add(app, listOf(Phone.item(song)))
            repeat(5) {
                Thread.sleep(song * 7L)
                PreloadJob.start(app)
            }
        }
        until("all are whole", 40, { PreloadJob.status(app) }) { (1..8).all(Phone::keepsWhole) }
        until("none runs", 10, { PreloadJob.status(app) }) { !PreloadJob.active }
    }

    @Test fun preload_goes_on_over_mobile_data_if_the_user_allows_it() {
        NasLibrary.Sync(app).wifiOnly = false
        Nas.works(delayMs = 8000) // Four songs at once, each in one request: still at it when the network changes.
        PreloadJob.add(app, (1..12).map(Phone::item))
        until("one song is whole", 60, { PreloadJob.status(app) }) { Phone.keepsWhole(1) }
        Phone.wifi(false)
        Nas.works()
        until("all are whole", 120, { PreloadJob.status(app) }) { (1..12).all(Phone::keepsWhole) }
        assertTrue("still on mobile data", !Phone.onWifi)
    }
}
