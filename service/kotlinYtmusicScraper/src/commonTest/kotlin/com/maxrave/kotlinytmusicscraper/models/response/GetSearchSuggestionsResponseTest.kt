package com.maxrave.kotlinytmusicscraper.models.response

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class GetSearchSuggestionsResponseTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun deserializesWhenFirstContentOmitsSearchSuggestionsSectionRenderer() {
        val raw =
            """
            {
              "contents": [
                {
                  "someUnknownRenderer": { "foo": "bar" }
                },
                {
                  "searchSuggestionsSectionRenderer": {
                    "contents": [
                      {
                        "searchSuggestionRenderer": {
                          "suggestion": {
                            "runs": [
                              { "text": "pequeno ", "navigationEndpoint": null },
                              { "text": "cidadao", "navigationEndpoint": null }
                            ]
                          },
                          "navigationEndpoint": {}
                        },
                        "musicResponsiveListItemRenderer": null
                      }
                    ]
                  }
                }
              ]
            }
            """.trimIndent()

        val parsed = json.decodeFromString<GetSearchSuggestionsResponse>(raw)
        val contents = assertNotNull(parsed.contents)
        assertEquals(2, contents.size)
        assertNull(contents[0].searchSuggestionsSectionRenderer)

        val queries =
            contents
                .mapNotNull { it.searchSuggestionsSectionRenderer }
                .flatMap { it.contents }
                .mapNotNull { item ->
                    item.searchSuggestionRenderer
                        ?.suggestion
                        ?.runs
                        ?.joinToString("") { it.text }
                        ?.takeIf { it.isNotEmpty() }
                }
        assertEquals(listOf("pequeno cidadao"), queries)
    }
}
