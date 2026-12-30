package nnomm.ui

import coil3.PlatformContext
import java.nio.file.Files
import kotlin.io.path.isDirectory
import kotlin.test.*
import nnomm.app.IMAGE_DISK_CACHE_MAX_BYTES
import nnomm.app.IMAGE_MEMORY_CACHE_MAX_BYTES
import nnomm.app.buildImageLoader
import nnomm.app.imageCacheDirectory

class ImageCacheTest {
    @Test
    fun imageLoaderConfiguresBoundedMemoryAndPersistentDiskCache() {
        val dir = Files.createTempDirectory("nnomm-coil-cache-")
        try {
            val cacheDir = dir.resolve("images")
            val loader = buildImageLoader(PlatformContext.INSTANCE, cacheDir)
            try {
                assertTrue(cacheDir.isDirectory())
                val mem = assertNotNull(loader.memoryCache)
                val disk = assertNotNull(loader.diskCache)
                assertEquals(IMAGE_MEMORY_CACHE_MAX_BYTES, mem.maxSize)
                assertEquals(IMAGE_DISK_CACHE_MAX_BYTES, disk.maxSize)
                assertEquals(
                    cacheDir.toAbsolutePath().normalize().toString(),
                    disk.directory.toNioPath().toAbsolutePath().normalize().toString(),
                )
            } finally {
                loader.shutdown()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun imageCacheDirectoryUsesLocalCacheLocations() {
        val homeOverride =
            imageCacheDirectory(
                env = mapOf("NNOMM_HOME" to "/tmp/nnomm-custom"),
                os = "Linux",
                userHome = "/home/tester",
            )
        assertTrue(homeOverride.toString().replace('\\', '/').endsWith("/tmp/nnomm-custom/cache/images"))

        val linuxXdg =
            imageCacheDirectory(
                env = mapOf("XDG_CACHE_HOME" to "/var/cache/tester"),
                os = "Linux",
                userHome = "/home/tester",
            )
        assertTrue(linuxXdg.toString().replace('\\', '/').endsWith("/var/cache/tester/NNOMM/images"))

        val linuxDefault =
            imageCacheDirectory(
                env = emptyMap(),
                os = "Linux",
                userHome = "/home/tester",
            )
        assertTrue(linuxDefault.toString().replace('\\', '/').endsWith("/home/tester/.cache/NNOMM/images"))

        val windowsLocal =
            imageCacheDirectory(
                env = mapOf("LOCALAPPDATA" to "C:/Users/tester/AppData/Local"),
                os = "Windows 11",
                userHome = "C:/Users/tester",
            )
        assertTrue(
            windowsLocal.toString().replace('\\', '/').endsWith("/AppData/Local/NNOMM/cache/images")
        )
    }
}
