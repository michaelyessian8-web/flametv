package com.flametv.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.playerPrefsDataStore by preferencesDataStore(name = "flametv_player_prefs")

/** Persisted global player preferences (tiny key/value pairs, no media data). */
data class PlayerSettings(
    val preferredQuality: String = "Auto",
    val defaultBackend: String = "Auto",
    val preferLocalLibrary: Boolean = true,
    val seekSeconds: Int = 30,
    val playbackSpeed: Float = 1f,
    val autoHideControlsSec: Int = 3,
    val showDiagnostics: Boolean = false,
    val preferredAudioLanguage: String = "en",
    val preferredSubtitleLanguage: String = "en",
    val subtitleDelayMs: Long = 0L,
    val audioDelayMs: Long = 0L,
    val aspectRatio: String = "Fit",
    val sleepTimerMin: Int = 0,
    val autoPlayNext: Boolean = true,
    val controlsLocked: Boolean = false,
    val volumeBoost: Boolean = false,
    val wifiOnly: Boolean = false,
    /** Seconds of video kept buffered ahead while playing (60s by default). */
    val prebufferSec: Int = 120,
    /** Stream straight through with minimal buffering; no disk precache/read-ahead. */
    val noBuffer: Boolean = false,
    /** No-rebuffer: large ahead-cushion that keeps filling while playing. */
    val noRebuffer: Boolean = true,
    val downloadSpeedCapKbps: Int = 0,
    val lastWorkingSource: String = ""
)

class PlayerSettingsRepository(context: Context) {
    private val appContext = context.applicationContext
    private val store = appContext.playerPrefsDataStore

    val settings: Flow<PlayerSettings> = store.data.map { p ->
        PlayerSettings(
            preferredQuality = p[PREFERRED_QUALITY] ?: "P1080",
            defaultBackend = p[DEFAULT_BACKEND] ?: "Auto",
            preferLocalLibrary = p[PREFER_LOCAL] ?: true,
            seekSeconds = p[SEEK_SECONDS] ?: 30,
            playbackSpeed = p[PLAYBACK_SPEED] ?: 1f,
            autoHideControlsSec = p[AUTO_HIDE_CONTROLS] ?: 3,
            showDiagnostics = p[SHOW_DIAGNOSTICS] ?: false,
            preferredAudioLanguage = p[PREFERRED_AUDIO_LANG] ?: "en",
            preferredSubtitleLanguage = p[PREFERRED_SUB_LANG] ?: "en",
            subtitleDelayMs = p[SUBTITLE_DELAY_MS] ?: 0L,
            audioDelayMs = p[AUDIO_DELAY_MS] ?: 0L,
            aspectRatio = p[ASPECT_RATIO] ?: "Fit",
            sleepTimerMin = p[SLEEP_TIMER_MIN] ?: 0,
            autoPlayNext = p[AUTO_PLAY_NEXT] ?: true,
            controlsLocked = p[CONTROLS_LOCKED] ?: false,
            volumeBoost = p[VOLUME_BOOST] ?: false,
            wifiOnly = p[WIFI_ONLY] ?: false,
            prebufferSec = migratedPrebufferSec(p),
            noBuffer = p[NO_BUFFER] ?: false,
            noRebuffer = p[NO_REBUFFER] ?: true,
            downloadSpeedCapKbps = p[SPEED_CAP_KBPS] ?: 0,
            lastWorkingSource = p[LAST_WORKING_SOURCE] ?: ""
        )
    }

    /**
     * Read-ahead target. The old default (120s) was persisted on every device
     * that played a stream or changed a player option because [update] writes
     * all keys. Treat that legacy stored value as the old default and move it
     * to the new 60s target once; later explicit choices (including 120s) are
     * stored under [PREBUFFER_SEC] and honored.
     */
    private fun migratedPrebufferSec(p: androidx.datastore.preferences.core.Preferences): Int =
        p[PREBUFFER_SEC]
            ?: p[LEGACY_PREBUFFER_SEC]?.let { if (it == 120) 60 else it }
            ?: 120

    suspend fun update(transform: (PlayerSettings) -> PlayerSettings) {
        store.edit { p ->
            val s = transform(
                PlayerSettings(
                    preferredQuality = p[PREFERRED_QUALITY] ?: "P1080",
                    defaultBackend = p[DEFAULT_BACKEND] ?: "Auto",
                    preferLocalLibrary = p[PREFER_LOCAL] ?: true,
                    seekSeconds = p[SEEK_SECONDS] ?: 30,
                    playbackSpeed = p[PLAYBACK_SPEED] ?: 1f,
                    autoHideControlsSec = p[AUTO_HIDE_CONTROLS] ?: 3,
                    showDiagnostics = p[SHOW_DIAGNOSTICS] ?: false,
                    preferredAudioLanguage = p[PREFERRED_AUDIO_LANG] ?: "",
                    preferredSubtitleLanguage = p[PREFERRED_SUB_LANG] ?: "",
                    subtitleDelayMs = p[SUBTITLE_DELAY_MS] ?: 0L,
                    audioDelayMs = p[AUDIO_DELAY_MS] ?: 0L,
                    aspectRatio = p[ASPECT_RATIO] ?: "Fit",
                    sleepTimerMin = p[SLEEP_TIMER_MIN] ?: 0,
                    autoPlayNext = p[AUTO_PLAY_NEXT] ?: true,
                    controlsLocked = p[CONTROLS_LOCKED] ?: false,
                    volumeBoost = p[VOLUME_BOOST] ?: false,
                    wifiOnly = p[WIFI_ONLY] ?: false,
                    prebufferSec = migratedPrebufferSec(p),
                    noBuffer = p[NO_BUFFER] ?: false,
                    noRebuffer = p[NO_REBUFFER] ?: true,
                    downloadSpeedCapKbps = p[SPEED_CAP_KBPS] ?: 0,
                    lastWorkingSource = p[LAST_WORKING_SOURCE] ?: ""
                )
            )
            p[PREFERRED_QUALITY] = s.preferredQuality
            p[DEFAULT_BACKEND] = s.defaultBackend
            p[PREFER_LOCAL] = s.preferLocalLibrary
            p[SEEK_SECONDS] = s.seekSeconds
            p[PLAYBACK_SPEED] = s.playbackSpeed
            p[AUTO_HIDE_CONTROLS] = s.autoHideControlsSec
            p[SHOW_DIAGNOSTICS] = s.showDiagnostics
            p[PREFERRED_AUDIO_LANG] = s.preferredAudioLanguage
            p[PREFERRED_SUB_LANG] = s.preferredSubtitleLanguage
            p[SUBTITLE_DELAY_MS] = s.subtitleDelayMs
            p[AUDIO_DELAY_MS] = s.audioDelayMs
            p[ASPECT_RATIO] = s.aspectRatio
            p[SLEEP_TIMER_MIN] = s.sleepTimerMin
            p[AUTO_PLAY_NEXT] = s.autoPlayNext
            p[CONTROLS_LOCKED] = s.controlsLocked
            p[VOLUME_BOOST] = s.volumeBoost
            p[WIFI_ONLY] = s.wifiOnly
            p[PREBUFFER_SEC] = s.prebufferSec
            p[NO_BUFFER] = s.noBuffer
            p[NO_REBUFFER] = s.noRebuffer
            p[SPEED_CAP_KBPS] = s.downloadSpeedCapKbps
            p[LAST_WORKING_SOURCE] = s.lastWorkingSource
        }
    }

    companion object {
        val PREFERRED_QUALITY = stringPreferencesKey("player_preferred_quality")
        val DEFAULT_BACKEND = stringPreferencesKey("player_default_backend")
        val PREFER_LOCAL = booleanPreferencesKey("player_prefer_local_library")
        val SEEK_SECONDS = intPreferencesKey("player_seek_seconds")
        val PLAYBACK_SPEED = floatPreferencesKey("player_playback_speed")
        val AUTO_HIDE_CONTROLS = intPreferencesKey("player_auto_hide_controls_sec")
        val SHOW_DIAGNOSTICS = booleanPreferencesKey("player_show_diagnostics")
        val PREFERRED_AUDIO_LANG = stringPreferencesKey("player_preferred_audio_language")
        val PREFERRED_SUB_LANG = stringPreferencesKey("player_preferred_subtitle_language")
        val SUBTITLE_DELAY_MS = longPreferencesKey("player_subtitle_delay_ms")
        val AUDIO_DELAY_MS = longPreferencesKey("player_audio_delay_ms")
        val ASPECT_RATIO = stringPreferencesKey("player_aspect_ratio")
        val SLEEP_TIMER_MIN = intPreferencesKey("player_sleep_timer_min")
        val AUTO_PLAY_NEXT = booleanPreferencesKey("player_auto_play_next")
        val CONTROLS_LOCKED = booleanPreferencesKey("player_controls_locked")
        val VOLUME_BOOST = booleanPreferencesKey("player_volume_boost")
        val WIFI_ONLY = booleanPreferencesKey("player_wifi_only")
        // Bumped key so the legacy auto-persisted 120s default cannot pin old
        // installs (including TVs) to the old buffer rules.
        val PREBUFFER_SEC = intPreferencesKey("player_prebuffer_sec_v2")
        val NO_BUFFER = booleanPreferencesKey("player_no_buffer")
        val NO_REBUFFER = booleanPreferencesKey("player_no_rebuffer")
        val LEGACY_PREBUFFER_SEC = intPreferencesKey("player_prebuffer_sec")
        val SPEED_CAP_KBPS = intPreferencesKey("player_download_speed_cap_kbps")
        val V3_MIGRATED = booleanPreferencesKey("player_v3_prefs_migrated")
    val LAST_WORKING_SOURCE = stringPreferencesKey("player_last_working_source")
    }
    /** One-time upgrade: default to good quality (1080p preference) and a
     *  generous read-ahead so playback starts after buffering and rarely
     *  rebuffers. Applied once per install. */
    suspend fun migratePlaybackPrefs() {
        store.edit { p ->
            if (p[V3_MIGRATED] == true) return@edit
            p[PREBUFFER_SEC] = 120
            p[PREFERRED_QUALITY] = "P1080"
            p[V3_MIGRATED] = true
        }
    }

}
