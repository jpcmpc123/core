package com.maxrave.data.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomMigration28To29Test {
    @Test
    fun migration28To29AddsIsUnavailableDefaultZeroWithoutFalsePositives() {
        val driver = BundledSQLiteDriver()
        val conn = driver.open(":memory:")
        try {
            // Exact v28 `song` table DDL from schemas/com.maxrave.data.db.MusicDatabase/28.json
            conn.execSQL(
                "CREATE TABLE IF NOT EXISTS `song` (`videoId` TEXT NOT NULL, `albumId` TEXT, `albumName` TEXT, `artistId` TEXT, `artistName` TEXT, `duration` TEXT NOT NULL, `durationSeconds` INTEGER NOT NULL, `isAvailable` INTEGER NOT NULL, `isExplicit` INTEGER NOT NULL, `likeStatus` TEXT NOT NULL, `thumbnails` TEXT, `title` TEXT NOT NULL, `videoType` TEXT NOT NULL, `category` TEXT, `resultType` TEXT, `liked` INTEGER NOT NULL, `totalPlayTime` INTEGER NOT NULL, `downloadState` INTEGER NOT NULL, `favoriteAt` INTEGER, `downloadedAt` INTEGER, `inLibrary` INTEGER NOT NULL, `canvasUrl` TEXT, `canvasThumbUrl` TEXT, PRIMARY KEY(`videoId`))",
            )
            // Legacy valid song row where isAvailable was hardcoded to 0 (false)
            conn.execSQL(
                "INSERT INTO `song` VALUES ('legacy1', NULL, NULL, NULL, NULL, '3:00', 180, 0, 0, 'INDIFFERENT', NULL, 'Legacy Track', 'MUSIC_VIDEO_TYPE_ATV', NULL, NULL, 0, 0, 0, NULL, NULL, 0, NULL, NULL)",
            )

            // Apply AutoMigration(28 -> 29) DDL
            conn.execSQL("ALTER TABLE `song` ADD COLUMN `isUnavailable` INTEGER NOT NULL DEFAULT 0")

            conn.prepare("SELECT videoId, isAvailable, isUnavailable FROM `song` WHERE videoId = 'legacy1'").use { stmt ->
                assertTrue(stmt.step())
                assertEquals("legacy1", stmt.getText(0))
                assertEquals(0L, stmt.getLong(1)) // legacy isAvailable remains 0
                assertEquals(0L, stmt.getLong(2)) // new isUnavailable defaults to 0 (false)
                assertFalse(stmt.step())
            }
        } finally {
            conn.close()
        }
    }

    @Test
    fun exportedSchema29JsonDeclaresIsUnavailableWithDefaultZero() {
        val candidates =
            listOf(
                File("schemas/com.maxrave.data.db.MusicDatabase/29.json"),
                File("core/data/schemas/com.maxrave.data.db.MusicDatabase/29.json"),
            )
        val schema29 = candidates.firstOrNull { it.exists() }
        assertTrue(schema29 != null, "Expected Room schema 29.json to be generated in ${candidates.map { it.path }}")
        val text = schema29.readText()
        assertTrue(text.contains("\"version\": 29"), "Schema version must be 29")
        assertTrue(text.contains("\"fieldPath\": \"isUnavailable\""), "Schema must contain isUnavailable field")
        assertTrue(text.contains("\"defaultValue\": \"0\""), "isUnavailable must have SQL defaultValue 0")
    }
}
