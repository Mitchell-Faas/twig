package com.twig.app.ui

import android.os.Handler
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.ScrubbingModeParameters
import kotlin.math.abs

/** How far a drag across the picture moves through the video. */
internal object ScrubMath {
    /** Stop just short of the end, so that reaching it with the finger does not complete the video. */
    private const val END_MARGIN_MS = 100L

    /** The time one full-width drag covers: a short clip entirely, a longer one in finer steps. */
    fun spanMs(durationMs: Long): Long =
        if (durationMs <= 0L) 0L else minOf(durationMs, maxOf(180_000L, durationMs / 10))

    fun clamp(positionMs: Long, durationMs: Long): Long =
        positionMs.coerceIn(0L, (durationMs - END_MARGIN_MS).coerceAtLeast(0L))

    fun target(startMs: Long, dx: Float, usableWidth: Float, durationMs: Long): Long {
        if (durationMs <= 0L || usableWidth <= 0f) return startMs.coerceAtLeast(0L)
        return clamp(startMs + (dx.toDouble() / usableWidth * spanMs(durationMs)).toLong(), durationMs)
    }
}

/**
 * Shows the picture under the finger, for both the seek bar and the drag across the video, through
 * media3's scrubbing mode. That mode keeps only the newest waiting seek and mutes the sound, so there
 * is no throttle here.
 *
 * In scrubbing mode the player reports that it is not playing, and a release still has to load its
 * final position. [busy] covers both, for callers that must not mistake that for a pause.
 */
@UnstableApi
internal class VideoScrubber(
    private val handler: Handler,
    private val player: () -> ExoPlayer?,
    private val setReadAhead: (Boolean) -> Unit,
    private val showSpinner: (Boolean) -> Unit,
) {
    var active = false
        private set
    private var settling = false
    val busy get() = active || settling

    /** Where the finger is, or -1 before its first move. */
    var target = -1L
        private set
    /** The finger moves through the video too fast to decode every exact frame. */
    private var skipping = false
    private var sampleMs = 0L
    private var sampleAt = 0L
    private var spinnerPending = false
    private val spinner = Runnable { spinnerPending = false; showSpinner(true) }
    private val settleOnTarget = Runnable { seek(target) }

    fun start() {
        val p = player() ?: return
        active = true
        settling = false
        target = -1L
        setReadAhead(false)
        p.setScrubbingModeEnabled(true)
    }

    /** [ready] is false while the video is reconnecting: the position then waits for [onSourceReady]. */
    fun move(positionMs: Long, durationMs: Long, ready: Boolean) {
        if (!active || positionMs == target) return
        // Decoding up to an exact frame takes too long to follow a finger that skips through a long
        // video. Show the nearest keyframe then, and the exact frame once the finger slows or rests.
        val now = SystemClock.uptimeMillis()
        val skipped = target < 0 || abs(positionMs - sampleMs) >= SKIP_MS
        if (skipped || now - sampleAt >= SKIP_WITHIN_MS) {
            skipping = skipped && durationMs > EXACT_UP_TO_MS
            sampleMs = positionMs
            sampleAt = now
        }
        target = positionMs
        handler.removeCallbacks(settleOnTarget)
        if (!ready) return
        seek(positionMs, tolerance = if (skipping) KEYFRAME_TOLERANCE_MS / durationMs else null)
        if (skipping) handler.postDelayed(settleOnTarget, REST_MS)
    }

    /** The video was loaded again under the finger, possibly in a new player: a decoder fallback. */
    fun onSourceReady() {
        if (!active) return
        player()?.setScrubbingModeEnabled(true)
        if (target >= 0) seek(target)
    }

    /** [tolerance]: how far from [positionMs] a keyframe may be, as a fraction of the video; null is exact. */
    private fun seek(positionMs: Long, tolerance: Double? = null) {
        val p = player() ?: return
        p.setScrubbingModeParameters(
            ScrubbingModeParameters.Builder().setFractionalSeekTolerance(tolerance, tolerance).build(),
        )
        p.seekTo(positionMs)
    }

    /** The finger is gone, also when the system took the touch away: continue from exactly there. */
    fun end() {
        if (!active) return
        handler.removeCallbacks(settleOnTarget)
        val p = player()
        // Before leaving scrubbing mode, which makes the player report that it plays again.
        settling = p != null && target >= 0 && p.playbackState != Player.STATE_IDLE
        active = false
        setReadAhead(true)
        p?.setScrubbingModeEnabled(false)
        if (target >= 0) p?.seekTo(target)
    }

    /** Forget the scrub without seeking: its video is gone. */
    fun reset() {
        active = false
        settling = false
        handler.removeCallbacks(settleOnTarget)
        cancelSpinner()
    }

    /** Only a picture that stays away for a while deserves a spinner; most arrive much sooner. */
    fun onBuffering() {
        if (spinnerPending) return
        spinnerPending = true
        handler.postDelayed(spinner, SPINNER_DELAY_MS)
    }

    fun onPicture() {
        cancelSpinner()
        showSpinner(false)
        // This was an earlier position: the player is already loading the next one.
        if (player()?.playbackState == Player.STATE_BUFFERING) onBuffering()
    }

    /** The player is done loading, or gave up. Returns true when this completes a release. */
    fun onSettled(): Boolean {
        cancelSpinner()
        return settling.also { settling = false }
    }

    private fun cancelSpinner() {
        spinnerPending = false
        handler.removeCallbacks(spinner)
    }

    private companion object {
        const val EXACT_UP_TO_MS = 180_000L
        /** Skipping means passing this much video... */
        const val SKIP_MS = 1_000L
        /** ...within this time. */
        const val SKIP_WITHIN_MS = 100L
        const val REST_MS = 150L
        /** Wide enough for the usual keyframe intervals; without one inside, media3 seeks to its edge. */
        const val KEYFRAME_TOLERANCE_MS = 10_000.0
        const val SPINNER_DELAY_MS = 500L
    }
}
