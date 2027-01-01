package com.flametv.data.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface MediaItemDao {

    @Query("SELECT * FROM media_items ORDER BY lastPlayedAt DESC, addedAt DESC")
    fun observeAll(): Flow<List<MediaItemEntity>>

    @Query("SELECT * FROM media_items")
    suspend fun getAll(): List<MediaItemEntity>

    @Query("SELECT * FROM media_items WHERE isTv = 0 ORDER BY title ASC")
    fun observeMovies(): Flow<List<MediaItemEntity>>

    @Query("SELECT * FROM media_items WHERE isTv = 1 ORDER BY title ASC, season ASC, episode ASC")
    fun observeEpisodes(): Flow<List<MediaItemEntity>>

    @Query("SELECT * FROM media_items WHERE positionMs > 30000 AND durationMs > 0 AND positionMs < durationMs - 60000 ORDER BY lastPlayedAt DESC")
    fun observeContinueWatching(): Flow<List<MediaItemEntity>>

    @Query("SELECT * FROM media_items ORDER BY addedAt DESC")
    fun observeRecentlyAdded(): Flow<List<MediaItemEntity>>

    @Query("SELECT * FROM media_items WHERE id = :id")
    suspend fun getById(id: Int): MediaItemEntity?

    @Query("SELECT * FROM media_items WHERE url = :url")
    suspend fun getByUrl(url: String): MediaItemEntity?

    /** All files belonging to one show, numerically ordered by season/episode. */
    @Query(
        """SELECT * FROM media_items WHERE isTv = 1 AND (tmdbId = :tmdbId OR (tmdbId IS NULL AND LOWER(title) = LOWER(:title)))
           ORDER BY season ASC, episode ASC"""
    )
    fun observeShowEpisodes(tmdbId: Int?, title: String): Flow<List<MediaItemEntity>>

    @Query("SELECT DISTINCT season FROM media_items WHERE isTv = 1 AND (tmdbId = :tmdbId OR (tmdbId IS NULL AND LOWER(title) = LOWER(:title))) AND season IS NOT NULL ORDER BY season ASC")
    fun observeShowSeasons(tmdbId: Int?, title: String): Flow<List<Int>>

    @Query("SELECT * FROM media_items WHERE LOWER(title) LIKE '%' || LOWER(:query) || '%' OR LOWER(fileName) LIKE '%' || LOWER(:query) || '%' ORDER BY title ASC, season ASC, episode ASC")
    fun observeSearch(query: String): Flow<List<MediaItemEntity>>

    @Query("UPDATE media_items SET positionMs = :positionMs, durationMs = :durationMs, lastPlayedAt = :now WHERE id = :id")
    suspend fun updateProgress(id: Int, positionMs: Long, durationMs: Long, now: Long = System.currentTimeMillis())

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<MediaItemEntity>): List<Long>

    @Update
    suspend fun update(item: MediaItemEntity)

    @Query("SELECT url FROM media_items")
    suspend fun allUrls(): List<String>

    @Query("DELETE FROM media_items WHERE url NOT IN (:keepUrls)")
    suspend fun deleteMissing(keepUrls: List<String>)

    /** Deletes only this server's stale items (URL host match, computed
     *  by the caller): syncing one library host must not prune titles
     *  that came from another host (e.g. phone Termux downloads). */
    @Query("DELETE FROM media_items WHERE url IN (:urls)")
    suspend fun deleteByUrls(urls: List<String>)

    @Query("DELETE FROM media_items")
    suspend fun deleteAll()
}
