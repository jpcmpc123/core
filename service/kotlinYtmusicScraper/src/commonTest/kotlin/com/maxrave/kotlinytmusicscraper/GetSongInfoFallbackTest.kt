package com.maxrave.kotlinytmusicscraper

import com.maxrave.kotlinytmusicscraper.models.BrowseEndpoint
import com.maxrave.kotlinytmusicscraper.models.NavigationEndpoint
import com.maxrave.kotlinytmusicscraper.models.ReturnYouTubeDislikeResponse
import com.maxrave.kotlinytmusicscraper.models.Thumbnail
import com.maxrave.kotlinytmusicscraper.models.response.NextResponse
import com.maxrave.kotlinytmusicscraper.models.youtube.data.YouTubeDataPage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GetSongInfoFallbackTest {
    private fun nextResponseWith(
        author: String = "Laufey",
        channelId: String = "UC_LAUFEY",
        thumbUrl: String = "https://yt3.ggpht.com/avatar=s48-c-k",
        description: String = "Provided to YouTube by AWAL",
        uploadDate: String = "Sep 8, 2023",
        viewCountText: String = "12,345,678 views",
    ) = NextResponse(
        contents =
            NextResponse.Contents(
                singleColumnMusicWatchNextResultsRenderer = null,
                twoColumnWatchNextResults =
                    YouTubeDataPage.Contents.TwoColumnWatchNextResults(
                        results =
                            YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results(
                                results =
                                    YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results(
                                        content =
                                            listOf(
                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content(
                                                    videoPrimaryInfoRenderer =
                                                        YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoPrimaryInfoRenderer(
                                                            viewCount =
                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoPrimaryInfoRenderer.ViewCount(
                                                                    videoViewCountRenderer =
                                                                        YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoPrimaryInfoRenderer.ViewCount.VideoViewCountRenderer(
                                                                            viewCount =
                                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoPrimaryInfoRenderer.ViewCount.VideoViewCountRenderer.ViewCount(
                                                                                    simpleText = viewCountText,
                                                                                ),
                                                                        ),
                                                                ),
                                                            dateText =
                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoPrimaryInfoRenderer.DateText(
                                                                    simpleText = uploadDate,
                                                                ),
                                                        ),
                                                ),
                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content(
                                                    videoSecondaryInfoRenderer =
                                                        YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer(
                                                            owner =
                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer.Owner(
                                                                    videoOwnerRenderer =
                                                                        YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer.Owner.VideoOwnerRenderer(
                                                                            title =
                                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer.Owner.VideoOwnerRenderer.Title(
                                                                                    runs =
                                                                                        listOf(
                                                                                            YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer.Owner.VideoOwnerRenderer.Title.Run(
                                                                                                text = "$author - Topic",
                                                                                            ),
                                                                                        ),
                                                                                ),
                                                                            thumbnail =
                                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer.Owner.VideoOwnerRenderer.Thumbnail(
                                                                                    thumbnails = listOf(Thumbnail(thumbUrl, 48, 48)),
                                                                                ),
                                                                            subscriberCountText =
                                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer.Owner.VideoOwnerRenderer.SubscriberCountText(
                                                                                    simpleText = "3.79M subscribers",
                                                                                ),
                                                                            navigationEndpoint =
                                                                                NavigationEndpoint(
                                                                                    browseEndpoint = BrowseEndpoint(browseId = channelId),
                                                                                ),
                                                                        ),
                                                                ),
                                                            attributedDescription =
                                                                YouTubeDataPage.Contents.TwoColumnWatchNextResults.Results.Results.Content.VideoSecondaryInfoRenderer.AttributedDescription(
                                                                    content = description,
                                                                ),
                                                        ),
                                                ),
                                            ),
                                    ),
                            ),
                    ),
            ),
        continuationContents = null,
        currentVideoEndpoint = null,
    )

    @Test
    fun buildSongInfoFromNextPreservesArtistAndDescriptionWhenDislikeApiIsNull() {
        val info =
            buildSongInfoFromNext(
                videoId = "abc123",
                ytNext = nextResponseWith(),
                returnYouTubeDislikeResponse = null,
            )

        assertEquals("abc123", info.videoId)
        assertEquals("Laufey", info.author)
        assertEquals("UC_LAUFEY", info.authorId)
        assertEquals("https://yt3.ggpht.com/avatar=s544-c-k", info.authorThumbnail)
        assertEquals("Provided to YouTube by AWAL", info.description)
        assertEquals("Sep 8, 2023", info.uploadDate)
        assertEquals("3.79M subscribers", info.subscribers)
        assertEquals(12345678, info.viewCount)
        assertNull(info.like)
        assertNull(info.dislike)
    }

    @Test
    fun buildSongInfoFromNextPrefersReturnYouTubeDislikeCountsWhenAvailable() {
        val info =
            buildSongInfoFromNext(
                videoId = "abc123",
                ytNext = nextResponseWith(),
                returnYouTubeDislikeResponse =
                    ReturnYouTubeDislikeResponse(
                        dateCreated = "2023-09-08",
                        deleted = false,
                        dislikes = 120,
                        id = "abc123",
                        likes = 99000,
                        rating = 4.9,
                        viewCount = 15000000,
                    ),
            )

        assertEquals(15000000, info.viewCount)
        assertEquals(99000, info.like)
        assertEquals(120, info.dislike)
    }
}
