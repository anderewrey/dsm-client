// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class SpeedTestTest {
    @get:Rule val nas = MockWebServer()

    private val now = AtomicInteger()
    private val most = AtomicInteger()
    private val ranges = ConcurrentLinkedQueue<String>()
    private val logs = ConcurrentLinkedQueue<String>()
    @Volatile private var alive = true

    private fun test(stepMs: Long = 400, stepBytes: Long = Long.MAX_VALUE): SpeedTest {
        nas.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!alive) return MockResponse().setBody("""{"error":{"code":105},"success":false}""")
                val range = request.getHeader("Range")!!.removePrefix("bytes=")
                ranges += range
                val count = now.incrementAndGet()
                most.updateAndGet { maxOf(it, count) }
                Thread.sleep(20)
                now.decrementAndGet()
                val first = range.substringBefore('-').toLong()
                val last = minOf(range.substringAfter('-').toLongOrNull() ?: Long.MAX_VALUE, SIZE - 1)
                return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $first-$last/$SIZE")
                    .setBody(Buffer().write(ByteArray((last - first + 1).toInt())))
            }
        }
        return SpeedTest(OkHttpClient(), List(5) { "song$it" }, { logs += it }, stepMs, stepBytes, partBytes = 1000) { nas.url("/$it").toString() }
    }

    @Test fun `downloads as many songs at once as the step tells`() {
        for (count in listOf(1, 4)) {
            most.set(0)
            val result = test().run(listOf(SpeedTest.Step(count))).single()
            assertEquals(count, most.get())
            assertEquals(0, result.failed)
            assertTrue("$result", result.bytes > 0 && result.firstMs >= 20)
        }
    }

    @Test fun `asks for parts, or for the whole song`() {
        test().run(listOf(SpeedTest.Step(1)))
        assertEquals(listOf("0-0", "0-999", "1000-1999", "2000-2999", "0-999"), ranges.take(5))
        ranges.clear()
        test().run(listOf(SpeedTest.Step(1, whole = true)))
        assertEquals(listOf("0-0", "0-", "0-"), ranges.take(3))
    }

    @Test fun `a step ends once it has enough`() {
        val start = System.nanoTime()
        val result = test(stepMs = 20_000, stepBytes = 5000).run(listOf(SpeedTest.Step(2))).single()
        assertTrue("$result", result.bytes in 5000..10_000)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 10_000)
    }

    @Test fun `an ended session is a failure, and the step ends`() {
        alive = false
        val result = test(stepMs = 20_000).run(listOf(SpeedTest.Step(1))).single()
        assertEquals(0L to 5, result.bytes to result.failed)
        assertTrue(result.ms < 10_000)
        assertTrue(logs.none { "http://" in it })
    }

    @Test fun `stops at once`() {
        val test = test(stepMs = 20_000)
        val start = System.nanoTime()
        thread {
            Thread.sleep(200)
            test.stop()
        }
        assertTrue(test.run().isEmpty())
        assertTrue((System.nanoTime() - start) / 1_000_000 < 10_000)
    }

    private companion object {
        const val SIZE = 2500L
    }
}
