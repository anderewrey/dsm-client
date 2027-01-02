// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import android.app.Application
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.os.Handler
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import io.github.anderewrey.dsmclient.DsmClient
import kotlinx.coroutines.runBlocking
import org.junit.rules.ExternalResource
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowStorageManager
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Duration
import kotlin.concurrent.thread

/** Gives the test what Android would call when a player reads. */
@Implements(StorageManager::class)
class ProxyFiles : ShadowStorageManager() {
    @Implementation
    fun openProxyFileDescriptor(mode: Int, callback: ProxyFileDescriptorCallback, handler: Handler): ParcelFileDescriptor {
        opened.set(callback)
        val (read, write) = ParcelFileDescriptor.createPipe()
        write.close()
        return read
    }

    companion object {
        /** The last one of this thread. */
        val opened = ThreadLocal<ProxyFileDescriptorCallback>()
    }
}

/**
 * A phone where the user has logged in to [nas] and the list of its songs is there. Its clock runs with the real one, and
 * [pass] makes it jump: the app itself sees this clock (`instrumentedPackages`).
 */
class PhoneRule(private val nas: () -> FakeNas) : ExternalResource() {
    val app: Application get() = RuntimeEnvironment.getApplication()
    lateinit var documents: NasDocuments
        private set

    private val connectivity get() = app.getSystemService(ConnectivityManager::class.java)
    private var wifi: NetworkInfo? = null
    private var ticking: Thread? = null

    override fun before() {
        // The objects of the app live as long as the process, and must not see the time go back from one test to the next.
        pass(started)
        started += 24 * 3600
        ticking = thread(isDaemon = true) {
            try {
                while (true) {
                    Thread.sleep(TICK_MS)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(TICK_MS))
                }
            } catch (e: InterruptedException) {
                // The test is over.
            }
        }
        NasLibrary.forget(app)
        SharedNas.blocks.clear()
        // What SharedNas.connect does, but for the client: the real one needs the native library.
        NasCovers.web = FakeWeb().covers // A song that plays asks it.
        set("client", nas().client)
        set("ready", nas().client)
        set("refusal", null)
        set("watching", false)
        SharedNas::class.java.getDeclaredMethod("watchNetwork", android.content.Context::class.java).apply { isAccessible = true }.invoke(SharedNas, app)
        wifi = connectivity.activeNetworkInfo
        Login(app).keep("https://nas.example", "user")
        runBlocking { NasLibrary.update(app) }
        documents = start()
    }

    override fun after() {
        ticking?.run { interrupt(); join() }
        NasLibrary.forget(app)
        nas().close()
    }

    private fun set(field: String, value: Any?) = SharedNas::class.java.getDeclaredField(field).apply { isAccessible = true }.set(SharedNas, value)

    private fun start() = Robolectric.buildContentProvider(NasDocuments::class.java).create(
        ProviderInfo().apply {
            authority = app.packageName + ".nas"
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = readPermission
        },
    ).get()

    /** Android stopped the app, and starts it again for a player: only what is on disk is left. */
    fun restart() {
        SharedNas.blocks.clear()
        NasLibrary::class.java.getDeclaredField("kept").apply { isAccessible = true }.set(NasLibrary, null)
        documents = start()
    }

    fun pass(seconds: Int) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds.toLong()))

    /** Airplane mode. The app gives a tunnel 10 s: [pass] them for a cut that lasts. */
    fun loseNetwork() {
        nas().down = true
        val network = connectivity.activeNetwork!!
        shadowOf(connectivity).setActiveNetworkInfo(null)
        shadowOf(connectivity).networkCallbacks.forEach { it.onLost(network) }
    }

    fun findNetwork() {
        nas().down = false
        shadowOf(connectivity).setActiveNetworkInfo(wifi)
        shadowOf(connectivity).networkCallbacks.forEach { it.onAvailable(connectivity.activeNetwork!!) }
    }

    /** One opening of a file by a player. */
    fun open(document: String): Reading {
        documents.openDocument(document, "r", null).close()
        return Reading(ProxyFiles.opened.get()!!)
    }

    class Reading(private val file: ProxyFileDescriptorCallback) : AutoCloseable {
        val size get() = file.onGetSize()

        /** What the player gets: less than [count] at the end of the file. An error is an [android.system.ErrnoException]. */
        fun read(offset: Long, count: Int): ByteArray = ByteArray(count).let { it.copyOf(file.onRead(offset, count, it)) }

        override fun close() = file.onRelease()
    }

    private companion object {
        const val TICK_MS = 10L
        var started = 24 * 3600
    }
}

/** A login gives [nas]: a real client needs the native library. For all the tests, by `robolectric.properties`. */
@Implements(SharedNas::class)
class LoginNas {
    @Implementation
    fun connect(context: Context, nas: String): DsmClient = LoginNas.nas.client.also { client ->
        fun set(field: String, value: Any?) = SharedNas::class.java.getDeclaredField(field).apply { isAccessible = true }.set(SharedNas, value)
        set("client", client)
        set("refusal", null)
        SharedNas.blocks.clear()
    }

    companion object {
        lateinit var nas: FakeNas
    }
}

/** What another thread does just before the new login is written down. */
@Implements(Login::class)
class Comes {
    @RealObject lateinit var login: Login

    @Implementation
    fun keep(nas: String, account: String) {
        during()
        Shadow.directlyOn<Unit, Login>(login, Login::class.java, "keep", ClassParameter.from(String::class.java, nas), ClassParameter.from(String::class.java, account))
    }

    companion object {
        var during: () -> Any? = {}
    }
}
