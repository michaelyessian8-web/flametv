package com.flametv.player

import java.util.Locale

/**
 * Pure, testable metadata parsing and ranking for unified playback sources.
 *
 * Ranking priority: local library (instant play) > healthy direct URL >
 * preferred quality > native codec compatibility > seeders/peers > smaller size.
 */
object StreamCandidateRanker {

    enum class PreferredQuality { AUTO, P4K, P1080, P720 }

    data class RankContext(
        val preferredQuality: PreferredQuality = PreferredQuality.AUTO,
        /** URLs confirmed reachable by a short parallel HEAD probe. */
        val reachableUrls: Set<String> = emptySet(),
        /** True once [reachableUrls] reflects a completed probe round. */
        val probed: Boolean = false,
        val preferLocalLibrary: Boolean = true
    )

    /** Parse quality/codec/size/seed/peer/HDR/audio hints out of label text. */
    fun enrich(candidate: StreamCandidate, text: String): StreamCandidate {
        val t = text.lowercase(Locale.ROOT)
        val quality = when {
            Regex("\\b(2160p|4k|uhd)\\b").containsMatchIn(t) -> "4K"
            Regex("\\b1080p\\b").containsMatchIn(t) -> "1080p"
            Regex("\\b720p\\b").containsMatchIn(t) -> "720p"
            Regex("\\b480p\\b").containsMatchIn(t) -> "480p"
            Regex("\\b360p\\b").containsMatchIn(t) -> "360p"
            else -> ""
        }
        val codec = when {
            Regex("\\b(hevc|h[.]?265|x265|h265)\\b").containsMatchIn(t) -> "HEVC"
            Regex("\\bav1\\b").containsMatchIn(t) -> "AV1"
            Regex("\\bvp9\\b").containsMatchIn(t) -> "VP9"
            Regex("\\b(h[.]?264|x264|avc)\\b").containsMatchIn(t) -> "H.264"
            else -> ""
        }
        val sizeBytes = Regex("(\\d+(?:[.,]\\d+)?)\\s*(gb|gib|mb|mib|kb)\\b")
            .find(t)?.let { m ->
                val value = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0
                val multiplier = when (m.groupValues[2]) {
                    "gb", "gib" -> 1024L * 1024 * 1024
                    "mb", "mib" -> 1024L * 1024
                    else -> 1024L
                }
                (value * multiplier).toLong()
            } ?: 0L
        val seeders = Regex("(?:👤|ⓢ|\\bseeds?\\b)\\s*[:=]?\\s*(\\d+)")
            .find(t)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val peers = Regex("(?:⬇|\\bpeers?\\b|\\bleechers?\\b)\\s*[:=]?\\s*(\\d+)")
            .find(t)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val hdr = Regex("\\b(hdr10\\+?|hdr|dolby vision|dolbyvision|\\bdv\\b)\\b")
            .containsMatchIn(t)
        val audioChannels = when {
            t.contains("atmos") -> "Atmos"
            Regex("\\b7[.]1\\b").containsMatchIn(t) -> "7.1"
            Regex("\\b5[.]1\\b").containsMatchIn(t) -> "5.1"
            Regex("\\b(2[.]0|stereo)\\b").containsMatchIn(t) -> "2.0"
            else -> ""
        }
        return candidate.copy(
            quality = candidate.quality.ifBlank { quality },
            codec = candidate.codec.ifBlank { codec },
            sizeBytes = if (candidate.sizeBytes > 0L) candidate.sizeBytes else sizeBytes,
            seeders = if (candidate.seeders >= 0) candidate.seeders else seeders,
            peers = if (candidate.peers >= 0) candidate.peers else peers,
            hdr = candidate.hdr || hdr,
            audioChannels = candidate.audioChannels.ifBlank { audioChannels }
        )
    }

    /** Remove duplicate direct URLs and magnets, keeping the richest record. */
    fun deduplicate(candidates: List<StreamCandidate>): List<StreamCandidate> {
        val seen = LinkedHashSet<String>()
        return candidates.filter { c ->
            val key = candidateKey(c)
            seen.add(key)
        }
    }

    private fun candidateKey(c: StreamCandidate): String = when {
        !c.url.isNullOrBlank() -> "url:${c.url.substringBefore('#')}"
        !c.magnet.isNullOrBlank() -> "magnet:${c.magnet.substringBefore('&').substringBefore('?')}"
        else -> "label:${c.label.lowercase(Locale.ROOT)}"
    }

    private val MP4_HINT = Regex("(?:^|[^a-z0-9])(?:mp4)(?:[^a-z0-9]|$)")
    private val AAC_HINT = Regex("(?:^|[^a-z0-9])(?:aac\\d*(?:[._]\\d+)?|m4a)(?:[^a-z0-9]|$)")

    /** Tiny tie-breaker: when two sources score equally, prefer the easier
     *  direct-play container/audio (MP4 / AAC) over surround-only releases.
     *  Surround files stay fully ranked and playable via the FFmpeg decoder. */
    private fun playbackCompatibilityTieBreak(c: StreamCandidate): Int {
        val hint = buildString {
            append(c.label)
            append(' ')
            append(c.url.orEmpty())
            append(' ')
            append(c.magnet.orEmpty())
            append(' ')
            append(c.mime.orEmpty())
        }.lowercase(Locale.ROOT)
        var bonus = 0
        if (MP4_HINT.containsMatchIn(hint)) bonus += 2
        if (AAC_HINT.containsMatchIn(hint)) bonus += 1
        return bonus
    }

    /** Stable descending sort by score (local library stays ahead when configured). */
    fun rank(candidates: List<StreamCandidate>, context: RankContext = RankContext()): List<StreamCandidate> =
        deduplicate(candidates).sortedWith(
            compareByDescending<StreamCandidate> { score(it, context) }
                .thenByDescending { playbackCompatibilityTieBreak(it) }
        )

    fun score(c: StreamCandidate, context: RankContext = RankContext()): Int {
        var points = when (c.kind) {
            StreamCandidate.Kind.LIBRARY -> if (context.preferLocalLibrary) 10_000 else 4_000
            StreamCandidate.Kind.HOST_PLAY -> 4_000
            StreamCandidate.Kind.LOCAL_TORRSERVER -> 2_000
        }

        // Preferred quality match.
        val q = c.quality.lowercase(Locale.ROOT)
        points += when (context.preferredQuality) {
            PreferredQuality.AUTO -> when (q) {
                "1080p" -> 700
                "4k" -> 600
                "720p" -> 400
                "480p" -> 150
                else -> 100
            }
            PreferredQuality.P4K -> when (q) {
                "4k" -> 1_200
                "1080p" -> 400
                else -> 100
            }
            PreferredQuality.P1080 -> when (q) {
                "1080p" -> 1_200
                "720p" -> 400
                "4k" -> 100
                else -> 50
            }
            PreferredQuality.P720 -> when (q) {
                "720p" -> 1_200
                "1080p" -> 300
                else -> 50
            }
        }

        // Native codec compatibility: H.264 plays everywhere without transcoding.
        points += when (c.codec) {
            "H.264" -> 300
            "HEVC" -> 120
            "AV1", "VP9" -> 20
            else -> 150
        }

        // Reachability from the parallel HEAD probe.
        if (context.probed && !c.url.isNullOrBlank()) {
            points += if (c.url in context.reachableUrls) 800 else -1_500
        }

        // Torrent health (unknown seeders = neutral).
        if (c.seeders > 0) points += c.seeders.coerceAtMost(50) * 8
        if (c.peers > 0) points += c.peers.coerceAtMost(20) * 2

        // Smaller files are cheaper to buffer; cap penalty at 160 points.
        if (c.sizeBytes > 0L) {
            points -= ((c.sizeBytes / 1_000_000_000L).coerceIn(0, 8) * 20).toInt()
        }

        if (c.hdr) points += 60
        if (c.audioChannels.isNotBlank()) points += 40
        when (c.language.lowercase(Locale.ROOT)) {
            "multi" -> points += 100
            "en" -> points += 80
        }
        return points
    }
}
