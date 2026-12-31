package com.flametv

import android.app.Application
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.flametv.player.StreamTransport

/**
 * Strict zero-footprint configuration for the Onn box:
 * Coil memory cache is preferred and the DISK cache is hard-capped at 30 MB,
 * so posters/backdrops can never fill the device. Playback chunks use one
 * separately bounded 350 MB SimpleCache in cacheDir (Android may reclaim it
 * under storage pressure), released on app termination.
 */
class FlameTVApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Always display English UI/metadata regardless of TV system locale.
        java.util.Locale.setDefault(java.util.Locale.ENGLISH)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            runCatching {
                getSystemService(android.content.Context.LOCALE_SERVICE)?.let { lm ->
                    val manager = lm as android.app.LocaleManager
                    manager.applicationLocales =
                        android.os.LocaleList.forLanguageTags("en")
                }
            }
        }
        // One pooled OkHttpClient for both posters and playback streams.
        val imageLoader = ImageLoader.Builder(this)
            .okHttpClient(StreamTransport.httpClient)

            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25) // 25% of available app memory, memory-first
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("coil_cache"))
                    .maxSizeBytes(30L * 1024 * 1024) // <-- strict 30 MB cap
                    .build()
            }
            .respectCacheHeaders(false)
            .build()
        coil.Coil.setImageLoader(imageLoader)
        StreamTransport.maybeClearOnLowStorage(this)
    }

    override fun onTerminate() {
        super.onTerminate()
        StreamTransport.releaseCache()
    }
}
