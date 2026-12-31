// SPDX-FileCopyrightText: 2026 anderewrey
// SPDX-License-Identifier: LGPL-3.0-or-later

package io.github.anderewrey.dsmclient.app

import java.nio.ByteBuffer

/** Where a file holds its tags and its cover: before [head], and from [tail] on. */
class Layout(val head: Long, val tail: Long) {
    companion object {
        private const val MAX_BOXES = 100
        private const val MAX_TAIL = 2 * 1024 * 1024L

        /** Looks at the start of a file of [total] bytes with [read], which gives null for what is not there. */
        fun of(total: Long, read: (at: Long, count: Int) -> ByteArray?): Layout {
            val start = read(0, minOf(12, total).toInt()) ?: return Layout(0, total)
            fun has(at: Int, name: String) = start.size >= at + name.length && String(start, at, name.length, Charsets.ISO_8859_1) == name
            val layout = when {
                has(0, "ID3") -> Layout(ScanAhead.tagSize(start), total)
                has(0, "fLaC") -> Layout(flac(read), total)
                has(4, "ftyp") -> mp4(total, read)
                else -> Layout(0, total)
            }
            return if (layout.head in 0..total) layout else Layout(0, layout.tail)
        }

        /** Blocks one after the other, one of them the cover. The last one is marked. */
        private fun flac(read: (Long, Int) -> ByteArray?): Long {
            var at = 4L
            repeat(MAX_BOXES) {
                val head = ByteBuffer.wrap(read(at, 4) ?: return at).int
                at += 4 + (head and 0xffffff)
                if (head < 0) return at
            }
            return at
        }

        /** All is in the box "moov", before or after the sound, "mdat". */
        private fun mp4(total: Long, read: (Long, Int) -> ByteArray?): Layout {
            var at = 0L
            var sound = false
            repeat(MAX_BOXES) {
                val head = ByteBuffer.wrap(read(at, 8) ?: return Layout(0, if (sound && total - at <= MAX_TAIL) at else total))
                val short = head.int.toLong() and 0xffffffffL
                val name = ByteArray(4).also(head::get).toString(Charsets.ISO_8859_1)
                val size = if (short == 1L) ByteBuffer.wrap(read(at + 8, 8) ?: return Layout(0, total)).long else short
                if (size < 8 || size > total - at) return Layout(0, total)
                if (name == "moov") return if (sound) Layout(0, if (total - at <= MAX_TAIL) at else total) else Layout(at + size, total)
                if (name == "mdat") sound = true
                at += size
            }
            return Layout(0, total)
        }
    }
}
