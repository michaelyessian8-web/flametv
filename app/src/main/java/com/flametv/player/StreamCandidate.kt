package com.flametv.player

/**
 * One playable source for a title, regardless of whether it is a local
 * library file, a host/addon /play URL, or a magnet that the phone-local
 * TorrServer has to turn into a URL when selected.
 *
 * LIBRARY and HOST_PLAY already carry a direct [url]. LOCAL_TORRSERVER
 * carries a [magnet] and is resolved lazily only when it is selected.
 */
data class StreamCandidate(
    val label: String,
    val kind: Kind,
    val url: String? = null,
    val magnet: String? = null,
    val mime: String? = null,
    val headers: Map<String, String> = emptyMap(),
    /** Resolved audio language hint ("en", "multi", ISO code, or ""). */
    val language: String = "",
    /** Quality hint parsed from the source label (4K/1080p/720p/etc.). */
    val quality: String = "",
    /** Codec hint (H.264/H.265/AV1/etc.). */
    val codec: String = "",
    val sizeBytes: Long = 0L,
    val seeders: Int = -1,
    val peers: Int = -1,
    val hdr: Boolean = false,
    val audioChannels: String = ""
) {
    enum class Kind { LIBRARY, HOST_PLAY, LOCAL_TORRSERVER }

    val badgeParts: List<String>
        get() = buildList {
            when (kind) {
                Kind.LIBRARY -> add("Local")
                Kind.HOST_PLAY -> add("Addon")
                Kind.LOCAL_TORRSERVER -> add("Torrent")
            }
            if (quality.isNotBlank()) add(quality)
            if (hdr) add("HDR")
            if (codec.isNotBlank()) add(codec)
            if (audioChannels.isNotBlank()) add(audioChannels)
            if (sizeBytes > 0L) add(formatSize())
            if (seeders > 0) add("👤 $seeders")
            if (peers > 0) add("⬇ $peers")
        }

    val badgeText: String get() = badgeParts.joinToString(" · ")

    private fun formatSize(): String {
        val mb = sizeBytes / (1024.0 * 1024.0)
        return if (mb >= 1024) "%.1f GB".format(mb / 1024.0) else "%.0f MB".format(mb)
    }
}
