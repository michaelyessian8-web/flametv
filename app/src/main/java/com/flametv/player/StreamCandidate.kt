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
) {
    enum class Kind { LIBRARY, HOST_PLAY, LOCAL_TORRSERVER }
}
