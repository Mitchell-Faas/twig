package com.twig.app.ui

import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrubMathTest {
    private fun span(seconds: Long) = ScrubMath.spanMs(seconds * 1000) / 1000

    @Test fun `a full drag covers a short clip entirely and a long video in finer steps`() {
        assertEquals(4, span(4))
        assertEquals(30, span(30))
        assertEquals(120, span(120))
        assertEquals(180, span(180))
        assertEquals(180, span(600))
        assertEquals(180, span(1800))
        assertEquals(300, span(3000))
    }

    @Test fun `unknown and empty durations do not move`() {
        for (duration in listOf(C.TIME_UNSET, -1L, 0L)) {
            assertEquals(0, ScrubMath.spanMs(duration))
            assertEquals(5_000, ScrubMath.target(5_000, 400f, 900f, duration))
        }
        assertEquals(5_000, ScrubMath.target(5_000, 400f, 0f, 30_000))
    }

    @Test fun `the usable width goes from start to just before the end and back`() {
        assertEquals(29_900, ScrubMath.target(0, 900f, 900f, 30_000))
        assertEquals(15_000, ScrubMath.target(0, 450f, 900f, 30_000))
        assertEquals(0, ScrubMath.target(29_900, -900f, 900f, 30_000))
        assertEquals(29_900, ScrubMath.target(20_000, 5_000f, 900f, 30_000))
    }

    @Test fun `very long videos and very short clips stay in range`() {
        val day = 86_400_000L
        assertEquals(day / 10 * 9, ScrubMath.target(day, -900f, 900f, day))
        assertEquals(Long.MAX_VALUE / 10, ScrubMath.spanMs(Long.MAX_VALUE))
        assertEquals(0, ScrubMath.target(0, 900f, 900f, 50))
    }
}
