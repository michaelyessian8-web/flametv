package com.flametv.data.repository

import android.content.Context
import com.flametv.BuildConfig
import com.flametv.server.FlameServer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "flametv_prefs")

data class ServerSettings(
    val serverUrl: String = "",
    /** Secondary remote/internet server URL (Tailscale or tunnel). Falls back
     *  to this when the primary (local) server is unreachable. */
    val remoteServerUrl: String = "",
    val username: String = "",
    val password: String = "",
    val tmdbApiKey: String = "",
    val torboxApiKey: String = "",
    /** Refresh key incremented to force TorBoxScreen to re-fetch library. */
    val torboxRefreshKey: String = "",
    /** Server auth token: generated on the client, copied to the Debian host's
     *  FLAMETV_AUTH_TOKEN env var. Required for remote (internet) access;
     *  local hotspot/LAN clients are auto-authorized. */
    val serverAuthToken: String = "",
    /** Auto-skip opening credits/recaps on TV episodes (player setting). */
    val autoSkipOpening: Boolean = false
)

/** Persists server URL/credentials + TMDB key in DataStore Preferences (tiny, no video data). */
class PreferencesRepository(context: Context) {
    private val appContext = context.applicationContext
    private val store = appContext.dataStore

    companion object {
        private val SERVER_URL = stringPreferencesKey("server_url")
        private val REMOTE_SERVER_URL = stringPreferencesKey("remote_server_url")
        private val USERNAME = stringPreferencesKey("username")
        private val PASSWORD = stringPreferencesKey("password")
        private val TMDB_KEY = stringPreferencesKey("tmdb_api_key")
        private val TORBOX_KEY = stringPreferencesKey("torbox_api_key")
        private val TORBOX_REFRESH_KEY = stringPreferencesKey("torbox_refresh_key")
        private val SERVER_AUTH_KEY = stringPreferencesKey("server_auth_token")
        private val HOST_SERVER = booleanPreferencesKey("host_server_enabled")
        private val AUTO_SKIP_OPENING = booleanPreferencesKey("auto_skip_opening")
    }

    val settings: Flow<ServerSettings> = store.data.map { p ->
        ServerSettings(
            // Canonical prewired server: a legacy saved :8100 URL (another
            // device's finished-files-only embedded server) is rewritten
            // to the unified :8000 server on the same host, so every
            // reader (sync, Play Now, updates, UI) sees the full server.
            serverUrl = FlameServer.normalize(p[SERVER_URL] ?: ""),
            remoteServerUrl = FlameServer.normalize(p[REMOTE_SERVER_URL] ?: ""),
            username = p[USERNAME] ?: "",
            password = p[PASSWORD] ?: "",
            // Fall back to the key baked in at build time (repo secret) so
            // fresh installs work without typing it; a pasted key overrides.
            tmdbApiKey = p[TMDB_KEY]?.takeIf { it.isNotBlank() }
                ?: BuildConfig.TMDB_API_KEY,
            torboxApiKey = p[TORBOX_KEY] ?: "",
            torboxRefreshKey = p[TORBOX_REFRESH_KEY] ?: "",
            serverAuthToken = p[SERVER_AUTH_KEY] ?: "",
            // Opening/recap auto-skip is permanently off: playback always
            // starts at the beginning with no surprise seek past the intro.
            autoSkipOpening = false
        )
    }

    /** Whether this device should host its built-in server. Persists the
     *  user's Start/Stop choice across app closes and updates. */
    val hostServerEnabled: Flow<Boolean> = store.data.map { p -> p[HOST_SERVER] ?: true }

    suspend fun setHostServerEnabled(enabled: Boolean) {
        store.edit { p -> p[HOST_SERVER] = enabled }
    }

    /** Auto-skip opening/recap is disabled; clear any legacy saved choice. */
    suspend fun setAutoSkipOpening(enabled: Boolean) {
        store.edit { p -> p.remove(AUTO_SKIP_OPENING) }
    }

    /**
     * Saves settings. When [mirrorForHosting] is true (user-entered in
     * Server Setup), the username/password are also mirrored into the
     * private SharedPreferences the built-in media server reads - that is
     * what protects THIS device's server on port 8100. Auto-discovered
     * credentials (another device's token) must pass false: they are for
     * connecting to that device, not for hosting on this one.
     */
    suspend fun save(settings: ServerSettings, mirrorForHosting: Boolean = true) {
        store.edit { p ->
            p[SERVER_URL] = FlameServer.normalize(settings.serverUrl)
            p[REMOTE_SERVER_URL] = FlameServer.normalize(settings.remoteServerUrl)
            p[USERNAME] = settings.username.trim()
            p[PASSWORD] = settings.password
            p[TMDB_KEY] = settings.tmdbApiKey.trim()
            p[TORBOX_KEY] = settings.torboxApiKey.trim()
            p[TORBOX_REFRESH_KEY] = settings.torboxRefreshKey.trim()
            p[SERVER_AUTH_KEY] = settings.serverAuthToken.trim()
            p[AUTO_SKIP_OPENING] = settings.autoSkipOpening
        }
        if (mirrorForHosting) {
            com.flametv.server.ServerAuth.mirrorExplicitCredentials(
                appContext, settings.username, settings.password
            )
        }
    }
}
