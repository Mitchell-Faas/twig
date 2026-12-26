package com.twig.app.ui

import com.twig.core.RandomSource
import java.util.concurrent.ConcurrentHashMap
import org.junit.Assert.*
import org.junit.Test

class BufferedReadAheadTest {
    private class Source(val blocks: Int) : RandomSource {
        val read: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
            read += position / BLOCK
            return length
        }
        override fun length() = blocks.toLong() * BLOCK
        override fun close() = Unit
    }

    private fun BufferedRandomSource.touch(block: Int) = readAt(block.toLong() * BLOCK, ByteArray(1), 0, 1)
    private fun waitFor(what: () -> Boolean): Boolean {
        repeat(200) { if (what()) return true; Thread.sleep(10) }
        return what()
    }

    @Test fun `a large file is not read ahead while paused, and is again afterwards`() {
        val raw = Source(100)
        BufferedRandomSource(raw, block = BLOCK, maxBlocks = 4, ahead = 2).use { src ->
            src.setReadAhead(false)
            src.touch(10)
            src.touch(50)
            Thread.sleep(200)
            assertEquals(setOf(10L, 50L), raw.read.toSet())

            src.setReadAhead(true)
            src.touch(70)
            assertTrue(raw.read.toString(), waitFor { raw.read.containsAll(listOf(71L, 72L)) })
        }
    }

    @Test fun `a file that fits in the cache keeps loading`() {
        val raw = Source(4)
        BufferedRandomSource(raw, block = BLOCK, maxBlocks = 4, ahead = 3).use { src ->
            src.setReadAhead(false)
            src.touch(0)
            assertTrue(raw.read.toString(), waitFor { raw.read.size == 4 })
        }
    }

    private companion object { const val BLOCK = 1024 }
}
