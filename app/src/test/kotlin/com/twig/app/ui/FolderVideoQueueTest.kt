package com.twig.app.ui

import android.Manifest
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.twig.app.MainActivity
import com.twig.app.PlaybackStore
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.core.EpisodeSeries
import com.twig.core.FileSystem
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.io.File
import java.lang.reflect.Proxy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

/** Previous / next through every video of a folder ([Prefs.folderVideoQueue]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FolderVideoQueueTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scheme = "folder-queue-test"
    private var listing = emptyList<XFile>()
    private var controller: ActivityController<MediaPlayerActivity>? = null
    private val activity get() = controller!!.get()
    private var duration = 300_000L
    private var position = 0L
    private var state = Player.STATE_READY
    private val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, _ ->
        when (method.name) {
            "getDuration" -> duration
            "getCurrentPosition" -> position
            "getPlaybackState" -> state
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 0f
                else -> null
            }
        }
    } as ExoPlayer

    private open inner class Fs : FileSystem by LocalFileSystem() {
        override val scheme = this@FolderVideoQueueTest.scheme
        override fun resolve(path: String) = XFile(scheme, path, isDir = true)
        override fun list(dir: XFile) = listing
    }

    private inner class MediaServerFs(private val episodes: List<XFile>) : Fs(), EpisodeSeries {
        override fun episodesOf(file: XFile) = episodes
    }

    @Before fun setup() {
        FsRegistry.register(Fs())
        Prefs.setFolderVideoQueue(app, true)
        Prefs.setAutoNextEpisode(app, true)
        PlaybackStore.clear(app)
    }

    @After fun cleanup() {
        controller?.destroy()
        FsRegistry.unregister(scheme)
        Prefs.setFolderVideoQueue(app, false)
        Prefs.setShowHidden(app, false)
        PlaybackStore.clear(app)
    }

    private fun video(name: String) = XFile(scheme, "/clips/$name", isDir = false, size = 1000)
    private fun videos(vararg names: String) = names.map(::video)

    private fun open(file: XFile, shown: List<XFile>?) {
        val screen = Robolectric.buildActivity(android.app.Activity::class.java).get()
        MediaPlayerActivity.start(screen, file, folderVideos = shown)
        val intent: Intent = shadowOf(app).nextStartedActivity
        controller = Robolectric.buildActivity(MediaPlayerActivity::class.java, intent).create()
        waitForQueue()
    }

    private fun waitForQueue() {
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (Thread.getAllStackTraces().keys.none { it.name == "twig-queue" && it.isAlive }) {
                shadowOf(Looper.getMainLooper()).idle()
                return
            }
            Thread.sleep(5)
        }
        fail("the queue never loaded")
    }

    private fun attachPlayer() {
        ReflectionHelpers.setField(activity, "player", player)
        ReflectionHelpers.setField(activity, "prepared", true)
    }

    private fun queue() = ReflectionHelpers.getField<List<XFile>>(activity, "queue").map { it.name }
    private fun current() = ReflectionHelpers.getField<XFile>(activity, "file").name
    private fun visible(id: Int) = activity.findViewById<View>(id).visibility == View.VISIBLE
    private fun tap(id: Int) = activity.findViewById<View>(id).performClick()
    private fun label(id: Int) = activity.findViewById<View>(id).contentDescription
    private fun complete(): Boolean = ReflectionHelpers.callInstanceMethod(activity, "completePlayback")
    private fun loops() = activity.findViewById<View>(R.id.btn_loop).isSelected
    private fun durationKnown() = ReflectionHelpers.callInstanceMethod<Unit>(activity, "updateVideoLoop",
        from(Long::class.javaPrimitiveType!!, duration))

    @Test fun `next and previous follow the pane order in both directions and stop at the ends`() {
        // Deliberately not alphabetical: the pane may be sorted by date or size.
        val shown = videos("zoo.mkv", "beach.mp4", "IMG_20260714_183012.mp4")
        open(shown[0], shown)
        assertEquals(shown.map { it.name }, queue())
        assertFalse(visible(R.id.btn_prev)); assertTrue(visible(R.id.btn_next))
        tap(R.id.btn_next)
        assertEquals("beach.mp4", current())
        assertTrue(visible(R.id.btn_prev)); assertTrue(visible(R.id.btn_next))
        tap(R.id.btn_next)
        assertEquals("IMG_20260714_183012.mp4", current())
        assertTrue(visible(R.id.btn_prev)); assertFalse(visible(R.id.btn_next))
        tap(R.id.btn_prev); tap(R.id.btn_prev)
        assertEquals("zoo.mkv", current())
    }

    @Test fun `numbered files use the folder order without skip buttons and never advance`() {
        val shown = (1..12).map { video("clip %02d.mp4".format(it)) }.reversed()
        open(shown[0], shown)
        assertEquals(shown.map { it.name }, queue())
        assertFalse(visible(R.id.btn_skip_head)); assertFalse(visible(R.id.btn_skip_tail))
        assertEquals("Previous video", label(R.id.btn_prev)); assertEquals("Next video", label(R.id.btn_next))
        assertNull(ReflectionHelpers.callInstanceMethod<String?>(activity, "skipScope"))
        attachPlayer()
        durationKnown()
        state = Player.STATE_ENDED
        position = duration
        assertFalse(loops())
        assertFalse(complete())
        assertEquals("clip 12.mp4", current())
        assertFalse(activity.isFinishing)
    }

    @Test fun `finishing a video does not offer the next one in continue watching`() {
        // Only local files and saved connections can be recorded, so this one needs real files.
        FsRegistry.register(LocalFileSystem())
        Prefs.setResumePlayback(app, true)
        Prefs.setAutoNextEpisode(app, false)
        val dir = File(app.cacheDir, "clips").apply { mkdirs() }
        val shown = listOf("clip 01.mp4", "clip 02.mp4").map { name ->
            XFile("file", File(dir, name).apply { writeText("x") }.path, isDir = false, size = 1)
        }
        fun finishFirst(): List<String> {
            open(shown[0], shown)
            assertEquals(shown.map { it.name }, queue())
            attachPlayer()
            ReflectionHelpers.setField(activity, "skippedEnding", true)
            complete()
            controller!!.destroy()
            controller = null
            return PlaybackStore.recent(app).map { it.name }
        }
        try {
            assertEquals(emptyList<String>(), finishFirst())
            Prefs.setFolderVideoQueue(app, false)
            assertEquals("the same files as episodes do", listOf("clip 02.mp4"), finishFirst())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `unrelated videos do not share remembered choices through the queue`() {
        val shown = videos("beach.mp4", "zoo.mkv")
        open(shown[1], shown)
        assertNull(ReflectionHelpers.getField<String?>(activity, "seriesKey"))
        tap(R.id.btn_prev)
        assertNull(ReflectionHelpers.getField<String?>(activity, "seriesKey"))
    }

    @Test fun `a loop choice applies to the current video only`() {
        val shown = videos("a.mp4", "b.mp4")
        open(shown[0], shown)
        attachPlayer()
        durationKnown()
        assertFalse(loops())
        tap(R.id.btn_loop)
        assertTrue(loops())
        tap(R.id.btn_next)
        attachPlayer()
        durationKnown()
        assertFalse(loops())
    }

    @Test fun `a recreated player does not apply another video's loop choice to the reopened one`() {
        val shown = videos("a.mp4", "b.mp4")
        fun saved() = Bundle().also { controller!!.saveInstanceState(it) }
        open(shown[0], shown)
        tap(R.id.btn_loop)
        assertTrue(saved().getBoolean("loop_video"))
        tap(R.id.btn_next)
        tap(R.id.btn_loop)
        assertTrue(loops())
        assertFalse(saved().containsKey("loop_video"))
    }

    @Test
    @Config(sdk = [28], application = Application::class)
    fun `opening a video in a pane hands its order to the player`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE, "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val shown = videos("zoo.mkv", "beach.mp4", "IMG_20260714_183012.mp4")
        listing = shown.sortedBy { it.name }
        val main = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val pane = ReflectionHelpers.callInstanceMethod<PaneFragment>(main.get(), "activePane")
            ReflectionHelpers.getField<MutableMap<String, List<XFile>>>(pane.viewModel, "children")["f:$scheme:/clips"] = shown
            while (shadowOf(app).nextStartedActivity != null) Unit
            ReflectionHelpers.callInstanceMethod<Unit>(pane, "open", from(XFile::class.java, shown[1]),
                from(PaneViewModel.FileNode::class.java, null), from(Boolean::class.javaPrimitiveType!!, true),
                from(Boolean::class.javaPrimitiveType!!, false))
            controller = Robolectric.buildActivity(MediaPlayerActivity::class.java, shadowOf(app).nextStartedActivity).create()
            waitForQueue()
            assertEquals(shown.map { it.name }, queue())
        } finally {
            main.pause().stop().destroy()
        }
    }

    @Test fun `short videos loop again after an earlier one was switched off`() {
        Prefs.setAutoLoopVideoSeconds(app, 60)
        try {
            duration = 30_000L
            val shown = videos("a.mp4", "b.mp4")
            open(shown[0], shown)
            attachPlayer()
            durationKnown()
            assertTrue(loops())
            tap(R.id.btn_loop)
            assertFalse(loops())
            tap(R.id.btn_next)
            attachPlayer()
            durationKnown()
            assertTrue(loops())
        } finally {
            Prefs.setAutoLoopVideoSeconds(app, 0)
        }
    }

    @Test fun `without a list from the pane the folder is listed in natural name order`() {
        listing = videos("clip 10.mp4", "clip 2.mp4", ".hidden.mp4", "notes.txt", "Beach.mp4") +
            XFile(scheme, "/clips/sub.mp4", isDir = true)
        open(video("clip 2.mp4"), null)
        assertEquals(listOf("Beach.mp4", "clip 2.mp4", "clip 10.mp4"), queue())
        assertTrue(visible(R.id.btn_prev)); assertTrue(visible(R.id.btn_next))
    }

    @Test fun `listing the folder includes hidden videos when they are shown`() {
        Prefs.setShowHidden(app, true)
        listing = videos("b.mp4", ".hidden.mp4")
        open(video("b.mp4"), null)
        assertEquals(listOf(".hidden.mp4", "b.mp4"), queue())
    }

    @Test fun `the handed over list is used once and only for its own video`() {
        val shown = videos("z.mp4", "a.mp4")
        listing = videos("a.mp4", "z.mp4")
        open(shown[0], shown)
        assertEquals(listOf("z.mp4", "a.mp4"), queue())
        val intent = activity.intent
        controller!!.destroy()
        // The same intent again, as after the system recreated the activity.
        controller = Robolectric.buildActivity(MediaPlayerActivity::class.java, intent).create()
        waitForQueue()
        assertEquals(listOf("a.mp4", "z.mp4"), queue())
        controller!!.destroy()

        listing = videos("other.mp4", "z.mp4")
        open(video("other.mp4"), shown)
        assertEquals(listOf("other.mp4", "z.mp4"), queue())
    }

    @Test fun `media servers keep their own episode queue`() {
        val episodes = videos("Pilot", "Second").map { it.copy(displayName = it.name + ".mp4") }
        FsRegistry.register(MediaServerFs(episodes))
        listing = videos("x.mp4", "y.mp4")
        open(episodes[0], videos("x.mp4") + episodes)
        assertEquals(episodes.map { it.name }, queue())
        assertTrue(visible(R.id.btn_skip_head))
    }

    @Test fun `with the setting off only numbered episodes form a queue`() {
        Prefs.setFolderVideoQueue(app, false)
        listing = videos("beach.mp4", "zoo.mkv")
        open(listing[0], listing)
        assertEquals(emptyList<String>(), queue())
        assertFalse(visible(R.id.btn_next))
        controller!!.destroy()

        listing = videos("Show 01.mp4", "Show 02.mp4", "zoo.mkv")
        open(listing[0], listing)
        assertEquals(listOf("Show 01.mp4", "Show 02.mp4"), queue())
        assertTrue(visible(R.id.btn_skip_head))
        assertEquals("Previous episode", label(R.id.btn_prev)); assertEquals("Next episode", label(R.id.btn_next))
        attachPlayer()
        assertTrue(complete())
        assertEquals("Show 02.mp4", current())
    }
}
