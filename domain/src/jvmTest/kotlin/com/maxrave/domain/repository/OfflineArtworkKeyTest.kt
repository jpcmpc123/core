package com.maxrave.domain.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineArtworkKeyTest {
    @Test
    fun googleArtworkVariantsShareSameIdentityAndStorageKey() {
        val base = "https://lh3.googleusercontent.com/abc123"
        val variants =
            listOf(
                "$base=w128-h128-l90-rj",
                "$base=w240-h240-l90-rj",
                "$base=w400-h400-l90-rj",
                "$base=w544-h544-l90-rj",
                "$base=w800-h800-l90-rj",
                "$base=w800-h450-l90-rj",
                "$base=s240-c-k-c0x00ffffff-no-rj",
            )
        val keys = variants.map { OfflineArtworkKey.storageFileKey(it) }
        assertTrue(keys.all { it != null && it.length == 32 })
        assertEquals(1, keys.toSet().size)
        assertNotEquals(
            OfflineArtworkKey.storageFileKey("$base=w800-h800"),
            OfflineArtworkKey.storageFileKey("https://lh3.googleusercontent.com/other=w800-h800"),
        )
    }

    @Test
    fun ytimgVariantsAndLegacyHttpShareSameStorageKey() {
        val expected = OfflineArtworkKey.storageFileKey("https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg")
        assertNotNull(expected)
        assertEquals(expected, OfflineArtworkKey.storageFileKey("http://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"))
        assertEquals(expected, OfflineArtworkKey.storageFileKey("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"))
        assertEquals(expected, OfflineArtworkKey.storageFileKey("https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg"))
        assertEquals(expected, OfflineArtworkKey.storageFileKey("https://i.ytimg.com/vi_webp/dQw4w9WgXcQ/sddefault.webp"))
    }

    @Test
    fun invalidOrLocalUrlsReturnNullKey() {
        assertNull(OfflineArtworkKey.storageFileKey(""))
        assertNull(OfflineArtworkKey.storageFileKey("   "))
        assertNull(OfflineArtworkKey.storageFileKey("content://media/external/audio/albumart/1"))
        assertNull(OfflineArtworkKey.storageFileKey("file:///tmp/cover.jpg"))
    }

    @Test
    fun sizedDownloadUrlUpgradesHttpYtimgAndResizesGoogleHost() {
        assertEquals(
            "https://i.ytimg.com/vi/abc123/maxresdefault.jpg",
            OfflineArtworkKey.sizedDownloadUrl("http://i.ytimg.com/vi/abc123/maxresdefault.jpg"),
        )
        assertEquals(
            "https://lh3.googleusercontent.com/art=w800-h800-l90-rj",
            OfflineArtworkKey.sizedDownloadUrl("https://lh3.googleusercontent.com/art=w240-h240-l90-rj"),
        )
        assertEquals(
            "https://yt3.ggpht.com/avatar=s800-c-k",
            OfflineArtworkKey.sizedDownloadUrl("https://yt3.ggpht.com/avatar=s64-c-k"),
        )
    }

    @Test
    fun isValidImageBytesAcceptsSupportedFormatsAndRejectsGarbage() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0)
        val webp = "RIFF1234WEBP".encodeToByteArray()
        val gif = "GIF89a000000".encodeToByteArray()
        val avif = byteArrayOf(0, 0, 0, 0x1C, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte())

        assertTrue(OfflineArtworkKey.isValidImageBytes(jpeg))
        assertTrue(OfflineArtworkKey.isValidImageBytes(png))
        assertTrue(OfflineArtworkKey.isValidImageBytes(webp))
        assertTrue(OfflineArtworkKey.isValidImageBytes(gif))
        assertTrue(OfflineArtworkKey.isValidImageBytes(avif))

        assertFalse(OfflineArtworkKey.isValidImageBytes(byteArrayOf()))
        assertFalse(OfflineArtworkKey.isValidImageBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertFalse(OfflineArtworkKey.isValidImageBytes("<html>404 Not Found</html>".encodeToByteArray()))
    }
}
