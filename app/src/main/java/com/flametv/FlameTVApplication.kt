package com.flametv

import android.app.Application
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.flametv.server.AppNet
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Strict zero-footprint configuration for the Onn box:
 * Coil memory cache is preferred and the DISK cache is hard-capped at 30 MB,
 * so posters/backdrops can never fill the device. Video is never cached at all.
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
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .proxySelector(AppNet.proxySelector)
            .build()
        val imageLoader = ImageLoader.Builder(this)
            .okHttpClient(okHttp)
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
    }
}
