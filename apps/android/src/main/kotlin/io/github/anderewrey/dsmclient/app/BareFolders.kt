// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The folders without a cover, and what the web has for each. Looking for them takes minutes, so all that is learned stays in [dir]:
 * the next time goes on from there, whatever ended the last one.
 */
class BareFolders(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    enum class State { WAITS, NOTHING, FAILED, FOUND }

    data class One(val folder: String, val sought: Sought, val state: State = State.WAITS, val found: Found? = null, val ticked: Boolean = false)

    /** How far the last look got. [stopped] when the NAS or the web did not answer. */
    data class Progress(val seen: Int = 0, val of: Int = 0, val running: Boolean = false, val stopped: Stop? = null)

    enum class Stop { NAS, WEB }

    /** By folder, in the order found. */
    private val bare = LinkedHashMap<String, One>()
    /** When each folder was looked at on the NAS, with or without a cover. */
    private val seenAt = HashMap<String, Long>()
    private val running = AtomicBoolean()

    /** The folders asked of the web right now, and when the last one alone failed. */
    private val asking = HashSet<String>()
    private val failedAt = HashMap<String, Long>()
    private val changes = AtomicInteger()

    @Volatile var progress = Progress()
        private set(value) {
            field = value
            changes.incrementAndGet()
        }

    /** Another one when there is something new to show. */
    val version get() = changes.get()

    init {
        load()
    }

    val all: List<One> @Synchronized get() = bare.values.toList()

    @Synchronized
    fun one(folder: String): One? = bare[folder]

    fun image(folder: String): ByteArray? = file(folder).takeIf { it.exists() }?.readBytes()

    private fun file(folder: String) = File(dir, "${ScanStore.hash(folder)}.image")

    fun tick(folder: String, on: Boolean) = change(folder) { it.copy(ticked = on && it.state == State.FOUND) }

    fun failed(folder: String) = change(folder) { it.copy(state = State.FAILED, ticked = false) }

    /** It has a cover now. Without that one, it would be looked at again. */
    @Synchronized
    fun remove(folders: Collection<String>) {
        if (folders.count { file(it).delete(); seenAt.remove(it); bare.remove(it) != null } > 0) save()
    }

    @Synchronized
    private fun change(folder: String, how: (One) -> One) {
        bare[folder] = how(bare[folder] ?: return)
        save()
    }

    /**
     * Looks at the folders not seen lately with [isBare], four at a time, and asks [propose] for those without a cover. Ends when all is
     * known, or when one of the two does not answer. Only one look at a time.
     */
    suspend fun look(folders: Map<String, Sought>, isBare: suspend (String) -> Boolean, propose: suspend (Sought) -> WebCovers.Proposal?) {
        if (!running.compareAndSet(false, true)) return
        try {
            forgetOthers(folders)
            val toSee = synchronized(this) { folders.keys.filter { now() - (seenAt[it] ?: 0) !in 0..KEEP_MS } }
            var seen = folders.size - toSee.size
            var stop: Stop? = null
            progress = Progress(seen, folders.size, running = true)
            val toSearch = Channel<One>(Channel.UNLIMITED)
            coroutineScope {
                all.filter { it.state == State.WAITS || it.state == State.FAILED }.forEach { toSearch.send(it) }
                launch { if (!search(toSearch, propose)) stop = Stop.WEB }
                try {
                    for (some in toSee.chunked(AT_ONCE)) {
                        val are = coroutineScope { some.map { async(Dispatchers.IO) { isBare(it) } }.awaitAll() }
                        seen += some.size
                        for (one in take(some.zip(are), folders)) toSearch.send(one)
                        progress = progress.copy(seen = seen)
                    }
                } catch (e: IOException) {
                    stop = Stop.NAS
                } finally {
                    toSearch.close()
                }
            }
            progress = progress.copy(running = false, stopped = stop)
        } finally {
            if (progress.running) progress = progress.copy(running = false)
            running.set(false)
        }
    }

    /**
     * The same for one [folder], now. Nothing is asked again of what is known. Gives what is known of it then, or null if it has
     * a cover, or if nobody could tell.
     */
    suspend fun seek(folder: String, sought: Sought, isBare: suspend (String) -> Boolean, propose: suspend (Sought) -> WebCovers.Proposal?): State? {
        val one = synchronized(this) {
            val fresh = now() - (seenAt[folder] ?: 0) in 0..KEEP_MS
            bare[folder]?.takeIf { it.sought == sought } ?: if (fresh && folder !in bare) return null else null
        } ?: try {
            if (!withContext(Dispatchers.IO) { isBare(folder) }) return null.also { take(listOf(folder to false), emptyMap()) }
            synchronized(this) {
                if (bare[folder]?.sought != sought) bare.remove(folder)
                take(listOf(folder to true), mapOf(folder to sought))
                bare.getValue(folder)
            }
        } catch (e: IOException) {
            return null
        }
        if (!one.isOpen) return one.state
        if (synchronized(this) { now() - (failedAt[folder] ?: 0) in 0..RETRY_MS }) return null
        search(one, propose)
        return synchronized(this) { bare[folder]?.state }
    }

    private val One.isOpen get() = state == State.WAITS || state == State.FAILED

    /** A folder that left the list of the NAS, or whose songs now tell another album. */
    @Synchronized
    private fun forgetOthers(folders: Map<String, Sought>) {
        remove(bare.keys.filter { it !in folders })
        seenAt.keys.retainAll(folders.keys)
        for (one in bare.values.toList()) if (one.sought != folders[one.folder]) bare[one.folder] = One(one.folder, folders.getValue(one.folder))
        save()
    }

    /** Gives the new ones. What was found for the others stays. */
    @Synchronized
    private fun take(seen: List<Pair<String, Boolean>>, folders: Map<String, Sought>): List<One> {
        val new = ArrayList<One>()
        for ((folder, isBare) in seen) {
            if (!isBare) {
                bare.remove(folder)
                file(folder).delete()
            } else if (folder !in bare) new += One(folder, folders.getValue(folder)).also { bare[folder] = it }
            seenAt[folder] = now()
        }
        save()
        return new
    }

    /**
     * False when the web does not answer: the others wait for the next time. Several at once: the images of some come while the next are
     * searched. [WebCovers] gives each search its turn.
     */
    private suspend fun search(those: Channel<One>, propose: suspend (Sought) -> WebCovers.Proposal?): Boolean = coroutineScope {
        val failures = AtomicInteger()
        List(AT_ONCE) {
            async {
                for (one in those) {
                    if (failures.get() >= MOST_FAILURES) break
                    if (search(one, propose)) failures.set(0) else failures.incrementAndGet()
                }
            }
        }.awaitAll()
        failures.get() < MOST_FAILURES
    }

    /** False when the web does not answer. Does nothing for a folder that is known meanwhile, or asked already. */
    private suspend fun search(one: One, propose: suspend (Sought) -> WebCovers.Proposal?): Boolean {
        synchronized(this) { if (bare[one.folder]?.isOpen != true || !asking.add(one.folder)) return true }
        try {
            val proposal = withContext(Dispatchers.IO) { propose(one.sought) }
            if (proposal != null) keep(one.folder, proposal) else change(one.folder) { it.copy(state = State.NOTHING, found = null) }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed(one.folder)
            synchronized(this) { failedAt[one.folder] = now() }
            return false
        } finally {
            synchronized(this) { asking -= one.folder }
        }
    }

    @Synchronized
    private fun keep(folder: String, proposal: WebCovers.Proposal) {
        if (folder !in bare) return
        if (!dir.isDirectory && !dir.mkdir()) return
        file(folder).writeBytes(proposal.image)
        // Another one may be another album: the user looks first.
        change(folder) { it.copy(state = State.FOUND, found = proposal.of, ticked = proposal.sure) }
    }

    private fun save() {
        changes.incrementAndGet()
        // Nothing to keep, or logged out meanwhile.
        if (!dir.isDirectory && !dir.mkdir()) return
        try {
            write(File(dir, "list.new"))
        } catch (e: IOException) {
            // No room: looked for again the next time.
        }
    }

    private fun write(new: File) {
        DataOutputStream(new.outputStream().buffered()).use { out ->
            out.writeInt(FORMAT)
            out.writeInt(seenAt.size)
            seenAt.forEach { (folder, at) -> out.writeUTF(folder); out.writeLong(at) }
            out.writeInt(bare.size)
            for (one in bare.values) {
                for (text in listOf(one.folder, one.sought.name, one.sought.artist, one.state.name)) out.writeUTF(text)
                out.writeBoolean(one.ticked)
                out.writeBoolean(one.found != null)
                one.found?.run { for (text in listOf(id, title, artist, year)) out.writeUTF(text) }
            }
        }
        new.renameTo(File(dir, "list"))
    }

    private fun load() {
        val file = File(dir, "list")
        if (!file.exists()) return
        try {
            DataInputStream(file.inputStream().buffered()).use { from ->
                if (from.readInt() != FORMAT) return
                repeat(from.readInt()) { seenAt[from.readUTF()] = from.readLong() }
                repeat(from.readInt()) {
                    val folder = from.readUTF()
                    val sought = Sought(from.readUTF(), from.readUTF())
                    val state = State.valueOf(from.readUTF())
                    val ticked = from.readBoolean()
                    val found = if (from.readBoolean()) Found(from.readUTF(), from.readUTF(), from.readUTF(), from.readUTF()) else null
                    bare[folder] = One(folder, sought, state, found, ticked)
                }
            }
        } catch (e: Exception) {
            // Looked for again.
            seenAt.clear()
            bare.clear()
        }
    }

    private companion object {
        const val FORMAT = 1
        const val AT_ONCE = 4
        const val MOST_FAILURES = 3
        /** For a song that plays: the next one of the folder comes soon. */
        const val RETRY_MS = 10 * 60_000L
        /** A cover may come on the NAS. Seen again, a folder keeps what was found for it. */
        const val KEEP_MS = 24 * 3_600_000L
    }
}
