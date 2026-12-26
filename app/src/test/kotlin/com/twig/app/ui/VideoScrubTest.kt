package com.twig.app.ui

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ScrubbingModeParameters
import androidx.test.core.app.ApplicationProvider
import com.twig.app.Prefs
import com.twig.app.R
import com.twig.core.FsRegistry
import com.twig.core.XFile
import com.twig.fs.local.LocalFileSystem
import java.lang.reflect.Proxy
import java.time.Duration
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VideoScrubTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val scheme = "scrub-test"
    private lateinit var controller: ActivityController<MediaPlayerActivity>
    private val activity get() = controller.get()
    private val seek get() = activity.findViewById<SeekBar>(R.id.seek)
    private val root get() = ReflectionHelpers.getField<com.twig.app.databinding.ActivityMediaPlayerBinding>(activity, "b").root
    private val hint get() = activity.findViewById<TextView>(R.id.tv_gesture)
    private val loading get() = activity.findViewById<View>(R.id.loading)
    private val edge get() = ReflectionHelpers.getField<Lazy<Float>>(activity, "edgeGuardPx\$delegate").value
    private lateinit var listener: Player.Listener

    /** What the player was told, in order. */
    private val calls = mutableListOf<String>()
    private val seeks get() = calls.filter { it.startsWith("seek ") }.map { it.removePrefix("seek ").toLong() }
    private var duration = 30_000L
    private var position = 10_000L
    private var state = Player.STATE_READY
    private var wantsToPlay = true
    private var seekable = true
    private var scrubMode = false
    private var parameters = ScrubbingModeParameters.DEFAULT

    private val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
        when (method.name) {
            "getCurrentPosition" -> position
            "getDuration" -> duration
            "getPlaybackState" -> state
            "isPlaying" -> wantsToPlay && state == Player.STATE_READY && !scrubMode
            "getPlayWhenReady" -> wantsToPlay
            "isCurrentMediaItemSeekable" -> seekable
            "pause" -> { calls += "pause"; wantsToPlay = false; null }
            "play" -> { calls += "play"; wantsToPlay = true; null }
            "addListener" -> { listener = args!![0] as Player.Listener; null }
            "setScrubbingModeParameters" -> { parameters = args!![0] as ScrubbingModeParameters; null }
            "setScrubbingModeEnabled" -> {
                val on = args!![0] as Boolean
                if (on != scrubMode) {
                    scrubMode = on
                    calls += if (on) "scrub on" else "scrub off"
                    if (wantsToPlay && state == Player.STATE_READY) listener.onIsPlayingChanged(!on)
                }
                null
            }
            "seekTo" -> {
                position = args!!.last() as Long
                calls += "seek $position"
                if (state != Player.STATE_IDLE) enter(Player.STATE_BUFFERING)
                null
            }
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Float.TYPE -> 1f
                else -> null
            }
        }
    } as ExoPlayer

    private fun enter(next: Int) {
        if (next == state) return
        val was = player.isPlaying
        state = next
        listener.onPlaybackStateChanged(next)
        if (player.isPlaying != was) listener.onIsPlayingChanged(player.isPlaying)
    }

    @Before fun setup() {
        app.getSharedPreferences("twig_prefs", 0).edit().clear().commit()
        Prefs.setScrubPreview(app, true)
        FsRegistry.register(object : com.twig.core.FileSystem by LocalFileSystem() {
            override val scheme = this@VideoScrubTest.scheme
            override fun list(dir: XFile) = emptyList<XFile>()
            override fun openRandom(file: XFile) = throw java.io.IOException("not in this test")
        })
    }

    @After fun cleanup() {
        controller.destroy()
        FsRegistry.unregister(scheme)
    }

    /** Lets the activity build its real player for its listener, then puts the recording one in its place. */
    private fun open(lengthMs: Long = 30_000, at: Long = 10_000) {
        controller = Robolectric.buildActivity(MediaPlayerActivity::class.java,
            Intent(app, MediaPlayerActivity::class.java)
                .putExtra("scheme", scheme).putExtra("path", "/clip.mp4").putExtra("name", "clip.mp4")).create()
        ReflectionHelpers.callInstanceMethod<Any?>(activity, "preparePlayer",
            from(android.view.SurfaceHolder::class.java, null), from(java.lang.Boolean.TYPE, false),
            from(java.lang.Boolean.TYPE, false), from(java.lang.Long.TYPE, 0L))
        val real = ReflectionHelpers.getField<ExoPlayer>(activity, "player")
        val listeners = ReflectionHelpers.getField<Any>(real, "listeners")
        listener = ReflectionHelpers.getField<Iterable<Any>>(listeners, "listeners")
            .map { ReflectionHelpers.getField<Any>(it, "listener") }.filterIsInstance<Player.Listener>()
            .first { it.javaClass.name.startsWith(MediaPlayerActivity::class.java.name) }
        real.release()
        // The listener compares with the player it was made for.
        listener.javaClass.declaredFields.first { it.type == ExoPlayer::class.java }
            .apply { isAccessible = true }.set(listener, player)
        ReflectionHelpers.setField(activity, "player", player)
        ReflectionHelpers.setField(activity, "prepared", true)
        ReflectionHelpers.setField(activity, "sourceReady", true)
        ReflectionHelpers.setField(activity, "sourceFailed", false)
        duration = lengthMs; position = at
        seek.max = lengthMs.toInt()
        root.layout(0, 0, 1080, 2000)
        seek.layout(0, 0, 1000, 100)
        loading.visibility = View.GONE
        calls.clear()
    }

    private fun touchSeek(action: Int, x: Float) = MotionEvent.obtain(0L, 0L, action, x, 50f, 0).run {
        seek.onTouchEvent(this); recycle()
    }

    private fun touchPicture(action: Int, x: Float) = MotionEvent.obtain(0L, 0L, action, x, 900f, 0).run {
        root.dispatchTouchEvent(this); recycle()
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun playIcon() = shadowOf(activity.findViewById<ImageButton>(R.id.btn_play).drawable).createdFromResId

    @Test fun `the seek bar shows every position and continues exactly at the last one`() {
        open()
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_MOVE, 500f)
        touchSeek(MotionEvent.ACTION_MOVE, 200f)
        assertEquals("scrub on", calls.first())
        assertEquals(3, seeks.size)
        assertTrue(seeks.toString(), seeks[1] > seeks[0] && seeks[2] < seeks[0])
        touchSeek(MotionEvent.ACTION_UP, 700f)
        assertEquals(listOf("scrub off", "seek ${seeks.last()}"), calls.takeLast(2))
        assertEquals(seek.progress.toLong(), seeks.last())
        assertFalse(calls.toString(), "pause" in calls || "play" in calls)
    }

    @Test fun `one drag over the usable width goes through a whole clip`() {
        open(at = 0)
        touchPicture(MotionEvent.ACTION_DOWN, edge)
        touchPicture(MotionEvent.ACTION_MOVE, 540f)
        assertEquals(15_000, seeks.last())
        assertEquals("00:15.0  [+15.0s]", hint.text.toString())
        touchPicture(MotionEvent.ACTION_MOVE, 1080 - edge)
        assertEquals(29_900, seeks.last())
        touchPicture(MotionEvent.ACTION_CANCEL, 1080 - edge)
        assertEquals(listOf("scrub off", "seek 29900"), calls.takeLast(2))
    }

    @Test fun `a longer video shows whole seconds and covers three minutes`() {
        open(lengthMs = 600_000, at = 300_000)
        touchPicture(MotionEvent.ACTION_DOWN, 540f)
        touchPicture(MotionEvent.ACTION_MOVE, edge)
        assertEquals(210_000, seeks.last())
        assertEquals("03:30  [-90s]", hint.text.toString())
    }

    @Test fun `scrubbing does not look like a pause`() {
        open()
        listener.onIsPlayingChanged(true)
        assertEquals(R.drawable.ic_pause, playIcon())
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_MOVE, 500f)
        assertEquals(R.drawable.ic_pause, playIcon())
        touchSeek(MotionEvent.ACTION_UP, 500f)
        assertEquals("still loading the final position", R.drawable.ic_pause, playIcon())
        enter(Player.STATE_READY)
        assertEquals(R.drawable.ic_pause, playIcon())
        listener.onIsPlayingChanged(false)
        assertEquals("a real pause is shown again", R.drawable.ic_play, playIcon())
    }

    @Test fun `a paused video stays paused`() {
        open()
        wantsToPlay = false
        listener.onIsPlayingChanged(false)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_UP, 500f)
        enter(Player.STATE_READY)
        assertFalse(wantsToPlay)
        assertEquals(R.drawable.ic_play, playIcon())
    }

    @Test fun `a pause while the release still loads is shown`() {
        open()
        listener.onIsPlayingChanged(true)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_UP, 500f)
        wantsToPlay = false // another app takes the audio focus: no button of ours is involved
        enter(Player.STATE_READY)
        assertEquals(R.drawable.ic_play, playIcon())
    }

    @Test fun `the end neither restarts nor finishes the video until release`() {
        open()
        ReflectionHelpers.setField(activity, "loopVideo", true)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_MOVE, 1000f)
        assertEquals(29_900, seeks.last())
        enter(Player.STATE_ENDED)
        touchSeek(MotionEvent.ACTION_MOVE, 500f)
        assertEquals(3, seeks.size)
        assertFalse(calls.toString(), "play" in calls || 0L in seeks)
        touchSeek(MotionEvent.ACTION_UP, 500f)
        enter(Player.STATE_READY)
        enter(Player.STATE_ENDED)
        assertEquals("a real end loops again", listOf("seek 0", "play"), calls.takeLast(2))
    }

    @Test fun `the spinner waits until no picture came for half a second`() {
        open()
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        pass(400)
        assertEquals(View.GONE, loading.visibility)
        listener.onRenderedFirstFrame()
        pass(400)
        assertEquals("a picture restarts the wait", View.GONE, loading.visibility)
        pass(200)
        assertEquals(View.VISIBLE, loading.visibility)
        listener.onRenderedFirstFrame()
        assertEquals(View.GONE, loading.visibility)
        enter(Player.STATE_READY)
        pass(2_000)
        assertEquals(View.GONE, loading.visibility)
        touchSeek(MotionEvent.ACTION_UP, 600f)
        pass(400)
        assertEquals(View.GONE, loading.visibility)
        pass(200)
        assertEquals("a slow release shows it too", View.VISIBLE, loading.visibility)
    }

    @Test fun `long videos use keyframes while moving and the exact frame at rest`() {
        open(lengthMs = 1_680_000, at = 0)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_MOVE, 500f)
        assertEquals(10_000.0, parameters.fractionalSeekToleranceBefore!! * duration, 1.0)
        val held = seeks.last()
        pass(200)
        assertNull(parameters.fractionalSeekToleranceBefore)
        assertEquals(listOf(held, held), seeks.takeLast(2))
        val count = seeks.size
        pass(1_000)
        assertEquals("nothing more while resting", count, seeks.size)
    }

    @Test fun `in a long video speed decides between keyframes and exact frames`() {
        open(lengthMs = 1_680_000, at = 600_000) // a full-width drag covers three minutes
        touchPicture(MotionEvent.ACTION_DOWN, 540f)
        touchPicture(MotionEvent.ACTION_MOVE, 500f)
        for (x in 499 downTo 470) {
            pass(10)
            touchPicture(MotionEvent.ACTION_MOVE, x.toFloat()) // about 0.2 s of video each
            assertNotNull("fast at $x", parameters.fractionalSeekToleranceBefore)
        }
        for (x in 469 downTo 460) {
            pass(120)
            touchPicture(MotionEvent.ACTION_MOVE, x.toFloat())
        }
        assertNull("slow", parameters.fractionalSeekToleranceBefore)
    }

    @Test fun `short clips always use exact frames`() {
        open()
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_MOVE, 900f)
        assertNull(parameters.fractionalSeekToleranceBefore)
        val count = seeks.size
        pass(1_000)
        assertEquals(count, seeks.size)
    }

    @Test fun `a file without an index stays where it is and says so`() {
        open()
        seekable = false
        touchPicture(MotionEvent.ACTION_DOWN, 300f)
        touchPicture(MotionEvent.ACTION_MOVE, 700f)
        touchPicture(MotionEvent.ACTION_UP, 700f)
        pass(1_000)
        assertEquals("lifting the finger does not take the message away", View.VISIBLE, hint.visibility)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_MOVE, 700f)
        assertEquals("the marker stays", 10_000, seek.progress)
        touchSeek(MotionEvent.ACTION_UP, 700f)
        assertTrue(calls.toString(), calls.isEmpty())
        pass(1_000)
        assertEquals(View.VISIBLE, hint.visibility)
        assertEquals(app.getString(R.string.player_not_seekable), hint.text.toString())
        pass(1_000)
        assertEquals(View.GONE, hint.visibility)
    }

    @Test fun `a connection lost while scrubbing resumes where the finger let go`() {
        open()
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        ReflectionHelpers.setField(activity, "sourceFailed", true)
        state = Player.STATE_IDLE
        val before = seeks.size
        touchSeek(MotionEvent.ACTION_MOVE, 700f)
        assertEquals("nothing to seek in", before, seeks.size)
        touchSeek(MotionEvent.ACTION_UP, 700f)
        assertTrue(seek.progress > 18_000)
        assertEquals(seek.progress.toLong(), ReflectionHelpers.getField<Long>(activity, "retryPositionMs"))
    }

    @Test fun `a video loaded again under the finger is scrubbed further`() {
        open()
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        // As a decoder fallback leaves it: a new player that knows nothing of the scrub.
        ReflectionHelpers.setField(activity, "sourceReady", false)
        scrubMode = false
        touchSeek(MotionEvent.ACTION_MOVE, 700f)
        calls.clear()
        state = Player.STATE_BUFFERING
        enter(Player.STATE_READY)
        assertEquals(listOf("scrub on", "seek ${seek.progress}"), calls)
    }

    @Test fun `a failure after release is shown as stopped`() {
        open()
        listener.onIsPlayingChanged(true)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_UP, 700f)
        assertEquals(R.drawable.ic_pause, playIcon())
        listener.onPlayerError(androidx.media3.common.PlaybackException("broken", null,
            androidx.media3.common.PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        assertEquals(R.drawable.ic_play, playIcon())
    }

    @Test fun `letting go right after a jump leaves scrubbing for good`() {
        open(lengthMs = 1_680_000, at = 0)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_UP, 700f)
        val count = calls.size
        pass(1_000)
        assertEquals(calls.toString(), count, calls.size)
        assertFalse(scrubMode)
    }

    @Test fun `a large network file is not read ahead while scrubbing`() {
        open()
        val source = BufferedRandomSource(object : com.twig.core.RandomSource {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int) = length
            override fun length() = 1L shl 30
            override fun close() = Unit
        })
        fun readsAhead() = ReflectionHelpers.getField<Boolean>(source, "readAhead")
        ReflectionHelpers.setField(activity, "fsSrc", source)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        assertFalse(readsAhead())
        touchSeek(MotionEvent.ACTION_UP, 700f)
        assertTrue(readsAhead())
    }

    @Test fun `leaving the player ends a scrub`() {
        open()
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        controller.start().resume().pause()
        assertFalse(scrubMode)
        val before = calls.toList()
        touchSeek(MotionEvent.ACTION_MOVE, 1000f)
        touchSeek(MotionEvent.ACTION_UP, 1000f)
        assertEquals("the finger that is still down does nothing more", before, calls)
    }

    @Test fun `without the setting only the release seeks`() {
        Prefs.setScrubPreview(app, false)
        open(lengthMs = 600_000, at = 300_000)
        touchPicture(MotionEvent.ACTION_DOWN, 540f)
        touchPicture(MotionEvent.ACTION_MOVE, 270f)
        assertTrue(calls.toString(), calls.isEmpty())
        touchPicture(MotionEvent.ACTION_UP, 270f)
        assertEquals("a quarter of the width is 22.5 of 90 seconds", listOf("seek 277500"), calls)
        assertEquals("the spinner is immediate", View.VISIBLE, loading.visibility)
        enter(Player.STATE_READY)
        touchSeek(MotionEvent.ACTION_DOWN, 300f)
        touchSeek(MotionEvent.ACTION_MOVE, 500f)
        assertEquals(1, seeks.size)
        touchSeek(MotionEvent.ACTION_UP, 500f)
        assertEquals(2, seeks.size)
        assertFalse(scrubMode)
    }
}
