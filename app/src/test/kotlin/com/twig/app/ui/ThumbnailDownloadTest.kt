package com.twig.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Looper
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.twig.app.ConnectionStore
import com.twig.app.Connections
import com.twig.app.Prefs
import com.twig.app.SavedConnection
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.RandomSource
import com.twig.core.XFile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** How much of a network MP4 is downloaded for its thumbnail. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [ThumbnailDownloadTest.FakeRetriever::class])
class ThumbnailDownloadTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var scheme: String
    private lateinit var fs: VideoFs

    /** Reads the frame it is asked for through the data source, like the system does, and reports no frame when that fails. */
    @Implements(MediaMetadataRetriever::class)
    class FakeRetriever {
        private lateinit var source: MediaDataSource
        @Implementation fun setDataSource(dataSource: MediaDataSource) { source = dataSource }
        @Implementation fun extractMetadata(key: Int): String? =
            if (key == MediaMetadataRetriever.METADATA_KEY_DURATION) DURATION_MS.toString() else null
        @Implementation fun getFrameAtTime(timeUs: Long, option: Int): Bitmap? {
            requested += timeUs
            if (failTarget && timeUs != 0L) return null
            val at = if (timeUs == 0L) sampleOffset(1) else sampleOffset(TARGET_KEYFRAME)
            val buffer = ByteArray(KEYFRAME_SIZE)
            var got = 0
            while (got < buffer.size) {
                val n = runCatching { source.readAt(at + got, buffer, got, buffer.size - got) }.getOrDefault(-1)
                if (n <= 0) return null
                got += n
            }
            return Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        }
        @Implementation fun release() = Unit
    }

    private inner class VideoFs(private val base: FakeFileSystem) : FileSystem by base {
        /** (position, length) */
        val reads: MutableList<Pair<Long, Int>> = Collections.synchronizedList(ArrayList())

        override fun randomAccessEfficient() = true
        override fun openRandom(file: XFile): RandomSource {
            val atEnd = file.name.startsWith("tail")
            val before = if (atEnd) ftyp else ftyp + moov
            val end = if (atEnd) FILE_SIZE - moov.size else FILE_SIZE
            // Everything not listed here is zeroes.
            val parts = listOf(0L to before + u32(end - before.size) + "mdat".toByteArray()) +
                if (atEnd) listOf(end to moov) else emptyList()
            return object : RandomSource {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    if (position >= FILE_SIZE) return -1
                    val n = minOf(length.toLong(), FILE_SIZE - position).toInt()
                    reads += position to n
                    buffer.fill(0, offset, offset + n)
                    for ((at, bytes) in parts) {
                        val from = maxOf(position, at)
                        val to = minOf(position + n, at + bytes.size)
                        if (from < to) bytes.copyInto(
                            buffer, offset + (from - position).toInt(), (from - at).toInt(), (to - at).toInt())
                    }
                    return n
                }
                override fun length() = FILE_SIZE
                override fun close() = Unit
            }
        }
    }

    @Before fun setup() {
        requested.clear()
        failTarget = false
        Prefs.setThumbs(app, true)
        Prefs.setThumbsNetwork(app, true)
        val conn = SavedConnection(type = "smb", host = "loading.test", user = "u")
        ConnectionStore.save(app, conn)
        scheme = Connections.schemeOf(conn)
        fs = VideoFs(FakeFileSystem(scheme, dirs = mapOf("/" to emptyList())))
        FsRegistry.register(fs)
        Connections.ensure(app, conn)
        Thumbs.clearCache(app)
    }

    @After fun cleanup() {
        settle()
        Thumbs.clearCache(app)
        FsRegistry.unregister(scheme)
    }

    private fun video(name: String) = XFile(scheme, "/$name", false, size = FILE_SIZE, lastModified = 1)
    private fun row(name: String) = ImageView(app).also { Thumbs.bind(it, video(name), fixedSize = true) }

    private val executor = Thumbs::class.java.getDeclaredField("executor").apply { isAccessible = true }
        .get(Thumbs) as ThreadPoolExecutor

    /** Lets background work and its main-thread callbacks finish, without moving the clock. */
    private fun settle() = repeat(2) {
        // Both workers standing at the barrier means everything queued before it is finished.
        val barrier = CyclicBarrier(executor.corePoolSize + 1)
        repeat(executor.corePoolSize) { executor.execute { barrier.await(20, TimeUnit.SECONDS) } }
        barrier.await(20, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun settle(done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) break
            Thread.sleep(5)
        } while (System.nanoTime() < end)
        assertTrue("background work did not finish", done())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun downloaded() = synchronized(fs.reads) { fs.reads.sumOf { it.second.toLong() } }

    @Test fun `only the keyframe is downloaded whether the index is at the start or the end`() {
        for (name in listOf("head.mp4", "tail.mp4")) {
            fs.reads.clear()
            val view = row(name)
            settle { view.drawable != null }
            assertTrue("$name downloaded ${downloaded()}", downloaded() < KEYFRAME_SIZE + 700_000L)
        }
    }

    @Test fun `the opening frame is read on demand when the target frame gives nothing`() {
        failTarget = true
        val view = row("tail.mp4")
        settle { view.drawable != null }
        assertTrue(0L in requested)
    }

    @Test fun `the keyframe on either side closest to the target is chosen with its size`() {
        // Keyframes are 10 samples apart (1, 11, 21, …) at 10 samples per second.
        val before = Thumbs.findKeyframe(moov, 1_300_000)!!
        val after = Thumbs.findKeyframe(moov, 1_700_000)!!
        assertEquals(sampleOffset(11), before.offset)
        assertEquals(sampleOffset(21), after.offset)
        assertEquals(KEYFRAME_SIZE.toLong(), after.size)
        assertEquals(sampleOffset(1), Thumbs.findKeyframe(moov, 0)!!.offset)
        assertEquals(sampleOffset(191), Thumbs.findKeyframe(moov, 19_900_000)!!.offset)
    }

    companion object {
        private const val DURATION_MS = 20_000L
        private const val KEYFRAME_SIZE = 300_000
        private const val DELTA_SIZE = 100_000
        private const val FILE_SIZE = 40_000_000L
        private const val FIRST_SAMPLE = 1_000_000L
        /** 1/10 of 20 s at 10 samples per second. */
        private const val TARGET_KEYFRAME = 21

        @Volatile private var failTarget = false
        private val requested: MutableList<Long> = Collections.synchronizedList(ArrayList())

        private fun sampleSize(sample: Int) = if (sample % 10 == 1) KEYFRAME_SIZE else DELTA_SIZE
        private fun sampleOffset(sample: Int) = FIRST_SAMPLE + (1 until sample).sumOf { sampleSize(it).toLong() }

        private fun u32(v: Long) = ByteArray(4) { (v ushr (24 - it * 8)).toByte() }
        private fun box(type: String, vararg parts: ByteArray): ByteArray {
            val body = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
            return u32(body.size + 8L) + type.toByteArray() + body
        }
        private fun table(values: List<Long>) = values.fold(ByteArray(0)) { all, v -> all + u32(v) }

        private val ftyp = box("ftyp", "isom".toByteArray(), u32(512))

        /** 200 samples, one chunk, a keyframe every 10. */
        private val moov: ByteArray by lazy {
            val syncs = (1L..200L step 10).toList()
            val stbl = box(
                "stbl",
                box("stts", u32(0), u32(1), u32(200), u32(100)),
                box("stss", u32(0), u32(syncs.size.toLong()), table(syncs)),
                box("stsc", u32(0), u32(1), u32(1), u32(200), u32(1)),
                box("stsz", u32(0), u32(0), u32(200), table((1..200).map { sampleSize(it).toLong() })),
                box("stco", u32(0), u32(1), u32(FIRST_SAMPLE)),
            )
            box(
                "moov",
                box(
                    "trak",
                    box(
                        "mdia",
                        box("mdhd", u32(0), u32(0), u32(0), u32(1000), u32(DURATION_MS), u32(0)),
                        box("hdlr", u32(0), u32(0), "vide".toByteArray(), ByteArray(13)),
                        box("minf", stbl),
                    ),
                ),
            )
        }
    }
}
