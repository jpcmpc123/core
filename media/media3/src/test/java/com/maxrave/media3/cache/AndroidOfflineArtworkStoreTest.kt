package com.maxrave.media3.cache

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AndroidOfflineArtworkStoreTest {
    private val validJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 5, 6, 7, 8, 9, 10)

    private fun withStore(block: suspend (AndroidOfflineArtworkStore, File) -> Unit) =
        runBlocking {
            val dir = Files.createTempDirectory("offline-artwork-store-test").toFile()
            try {
                val store =
                    AndroidOfflineArtworkStore(
                        directory = dir,
                        httpClient = OkHttpClient(),
                        isOnline = { false },
                    )
                block(store, dir)
            } finally {
                dir.deleteRecursively()
            }
        }

    @Test
    fun promotesValidBytesAndResolvesAcrossResolutionsWithSingleFile() =
        withStore { store, dir ->
            val url240 = "https://lh3.googleusercontent.com/album1=w240-h240-l90-rj"
            val url800 = "https://lh3.googleusercontent.com/album1=w800-h800-l90-rj"
            val url544 = "https://lh3.googleusercontent.com/album1=w544-h544-l90-rj"

            assertTrue(store.tryPromoteBytes(url800, validJpeg))

            val p240 = store.findFilePath(url240)
            val p544 = store.findFilePath(url544)
            val p800 = store.findFilePath(url800)

            assertNotNull(p800)
            assertEquals(p800, p240)
            assertEquals(p800, p544)
            assertEquals(1, dir.listFiles()?.count { it.name.endsWith(".img") })
            assertEquals(validJpeg.size.toLong(), store.totalSizeBytes())
        }

    @Test
    fun rejectsNonImagePayload() =
        withStore { store, dir ->
            val url = "https://lh3.googleusercontent.com/bad=w800-h800"
            assertFalse(store.tryPromoteBytes(url, "<html>error</html>".encodeToByteArray()))
            assertNull(store.findFilePath(url))
            assertEquals(0, dir.listFiles()?.count { it.name.endsWith(".img") } ?: 0)
        }

    @Test
    fun pruneOrphansRemovesUnusedFilesAndKeepsSharedAlbumArtwork() =
        withStore { store, _ ->
            val sharedAlbum240 = "https://lh3.googleusercontent.com/shared=w240-h240-l90-rj"
            val sharedAlbum800 = "https://lh3.googleusercontent.com/shared=w800-h800-l90-rj"
            val orphanUrl = "https://lh3.googleusercontent.com/orphan=w800-h800-l90-rj"

            assertTrue(store.tryPromoteBytes(sharedAlbum800, validJpeg))
            assertTrue(store.tryPromoteBytes(orphanUrl, validJpeg))

            // Keep shared album via a different resolution URL.
            val removed = store.pruneOrphans(setOf(sharedAlbum240))
            assertEquals(1, removed)
            assertNotNull(store.findFilePath(sharedAlbum800))
            assertNull(store.findFilePath(orphanUrl))
        }
}
