// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Activity
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.After
import org.junit.Before
import org.junit.Test

/** The screen itself, opened when the NAS does not answer. */
class HomeTest {
    private lateinit var screen: Activity

    @Before fun start() {
        Nas.works()
        Phone.logsIn()
    }

    @After fun end() {
        Nas.works()
        onScreen { screen.finish() }
    }

    private fun <T> onScreen(work: () -> T): T {
        var result: Result<T>? = null
        TestRunner.current.runOnMainSync { result = runCatching(work) }
        return result!!.getOrThrow()
    }

    private fun texts(view: View = screen.window.decorView): List<String> = when {
        !view.isShown -> emptyList()
        view is TextView -> listOf(view.text.toString())
        view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun shows(text: String) = until("the screen shows $text", 30, { onScreen { texts() } }) { onScreen { texts().any { text in it } } }

    private fun press(id: Int) = onScreen { screen.findViewById<View>(id).performClick() }

    @Test fun opened_without_the_NAS_the_app_shows_the_list_of_the_phone_then_connects() {
        // As after a restart of the phone: nothing is open yet.
        SharedNas.forget(SharedNas.client!!)
        Nas.goesDown()
        screen = TestRunner.current.startActivitySync(
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        shows(app.getString(R.string.away))
        press(R.id.tab_explore)
        shows(app.getString(R.string.report_folders))
        onScreen { screen.findViewById<ViewGroup>(R.id.explore).run { lists(this).first().run { performItemClick(null, 1, 1) } } }
        shows("Songs")
        press(R.id.tab_home)
        Nas.works()
        press(R.id.retry)
        shows("Connected")
    }

    private fun lists(view: View): List<android.widget.ListView> = when (view) {
        is android.widget.ListView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { lists(view.getChildAt(it)) }
        else -> emptyList()
    }
}
