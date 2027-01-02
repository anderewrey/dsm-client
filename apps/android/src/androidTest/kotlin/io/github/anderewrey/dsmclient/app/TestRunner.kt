// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import okhttp3.OkHttpClient
import org.junit.internal.TextListener
import org.junit.runner.Description
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.manipulation.Filter
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream

/**
 * Runs the tests of the emulator, started by `emulator/test.sh`. Of its arguments, `nas` is the address of mock-nas, and
 * `test`, if there, a part of the names of the tests to run.
 */
class TestRunner : Instrumentation() {
    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        current = this
        Companion.arguments = arguments
        start()
    }

    override fun onStart() {
        NasCovers.web = noWeb
        val report = ByteArrayOutputStream()
        val core = JUnitCore()
        core.addListener(TextListener(PrintStream(report)))
        core.addListener(object : RunListener() {
            private var failed = false

            override fun testStarted(test: Description) {
                failed = false
                AppLog.add("TEST ${test.methodName}")
            }

            override fun testFailure(failure: Failure) {
                failed = true
                AppLog.add("TEST FAILED: ${failure.message}")
            }

            override fun testFinished(test: Description) =
                sendStatus(0, Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "\n${if (failed) "FAILED" else "ok    "}  ${test.methodName.replace('_', ' ')}") })
        })
        val wanted = arguments.getString("test").orEmpty()
        val filter = object : Filter() {
            override fun describe() = "named like $wanted"
            override fun shouldRun(test: Description) = test.isSuite || wanted in test.methodName
        }
        val result = core.run(Request.classes(PlayersTest::class.java, HomeTest::class.java, CoversTest::class.java, NetworkTest::class.java, LargeTest::class.java).filterWith(filter))
        finish(
            if (result.wasSuccessful()) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "\n$report") },
        )
    }

    companion object {
        lateinit var current: TestRunner
        lateinit var arguments: Bundle

        /** To look at, in the report and in the log. */
        fun tells(result: String) {
            AppLog.add("RESULT $result")
            current.sendStatus(0, Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "\n        $result") })
        }

        /** Songs that play have a cover looked for: the tests send nothing to the real one. */
        val noWeb = WebCovers(OkHttpClient.Builder().addInterceptor { throw IOException("not in a test") }.build(), "test")
    }
}
