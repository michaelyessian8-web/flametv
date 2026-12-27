package com.flametv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamCandidateRankerTest {

    private fun candidate(
        label: String,
        kind: StreamCandidate.Kind,
        url: String? = null,
        magnet: String? = null,
        text: String = ""
    ) = StreamCandidateRanker.enrich(
        StreamCandidate(label = label, kind = kind, url = url, magnet = magnet),
        text
    )

    @Test
    fun enrichesMetadataFromLabel() {
        val c = candidate(
            "Torrentio", StreamCandidate.Kind.LOCAL_TORRSERVER,
            magnet = "magnet:?xt=urn:btih:abc",
            text = "1080p WEB-DL x264 5.1 👤 42 ⬇ 6 HDR 3.2 GB"
        )
        assertEquals("1080p", c.quality)
        assertEquals("H.264", c.codec)
        assertEquals(42, c.seeders)
        assertEquals(6, c.peers)
        assertEquals("5.1", c.audioChannels)
        assertTrue(c.hdr)
        assertTrue(c.sizeBytes > 2_000_000_000L)
        assertTrue(c.badgeText.contains("Local").not())
        assertTrue(c.badgeText.contains("Torrent"))
        assertTrue(c.badgeText.contains("1080p"))
        assertTrue(c.badgeText.contains("HDR"))
    }

    @Test
    fun localLibraryAlwaysRanksFirst() {
        val library = candidate("Library file", StreamCandidate.Kind.LIBRARY, url = "http://192.168.50.1:8000/a.mkv")
        val addon = candidate("Addon 4K", StreamCandidate.Kind.HOST_PLAY, url = "https://cdn.example/4k.mkv", text = "4K HEVC 👤 90")
        val ranked = StreamCandidateRanker.rank(listOf(addon, library))
        assertEquals(library, ranked.first())
    }

    @Test
    fun preferredQualityAndReachabilityWin() {
        val unreachable1080 = candidate("1080p", StreamCandidate.Kind.HOST_PLAY, url = "https://cdn.example/a", text = "1080p H.264")
        val reachable720 = candidate("720p", StreamCandidate.Kind.HOST_PLAY, url = "https://cdn.example/b", text = "720p H.264")
        val ranked = StreamCandidateRanker.rank(
            listOf(unreachable1080, reachable720),
            StreamCandidateRanker.RankContext(
                preferredQuality = StreamCandidateRanker.PreferredQuality.P720,
                reachableUrls = setOf("https://cdn.example/b"),
                probed = true
            )
        )
        assertEquals(reachable720, ranked.first())
    }

    @Test
    fun seedersBreakTiesAndDeduplicates() {
        val low = candidate("Torrentio", StreamCandidate.Kind.LOCAL_TORRSERVER, magnet = "magnet:?xt=urn:btih:low", text = "1080p 👤 2")
        val high = candidate("Torrentio", StreamCandidate.Kind.LOCAL_TORRSERVER, magnet = "magnet:?xt=urn:btih:high", text = "1080p 👤 60")
        val ranked = StreamCandidateRanker.rank(listOf(low, high, high.copy()))
        assertEquals(2, ranked.size)
        assertEquals(high, ranked.first())
    }
}
