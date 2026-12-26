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
import com.twig.core.FsException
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
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** What happens to the row of a network video when its connection fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [ThumbnailRetryTest.FakeRetriever::class])
class ThumbnailRetryTest {

    private val app = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var scheme: String
    private lateinit var fs: VideoFs

    /** Reads the frame it is asked for through the data source, like the system does, and reports no frame when that fails. */
    @Implements(MediaMetadataRetriever::class)
    class FakeRetriever {
        private lateinit var source: MediaDataSource
        @Implementation fun setDataSource(dataSource: MediaDataSource) { source = dataSource }
        @Implementation fun extractMetadata(key: Int): String? =
            if (key == MediaMetadataRetriever.METADATA_KEY_DURATION && !noDuration) DURATION_MS.toString() else null
        @Implementation fun getFrameAtTime(timeUs: Long, option: Int): Bitmap? {
            requested += timeUs
            onFrame()
            if (!decodable) return null
            // Without a duration it needs more than the frame we located.
            val at = if (noDuration) 20_000_000L else if (timeUs == 0L) sampleOffset(1) else sampleOffset(TARGET_KEYFRAME)
            val buffer = ByteArray(KEYFRAME_SIZE)
            var got = 0
            while (got < buffer.size) {
                val n = runCatching { source.readAt(at + got, buffer, got, buffer.size - got) }.getOrDefault(-1)
                if (n <= 0) return null
                got += n
            }
            if (needsMore && timeUs != 0L) {
                val more = runCatching { source.readAt(at + 12_000_000, buffer, 0, 10) }.getOrDefault(-1)
                if (more <= 0) return null
            }
            return Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        }
        @Implementation fun release() = Unit
    }

    private inner class VideoFs(private val base: FakeFileSystem) : FileSystem by base {
        val opened: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var refuse = false
        @Volatile var failReadsFrom = Long.MAX_VALUE
        @Volatile var gate: CountDownLatch? = null

        override fun randomAccessEfficient() = true
        override fun openRandom(file: XFile): RandomSource {
            opened += file.name
            gate?.await()
            if (refuse) throw FsException("connection refused")
            val atEnd = file.name.startsWith("tail")
            val before = if (atEnd) ftyp else ftyp + moov
            val end = if (atEnd) FILE_SIZE - moov.size else FILE_SIZE
            // Everything not listed here is zeroes.
            val parts = listOf(0L to before + u32(end - before.size) + "mdat".toByteArray()) +
                if (atEnd) listOf(end to moov) else emptyList()
            return object : RandomSource {
                override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                    if (position >= failReadsFrom) throw FsException("connection lost")
                    if (position >= FILE_SIZE) return -1
                    val n = minOf(length.toLong(), FILE_SIZE - position).toInt()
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
        decodable = true
        requested.clear()
        needsMore = false
        noDuration = false
        onFrame = {}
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
        fs.gate?.countDown()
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

    private fun after(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        settle()
    }

    private fun blacklisted() = File(app.cacheDir, "thumbs_blacklist").takeIf { it.isFile }?.readLines().orEmpty()

    @Test fun `a refused connection is retried by itself and never blacklisted`() {
        fs.refuse = true
        val view = row("head.mp4")
        settle()
        assertEquals(1, fs.opened.size)
        after(4_900)
        assertEquals("too early", 1, fs.opened.size)
        after(200)
        assertEquals(2, fs.opened.size)
        after(29_000)
        assertEquals("the second delay is longer", 2, fs.opened.size)
        after(1_000)
        assertEquals(3, fs.opened.size)
        after(60_000)
        after(60_000)
        assertEquals(5, fs.opened.size)
        assertEquals(emptyList<String>(), blacklisted())

        fs.refuse = false
        after(60_000)
        assertNotNull("the row fills in without being bound again", view.drawable)
    }

    @Test fun `a connection lost while reading does not leave the opening frame behind`() {
        fs.failReadsFrom = sampleOffset(TARGET_KEYFRAME) - 200_000
        val view = row("head.mp4")
        settle()
        assertNull(view.drawable)
        assertFalse("fell back to the opening frame", 0L in requested)
        fs.failReadsFrom = Long.MAX_VALUE
        after(5_000)
        assertNotNull(view.drawable)
        assertEquals(emptyList<String>(), blacklisted())
    }

    @Test fun `a read error swallowed by the decoder counts as one`() {
        needsMore = true
        onFrame = { fs.failReadsFrom = 0 }
        val view = row("head.mp4")
        settle()
        assertTrue("got as far as decoding", requested.isNotEmpty())
        assertNull(view.drawable)
        assertFalse("fell back to the opening frame", 0L in requested)
        onFrame = {}
        fs.failReadsFrom = Long.MAX_VALUE
        after(5_000)
        assertNotNull(view.drawable)
    }

    @Test fun `a read error is noticed too when the opening frame was the target`() {
        noDuration = true
        onFrame = { fs.failReadsFrom = 0 }
        val view = row("tail.mp4")
        settle()
        onFrame = {}
        fs.failReadsFrom = Long.MAX_VALUE
        after(5_000)
        assertNotNull(view.drawable)
    }

    @Test fun `only a connection gets the benefit of the doubt`() {
        val isReadFailure = Thumbs::class.java.getDeclaredMethod("isReadFailure", XFile::class.java, Throwable::class.java)
            .apply { isAccessible = true }
        fun check(scheme: String, error: Throwable) =
            isReadFailure.invoke(Thumbs, XFile(scheme, "/a.avi", false), error) as Boolean
        for (error in listOf(TimeoutException(), IOException(), FsException("lost"))) {
            assertTrue("$error", check(scheme, error))
            assertFalse("$error", check("file", error))
        }
        assertFalse(check(scheme, IllegalStateException("undecodable")))
    }

    @Test fun `a local copy of the same video does not wait for the server`() {
        fs.refuse = true
        row("head.mp4")
        settle()
        val other = "loading-test-other"
        val copy = object : FileSystem by fs { override val scheme = other; override fun openRandom(file: XFile): RandomSource {
            fs.refuse = false
            return fs.openRandom(file)
        } }
        FsRegistry.register(copy)
        try {
            val view = ImageView(app)
            Thumbs.bind(view, video("head.mp4").copy(scheme = other), fixedSize = true)
            settle { view.drawable != null }
        } finally {
            FsRegistry.unregister(other)
        }
    }

    @Test fun `a file that was read but cannot be decoded is not retried by itself`() {
        decodable = false
        row("head.mp4")
        settle()
        after(120_000)
        assertEquals(1, fs.opened.size)
    }

    @Test fun `rows scrolled away leave the queue so the ones on screen come next`() {
        val gate = CountDownLatch(1).also { fs.gate = it }
        val rows = (0 until 10).map { row("head$it.mp4") }
        settle { fs.opened.size == 2 }
        rows.take(8).forEach(Thumbs::unbind)
        fs.gate = null
        gate.countDown()
        settle()
        assertEquals(setOf("head0.mp4", "head1.mp4", "head8.mp4", "head9.mp4"), fs.opened.toSet())
        assertNotNull(rows[9].drawable)
        assertNull(rows[3].drawable)
    }

    @Test fun `a row scrolled away is not retried, and scrolling back keeps the delay`() {
        fs.refuse = true
        val view = row("head.mp4")
        settle()
        Thumbs.unbind(view)
        after(10_000)
        assertEquals(1, fs.opened.size)

        Thumbs.bind(view, video("head.mp4"), fixedSize = true)
        settle()
        assertEquals("the delay has passed", 2, fs.opened.size)
        Thumbs.unbind(view)
        Thumbs.bind(view, video("head.mp4"), fixedSize = true)
        settle()
        assertEquals("still inside the second delay", 2, fs.opened.size)
        after(30_000)
        assertEquals(3, fs.opened.size)
    }

    @Test fun `a row reused for another file does not keep the old retry alive`() {
        fs.refuse = true
        val view = row("head.mp4")
        settle()
        view.tag = null // what FileAdapter does before binding the next file
        after(200_000)
        assertEquals(1, fs.opened.size)
    }

    @Test fun `refreshing the thumbnail skips the remaining delay`() {
        fs.refuse = true
        val view = row("head.mp4")
        settle()
        fs.refuse = false
        Thumbs.invalidate(app, video("head.mp4"))
        Thumbs.bind(view, video("head.mp4"), fixedSize = true)
        settle { view.drawable != null }
        after(10_000)
        assertEquals("the old retry was dropped", 2, fs.opened.size)
    }

    @Test fun `no second attempt starts while the first one is still stuck`() {
        val stuck = CountDownLatch(1)
        val file = video("head.mp4")
        try {
            assertThrows(TimeoutException::class.java) { Thumbs.timed(file, 1) { stuck.await(); null } }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
            val view = row("head.mp4")
            settle()
            after(300_000)
            assertEquals(emptyList<String>(), fs.opened)
            assertEquals("may just be a slow connection", emptyList<String>(), blacklisted())

            stuck.countDown()
            settle()
            after(60_000)
            assertNotNull("retried once it had ended", view.drawable)
        } finally {
            stuck.countDown()
        }
    }

    companion object {
        private const val DURATION_MS = 20_000L
        private const val KEYFRAME_SIZE = 300_000
        private const val DELTA_SIZE = 100_000
        private const val FILE_SIZE = 40_000_000L
        private const val FIRST_SAMPLE = 1_000_000L
        /** 1/10 of 20 s at 10 samples per second. */
        private const val TARGET_KEYFRAME = 21

        @Volatile private var decodable = true
        /** The decoder also wants bytes well past the keyframe. */
        @Volatile private var needsMore = false
        @Volatile private var noDuration = false
        @Volatile private var onFrame: () -> Unit = {}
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
