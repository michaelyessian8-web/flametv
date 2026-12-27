package com.flametv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackStateUtilsTest {

    @Test
    fun seekClampsOnlyWhenDurationIsKnown() {
        assertEquals(45_000L, PlaybackStateUtils.clampSeek(45_000L, 0L))
        assertEquals(45_000L, PlaybackStateUtils.clampSeek(45_000L, 60_000L))
        assertEquals(60_000L, PlaybackStateUtils.clampSeek(90_000L, 60_000L))
        assertEquals(0L, PlaybackStateUtils.clampSeek(-5L, 60_000L))
    }

    @Test
    fun resumeHonorsStartOver() {
        assertEquals(0L, PlaybackStateUtils.clampResume(120_000L, 60_000L, true))
        assertEquals(60_000L, PlaybackStateUtils.clampResume(120_000L, 60_000L, false))
    }

    @Test
    fun retryDebounceWindow() {
        assertTrue(PlaybackStateUtils.shouldDebounce(1_000L, 700L))
        assertFalse(PlaybackStateUtils.shouldDebounce(1_500L, 700L))
        assertFalse(PlaybackStateUtils.shouldDebounce(1_000L, 0L))
    }

    @Test
    fun fallbackNeverLoopsThroughTriedSources() {
        val sources = listOf("a", "b", "c")
        assertEquals(1, PlaybackStateUtils.nextUntriedIndex(sources, 0, setOf("a")))
        assertEquals(2, PlaybackStateUtils.nextUntriedIndex(sources, 2, setOf("a", "b", "c")))
        assertEquals(-1, PlaybackStateUtils.nextUntriedIndex(sources, 0, setOf("a", "b", "c")))
        assertEquals(0, PlaybackStateUtils.nextUntriedIndex(sources, 2, setOf("b", "c")))
    }
}
