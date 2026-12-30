package nnomm.app

import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import java.nio.file.Files
import java.nio.file.Path
import okio.Path.Companion.toOkioPath

internal const val IMAGE_MEMORY_CACHE_MAX_BYTES = 64L * 1024 * 1024
internal const val IMAGE_DISK_CACHE_MAX_BYTES = 128L * 1024 * 1024

internal fun imageCacheDirectory(
    env: Map<String, String> = System.getenv(),
    os: String = System.getProperty("os.name"),
    userHome: String = System.getProperty("user.home"),
): Path {
    env["NNOMM_HOME"]?.takeIf { it.isNotBlank() }?.let {
        return Path.of(it, "cache", "images").toAbsolutePath().normalize()
    }
    return if (os.startsWith("Windows", true)) {
        Path.of(env["LOCALAPPDATA"] ?: "$userHome/AppData/Local", "NNOMM", "cache", "images")
            .toAbsolutePath()
            .normalize()
    } else {
        Path.of(
                env["XDG_CACHE_HOME"]?.takeIf { it.isNotBlank() } ?: "$userHome/.cache",
                "NNOMM",
                "images",
            )
            .toAbsolutePath()
            .normalize()
    }
}

internal fun buildImageLoader(context: coil3.PlatformContext, cacheDir: Path): ImageLoader {
    Files.createDirectories(cacheDir)
    return ImageLoader.Builder(context)
        .memoryCache {
            MemoryCache.Builder().maxSizeBytes(IMAGE_MEMORY_CACHE_MAX_BYTES).build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.toOkioPath())
                .maxSizeBytes(IMAGE_DISK_CACHE_MAX_BYTES)
                .build()
        }
        .build()
}

internal fun configureImageLoader(cacheDir: Path) {
    SingletonImageLoader.setSafe { context -> buildImageLoader(context, cacheDir) }
}
