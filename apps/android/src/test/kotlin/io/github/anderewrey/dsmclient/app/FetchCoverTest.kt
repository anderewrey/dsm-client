// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class FetchCoverTest {
    @get:Rule val nas = MockWebServer()

    private var sid = "dead"
    private var checks = 0
    private val image = Buffer().write(byteArrayOf(-1, -40, -1, 3))

    private fun fetch(renews: Boolean): CoverReply = runBlocking {
        nas.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.requestUrl!!.queryParameter("_sid")) {
                "alive" -> MockResponse().setBody(image.clone())
                "none" -> MockResponse().setResponseCode(404).setBody("<html></html>")
                else -> MockResponse().setBody("""{"error":{"code":105},"success":false}""")
            }
        }
        fetchCover(OkHttpClient(), { nas.url("/cover?_sid=$sid").toString() }) { checks++; if (renews) sid = "alive" }
    }

    @Test fun `asks again once the session is renewed`() {
        assertEquals("image/jpeg", fetch(renews = true).mime)
        assertEquals(1 to 2, checks to nas.requestCount)
    }

    @Test fun `a missing permission is told, without another try`() {
        assertNull(fetch(renews = false).mime)
        assertEquals(1 to 1, checks to nas.requestCount)
    }

    @Test fun `asks again when the NAS was lost`() = runBlocking {
        nas.enqueue(MockResponse().setBody(image.clone()))
        var found = false
        // What dsm-client throws then is not an IOException.
        val url = { if (found) nas.url("/cover").toString() else throw IllegalStateException("lost") }
        assertEquals("image/jpeg", fetchCover(OkHttpClient(), url) { found = true }.mime)
    }

    @Test fun `an error of the NAS is not no cover`() {
        for (status in listOf(500, 502, 503)) {
            nas.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(status).setBody("<html></html>")
            }
            assertThrows("$status", IOException::class.java) {
                runBlocking { fetchCover(OkHttpClient(), { nas.url("/cover").toString() }) {} }
            }
        }
    }

    @Test fun `no cover is an answer`() {
        sid = "none"
        assertEquals(404, fetch(renews = true).status)
        assertEquals(0 to 1, checks to nas.requestCount)
    }
}
