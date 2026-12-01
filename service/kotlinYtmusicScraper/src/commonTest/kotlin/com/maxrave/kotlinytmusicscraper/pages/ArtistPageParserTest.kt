package com.maxrave.kotlinytmusicscraper.pages

import com.maxrave.kotlinytmusicscraper.models.response.BrowseResponse
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val artistJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

class ArtistPageParserTest {
    @Test
    fun parsesMusicHeaderRendererWithoutCrashingOnMissingThumbnailOrSections() {
        val raw =
            """
            {
              "responseContext": {},
              "header": {
                "musicHeaderRenderer": {
                  "title": { "runs": [{ "text": "Indie Artist" }] }
                }
              },
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": []
                }
              }
            }
            """.trimIndent()

        val response = artistJson.decodeFromString<BrowseResponse>(raw)
        val page = parseArtistBrowseResponse("UC_INDIE", response)

        assertEquals("UC_INDIE", page.artist.id)
        assertEquals("Indie Artist", page.artist.title)
        assertEquals("", page.artist.thumbnail)
        assertTrue(page.sections.isEmpty())
    }

    @Test
    fun parsesMusicVisualHeaderRendererWhenForegroundThumbnailIsMissing() {
        val raw =
            """
            {
              "responseContext": {},
              "header": {
                "musicVisualHeaderRenderer": {
                  "title": { "runs": [{ "text": "Visual Artist" }] },
                  "thumbnail": {
                    "musicThumbnailRenderer": {
                      "thumbnail": {
                        "thumbnails": [{ "url": "https://example.com/banner.jpg", "width": 800, "height": 400 }]
                      }
                    }
                  }
                }
              },
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "content": {
                          "sectionListRenderer": {
                            "contents": []
                          }
                        }
                      }
                    }
                  ]
                }
              }
            }
            """.trimIndent()

        val response = artistJson.decodeFromString<BrowseResponse>(raw)
        val page = parseArtistBrowseResponse("UC_VISUAL", response)

        assertEquals("Visual Artist", page.artist.title)
        assertEquals("https://example.com/banner.jpg", page.artist.thumbnail)
        assertTrue(page.sections.isEmpty())
    }
}
