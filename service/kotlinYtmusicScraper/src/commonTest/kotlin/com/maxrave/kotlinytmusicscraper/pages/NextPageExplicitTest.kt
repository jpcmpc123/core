package com.maxrave.kotlinytmusicscraper.pages

import com.maxrave.kotlinytmusicscraper.models.MusicResponsiveListItemRenderer
import com.maxrave.kotlinytmusicscraper.models.PlaylistPanelRenderer
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val nextPageTestJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

class NextPageExplicitTest {
    @Test
    fun `fromMusicResponsiveListItemRenderer parses MUSIC_EXPLICIT_BADGE instead of hardcoding false`() {
        val explicitRendererJson =
            """
            {
              "badges": [
                {
                  "musicInlineBadgeRenderer": {
                    "icon": { "iconType": "MUSIC_EXPLICIT_BADGE" }
                  }
                }
              ],
              "flexColumns": [
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": { "runs": [{ "text": "Explicit Track" }] }
                  }
                },
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": { "runs": [{ "text": "Artist" }] }
                  }
                }
              ],
              "playlistItemData": { "videoId": "exp_pl_1" }
            }
            """.trimIndent()
        val cleanRendererJson =
            """
            {
              "flexColumns": [
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": { "runs": [{ "text": "Clean Track" }] }
                  }
                },
                {
                  "musicResponsiveListItemFlexColumnRenderer": {
                    "text": { "runs": [{ "text": "Artist" }] }
                  }
                }
              ],
              "playlistItemData": { "videoId": "clean_pl_1" }
            }
            """.trimIndent()

        val explicitItem =
            NextPage.fromMusicResponsiveListItemRenderer(
                nextPageTestJson.decodeFromString<MusicResponsiveListItemRenderer>(explicitRendererJson),
            )
        val cleanItem =
            NextPage.fromMusicResponsiveListItemRenderer(
                nextPageTestJson.decodeFromString<MusicResponsiveListItemRenderer>(cleanRendererJson),
            )

        assertNotNull(explicitItem)
        assertTrue(explicitItem.explicit)
        assertNotNull(cleanItem)
        assertFalse(cleanItem.explicit)
    }

    @Test
    fun `fromPlaylistPanelContent parses explicit badge on primary track and counterpart`() {
        val wrapperJson =
            """
            {
              "playlistPanelVideoWrapperRenderer": {
                "primaryRenderer": {
                  "playlistPanelVideoRenderer": {
                    "title": { "runs": [{ "text": "MV Title" }] },
                    "lengthText": { "runs": [{ "text": "3:15" }] },
                    "longBylineText": { "runs": [{ "text": "Artist" }] },
                    "videoId": "omv_1",
                    "selected": false,
                    "thumbnail": { "thumbnails": [{ "url": "https://img/1.jpg" }] },
                    "navigationEndpoint": {
                      "watchEndpoint": {
                        "videoId": "omv_1",
                        "watchEndpointMusicSupportedConfigs": {
                          "watchEndpointMusicConfig": { "musicVideoType": "MUSIC_VIDEO_TYPE_OMV" }
                        }
                      }
                    }
                  }
                },
                "counterpart": [
                  {
                    "counterpartRenderer": {
                      "playlistPanelVideoRenderer": {
                        "title": { "runs": [{ "text": "Audio Title" }] },
                        "lengthText": { "runs": [{ "text": "3:15" }] },
                        "longBylineText": { "runs": [{ "text": "Artist" }] },
                        "badges": [
                          {
                            "musicInlineBadgeRenderer": {
                              "icon": { "iconType": "MUSIC_EXPLICIT_BADGE" }
                            }
                          }
                        ],
                        "videoId": "atv_1",
                        "selected": false,
                        "thumbnail": { "thumbnails": [{ "url": "https://img/2.jpg" }] },
                        "navigationEndpoint": {
                          "watchEndpoint": {
                            "videoId": "atv_1",
                            "watchEndpointMusicSupportedConfigs": {
                              "watchEndpointMusicConfig": { "musicVideoType": "MUSIC_VIDEO_TYPE_ATV" }
                            }
                          }
                        }
                      }
                    }
                  }
                ]
              }
            }
            """.trimIndent()

        val songItem =
            NextPage.fromPlaylistPanelContent(
                nextPageTestJson.decodeFromString<PlaylistPanelRenderer.Content>(wrapperJson),
            )

        assertNotNull(songItem)
        assertFalse(songItem.explicit)
        assertNotNull(songItem.counterpart)
        assertTrue(songItem.counterpart!!.explicit)
    }
}
