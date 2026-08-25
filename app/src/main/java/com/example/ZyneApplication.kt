package com.example

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.onesignal.OneSignal
import com.onesignal.debug.LogLevel

/**
 * Firebase initialization was removed here: after the Supabase migration,
 * no code path in this app calls any Firebase SDK anymore (see the final
 * migration audit in supabase/MIGRATION_GUIDE.md). The Firebase PROJECT
 * itself is untouched and still holds all its data as the migration
 * source/rollback path — only this app's client-side dependency on the
 * Firebase Android SDK was removed.
 *
 * OneSignal is initialized here as the app's ONLY push provider. It is NOT
 * yet associated with a specific Zyne user at this point (that happens in
 * ZyneRepository.loginWithGoogle / logout via OneSignal.login/.logout —
 * using the permanent Zyne User ID, never a random ID, per the requirement
 * that push identity trace: Supabase Auth UID -> Zyne User ID -> OneSignal).
 */
const val ONESIGNAL_APP_ID = "bc89603e-62cb-463b-8357-cad04baf12c9"

class ZyneApplication : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        OneSignal.Debug.logLevel = LogLevel.WARN
        OneSignal.initWithContext(this, ONESIGNAL_APP_ID)
        // NOTE: runtime POST_NOTIFICATIONS permission request (Android 13+)
        // happens in MainActivity, not here — permission prompts must be
        // triggered from an Activity context, not Application.onCreate().
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(50L * 1024 * 1024) // 50 MB
                    .build()
            }
            .respectCacheHeaders(false)
            .crossfade(true)
            .build()
    }
}
