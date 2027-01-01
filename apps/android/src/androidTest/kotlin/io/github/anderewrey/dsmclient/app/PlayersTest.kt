// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * DSM Audio as a player sees it: another app, through Android, with mock-nas for the music. Each test is something that the
 * author did by hand on a phone, with Musicolet. No spaces in the names: Android 9 does not take them. The songs are those of `crates/mock-nas/src/music.rs`.
 */
class PlayersTest {
    @Before fun start() {
        Nas.works()
        Phone.logsIn()
        Nas.asked()
    }

    @After fun end() {
        TestPlayer.stops()
        Nas.works()
        Phone.airplaneMode(false)
    }

    @Test fun a_player_sees_the_folders_then_the_songs() {
        assertEquals(listOf("Long") + (1..10).map { "Song %02d.mp3".format(it) }, TestPlayer.list("/Songs"))
        assertEquals(listOf("Song 11.mp3", "Song 12.mp3"), TestPlayer.list("/Songs/Long"))
    }

    @Test fun every_byte_is_the_one_of_the_file() {
        val size = Nas.file(4).size.toLong()
        TestPlayer.reads(4, 0L to 1, 0L to 300_000, size - 5000 to 9000, 131_071L to 2, 700_000L to 131_072, 10L to 10, size to 100)
        TestPlayer.reads(1, 0L to Nas.file(1).size)
    }

    @Test fun the_tags_and_the_covers_are_read_whatever_their_size() {
        for ((song, cover) in listOf(1 to 0, 2 to 10_860, 3 to 181_794, 4 to 865_720)) {
            val tags = TestPlayer.tags(song)
            assertEquals("Song %02d".format(song), tags.title)
            assertEquals("Test artist", tags.artist)
            assertEquals(30, tags.seconds)
            assertEquals("cover of song $song", cover.toDouble(), tags.cover.toDouble(), 200.0)
        }
    }

    @Test fun once_prepared_a_scan_and_the_covers_take_nothing_from_the_NAS() {
        Phone.prepares()
        Phone.forgetsMemory()
        Nas.asked()
        for (song in 1..10) scan(song)
        // As Musicolet shows a cover.
        for (song in 1..10) TestPlayer.reads(song, 0L to 48 * 1024, Nas.file(song).size - 8192L to 8192)
        // As Android's own reader does. Not yet for the songs without a cover, or with a small one: it reads further than what is
        // prepared of them (docs/plan.md, "Automated tests of the app").
        for (song in listOf(3, 4, 6, 9)) assertTrue("song $song", TestPlayer.tags(song).cover > 0)
        val asked = Nas.asked()
        AppLog.add("RESULT once prepared, asked of the NAS: $asked")
        // While the phone is busy, just after it starts, the kernel now and then reads further ahead than what is prepared:
        // 2 songs in one run, 1 in another, none in some 14 others. A fault in what is prepared shows on more songs.
        assertTrue("$asked", asked.map { it.song }.distinct().size <= 2)
    }

    @Test fun a_song_played_is_kept_whole_and_plays_again_in_airplane_mode() {
        TestPlayer.plays(5)
        until("song 5 is whole", 30, TestPlayer::state) { Phone.keepsWhole(5) }
        TestPlayer.stops()
        val asked = Nas.asked()
        assertEquals("nothing is asked twice", asked.distinct(), asked)
        Phone.forgetsMemory()
        Nas.goesDown()
        Phone.airplaneMode(true)
        TestPlayer.reads(5, 0L to Nas.file(5).size)
        TestPlayer.plays(5, fromSecond = 24)
        TestPlayer.until("the end of the song") { "end 0" in it.told }
        assertEquals(listOf("opens 0", "start 0", "end 0"), TestPlayer.state().told)
    }

    @Test fun the_next_song_opens_before_the_end_and_follows() {
        TestPlayer.plays(1, 2, fromSecond = 22)
        TestPlayer.until("song 2 plays", 30) { it.song == 1 && it.position > 4000 }
        assertEquals(listOf("opens 0", "start 0", "opens 1", "end 0", "start 1"), TestPlayer.state().told)
    }

    @Test fun songs_opened_for_a_cover_are_not_downloaded_whole() {
        for (song in 1..3) TestPlayer.tags(song)
        Thread.sleep(4000)
        for (song in 1..3) assertFalse("song $song", Phone.keepsWhole(song))
        val bytes = Nas.asked().filter { it.song == "music_1" }.sumOf { it.last - it.first + 1 }
        assertTrue("$bytes bytes", bytes < Nas.file(1).size / 2)
    }

    @Test fun the_NAS_goes_away_while_a_song_plays_then_comes_back_the_player_sees_nothing() {
        Nas.works(delayMs = 700)
        TestPlayer.plays(11)
        TestPlayer.until("it plays") { it.position > 4000 }
        Nas.goesDown()
        Thread.sleep(12_000)
        Nas.works()
        val at = TestPlayer.state().position
        TestPlayer.until("it goes on", 40) { it.position > at + 15_000 }
        assertEquals(listOf("opens 0", "start 0"), TestPlayer.state().told)
    }

    @Test fun the_session_ends_while_a_song_plays_the_player_sees_nothing() {
        Nas.works(delayMs = 300)
        TestPlayer.plays(12)
        TestPlayer.until("it plays") { it.position > 2000 }
        Nas.endsSessions()
        until("song 12 is whole", 60, TestPlayer::state) { Phone.keepsWhole(12) }
        assertEquals(listOf("opens 0", "start 0"), TestPlayer.state().told)
    }

    /** What happens with the last two is what the author saw in Musicolet: a few seconds of sound, then nothing. */
    @Test fun in_airplane_mode_a_song_that_is_not_here_fails_as_the_user_chose() {
        Phone.prepares()
        scan(6) // Before that, a song is never opened without its sound.
        until("song 6 is known as scanned") { Phone.wasScanned(6) }
        Phone.forgetsMemory()
        Nas.goesDown()
        Phone.airplaneMode(true)

        Phone.answers(NasLibrary.Unread.REFUSE)
        assertTrue(TestPlayer.failure(6)!!.startsWith("FileNotFoundException"))
        TestPlayer.plays(6)
        assertEquals(listOf("opens 0", "refused 0"), TestPlayer.state().told)

        for (choice in listOf(NasLibrary.Unread.SILENT, NasLibrary.Unread.END, NasLibrary.Unread.ERROR)) {
            Phone.answers(choice)
            assertNull("$choice", TestPlayer.failure(6))
            TestPlayer.plays(6)
            TestPlayer.until("$choice ends the song", 40) { state -> state.told.any { it == "end 0" || it == "error 0" } }
            AppLog.add("RESULT $choice: ${TestPlayer.state()}")
        }
    }

    /** The reads of Musicolet for one song, from the logs of the app: the start, the end of the tag, the end, then four places. */
    private fun scan(song: Int) {
        val file = Nas.file(song)
        val tag = ScanAhead.tagSize(file)
        val size = file.size.toLong()
        val places = (1..4).map { (tag + (size - tag) * it / 5) / 4096 * 4096 to 32 * 1024 }
        TestPlayer.reads(song, 0L to 10, 0L to 16_384, tag / 4096 * 4096 to 8192, size - 128 to 128, *places.toTypedArray())
    }
}
