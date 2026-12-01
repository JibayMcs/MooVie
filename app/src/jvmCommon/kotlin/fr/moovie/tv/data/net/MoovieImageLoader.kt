package fr.moovie.tv.data.net

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.request.crossfade
import fr.moovie.tv.data.store.moovieCacheDir
import okio.Path.Companion.toOkioPath

/**
 * Chargeur d'images unique de l'application (Android et desktop) : cache
 * mémoire à ~15 % du tas autorisé, cache disque plafonné à 100 Mo dans le
 * dossier de cache de l'app, pas de fondu.
 */
fun moovieImageLoaderBuilder(context: PlatformContext): ImageLoader.Builder =
    ImageLoader.Builder(context)
        .memoryCache {
            MemoryCache.Builder()
                .maxSizeBytes((Runtime.getRuntime().maxMemory() * 0.15).toLong())
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(moovieCacheDir("images").toOkioPath())
                .maxSizeBytes(100L * 1024 * 1024)
                .build()
        }
        .crossfade(false)
