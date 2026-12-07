package com.maxrave.ktorext.curl

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.url
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.ContentType
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CurlLoggerRedactionTest {
    @Test
    fun defaultConfigRedactsAuthCookieAndTokenHeaders() {
        val config = CurlLoggerConfig()
        assertTrue(config.enabled())
        assertTrue("authorization" in config.redactHeaders)
        assertTrue("cookie" in config.redactHeaders)
        assertTrue("set-cookie" in config.redactHeaders)
        assertTrue("x-hmac" in config.redactHeaders)
        assertTrue("client-token" in config.redactHeaders)
    }

    @Test
    fun buildCurlCommandReplacesSensitiveHeadersWithRedactedPlaceholder() =
        runBlocking {
            val request =
                HttpRequestBuilder().apply {
                    method = HttpMethod.Post
                    url("https://music.youtube.com/youtubei/v1/browse")
                    header("Authorization", "SAPISIDHASH super_secret_token")
                    header("Cookie", "SAPISID=secret_cookie; SID=123")
                    header("X-Client-Name", "67")
                }
            val redactSet = CurlLoggerConfig().redactHeaders.mapTo(mutableSetOf()) { it.lowercase() }
            val cmd =
                buildCurlCommand(
                    request = request,
                    content = TextContent("{}", ContentType.Application.Json),
                    redactHeaders = redactSet,
                    handleCompression = true,
                )
            assertFalse("super_secret_token" in cmd)
            assertFalse("secret_cookie" in cmd)
            assertTrue("Authorization: <redacted>" in cmd)
            assertTrue("Cookie: <redacted>" in cmd)
            assertTrue("X-Client-Name: 67" in cmd)
        }
}
