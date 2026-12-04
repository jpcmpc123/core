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

    @Test
    fun parsesSongRowWhenLastFlexColumnIsPlayCountWithoutBrowseEndpoint() {
        val raw =
            """
            {
              "responseContext": {},
              "header": {
                "musicHeaderRenderer": {
                  "title": { "runs": [{ "text": "Test Artist" }] }
                }
              },
              "contents": {
                "singleColumnBrowseResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "content": {
                          "sectionListRenderer": {
                            "contents": [
                              {
                                "musicShelfRenderer": {
                                  "title": { "runs": [{ "text": "Top songs" }] },
                                  "contents": [
                                    {
                                      "musicResponsiveListItemRenderer": {
                                        "playlistItemData": { "videoId": "vid123" },
                                        "thumbnail": {
                                          "musicThumbnailRenderer": {
                                            "thumbnail": {
                                              "thumbnails": [{ "url": "https://example.com/t1.jpg", "width": 200, "height": 200 }]
                                            }
                                          }
                                        },
                                        "flexColumns": [
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Track Without Album Link" }] } } },
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Test Artist", "navigationEndpoint": { "browseEndpoint": { "browseId": "UC_ART" } } }] } } },
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "14M plays" }] } } }
                                        ]
                                      }
                                    },
                                    {
                                      "musicResponsiveListItemRenderer": {
                                        "playlistItemData": { "videoId": "vid456" },
                                        "thumbnail": {
                                          "musicThumbnailRenderer": {
                                            "thumbnail": {
                                              "thumbnails": [{ "url": "https://example.com/t2.jpg", "width": 200, "height": 200 }]
                                            }
                                          }
                                        },
                                        "flexColumns": [
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Track With Mid Album" }] } } },
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Test Artist" }] } } },
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "Greatest Album", "navigationEndpoint": { "browseEndpoint": { "browseId": "MPREb_12345" } } }] } } },
                                          { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [{ "text": "9M plays" }] } } }
                                        ]
                                      }
                                    }
                                  ]
                                }
                              }
                            ]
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
        val page = parseArtistBrowseResponse("UC_TEST", response)
        val songs = page.sections.single().items.filterIsInstance<com.maxrave.kotlinytmusicscraper.models.SongItem>()
        assertEquals(2, songs.size)
        assertEquals(null, songs[0].album)
        assertEquals("Greatest Album", songs[1].album?.name)
        assertEquals("MPREb_12345", songs[1].album?.id)
    }
}
