package nnomm.ui

import coil3.PlatformContext
import java.nio.file.Files
import kotlin.io.path.isDirectory
import kotlin.test.*
import nnomm.app.IMAGE_DISK_CACHE_MAX_BYTES
import nnomm.app.IMAGE_MEMORY_CACHE_MAX_BYTES
import nnomm.app.buildImageLoader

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
                assertEquals(cacheDir.toAbsolutePath().normalize().toString(), disk.directory.toNioPath().toAbsolutePath().normalize().toString())
            } finally {
                loader.shutdown()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
