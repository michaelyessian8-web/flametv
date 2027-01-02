package com.flametv.data.repository

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

/**
 * TorBox-cloud playback position.
 *
 * TorBox episodes are in-memory items (id 0, never a Room row), so the
 * regular library progress table can't hold them. Key by torrent id + file
 * id instead; small, no media data.
 */
private val Context.torboxPosStore by preferencesDataStore(name = "flametv_torbox_positions")

object TorboxPositionStore {
    private fun posKey(torrentId: Int, fileId: Int) =
        longPreferencesKey("torbox_pos_${torrentId}_$fileId")
    private fun durKey(torrentId: Int, fileId: Int) =
        longPreferencesKey("torbox_dur_${torrentId}_$fileId")

    /** Resume position in ms, or 0 when nothing/never played. */
    suspend fun get(context: Context, torrentId: Int, fileId: Int): Long {
        if (torrentId <= 0) return 0L
        val p = context.torboxPosStore.data.first()
        return p[posKey(torrentId, fileId)] ?: 0L
    }

    suspend fun save(
        context: Context,
        torrentId: Int,
        fileId: Int,
        positionMs: Long,
        durationMs: Long
    ) {
        if (torrentId <= 0) return
        context.torboxPosStore.edit { p ->
            // Treat the last ~30s (credits/end) as finished so the next
            // open starts at 0 instead of resuming at the tail.
            val finished = durationMs > 0L && positionMs >= durationMs - 30_000L
            if (positionMs > 0L && !finished) {
                p[posKey(torrentId, fileId)] = positionMs
                p[durKey(torrentId, fileId)] = durationMs
            } else {
                p.remove(posKey(torrentId, fileId))
                p.remove(durKey(torrentId, fileId))
            }
        }
    }

    suspend fun clear(context: Context, torrentId: Int, fileId: Int) =
        save(context, torrentId, fileId, 0L, 0L)
}