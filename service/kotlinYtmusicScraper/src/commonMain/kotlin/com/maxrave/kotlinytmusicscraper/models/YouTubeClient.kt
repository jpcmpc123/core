package com.maxrave.kotlinytmusicscraper.models

import kotlinx.serialization.Serializable

@Serializable
data class YouTubeClient(
    val clientName: String,
    val clientVersion: String,
    val api_key: String,
    val userAgent: String,
    val osVersion: String? = null,
    val referer: String? = null,
    val deviceMake: String? = null,
    val deviceModel: String? = null,
    val osName: String? = null,
    val timeZone: String? = null,
    val utcOffsetMinutes: Int? = null,
    val xClientName: Int? = null,
    val isYouTubeMusicClient: Boolean = false,
) {
    fun toContext(
        locale: YouTubeLocale,
        visitorData: String?,
    ) = Context(
        client =
            Context.Client(
                clientName = clientName,
                clientVersion = clientVersion,
                osVersion = osVersion,
                gl = locale.gl,
                hl = locale.hl,
                visitorData = visitorData,
                userAgent = userAgent,
                deviceMake = deviceMake,
                deviceModel = deviceModel,
                osName = osName,
                timeZone = timeZone,
                utcOffsetMinutes = utcOffsetMinutes,
            ),
    )

    companion object {
        private const val REFERER_YOUTUBE_MUSIC = "https://music.youtube.com/"

        const val USER_AGENT_WEB =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private const val USER_AGENT_ANDROID =
            "com.google.android.apps.youtube.music/7.27.52 (Linux; U; Android 11) gzip"
        private const val USER_AGENT_IOS = "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_6_0 like Mac OS X;)"
        private const val USER_AGENT_MWEB =
            "Mozilla/5.0 (iPad; CPU OS 16_7_10 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.6 Mobile/15E148 Safari/604.1,gzip(gfe)"

        val ANDROID_MUSIC =
            YouTubeClient(
                clientName = "ANDROID_MUSIC",
                clientVersion = "7.27.52",
                api_key = "AIzaSyAOghZGza2MQSZkY_zfZ370N-PUdXEo8AI",
                userAgent = USER_AGENT_ANDROID,
                osName = "Android",
                osVersion = "11",
                xClientName = 21,
                isYouTubeMusicClient = true,
            )

        /**
         * The YouTube Android app — used for live broadcasts, see Ytmusic.liveStreamPlayer. Version
         * and user agent follow yt-dlp's INNERTUBE_CLIENTS (master, 2026-10-01).
         */
        val ANDROID =
            YouTubeClient(
                clientName = "ANDROID",
                clientVersion = "21.26.364",
                api_key = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
                userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
                osName = "Android",
                osVersion = "11",
                xClientName = 3,
            )

        /**
         * Anonymous YouTube Android VR client — returns direct audio URLs (e.g. itag 251/140)
         * in a single JSON POST without web HTML/JS scraping or signatureCipher decoding.
         * Must always be called without account cookies and with an anonymous visitorData.
         */
        val ANDROID_VR =
            YouTubeClient(
                clientName = "ANDROID_VR",
                clientVersion = "1.65.10",
                api_key = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
                userAgent =
                    "com.google.android.apps.youtube.vr.oculus/1.65.10 " +
                        "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                deviceMake = "Oculus",
                deviceModel = "Quest 3",
                osName = "Android",
                osVersion = "12L",
                xClientName = 28,
            )

        /**
         * Anonymous YouTube VISIONOS 1.04 client — same InnerTube profile used by
         * BravePipeExtractor to fetch direct audio stream URLs without web HTML/JS scraping
         * or signatureCipher decoding. Must always be called without account cookies and with an
         * anonymous `visitor_id` visitorData.
         */
        val VISIONOS =
            YouTubeClient(
                clientName = "VISIONOS",
                clientVersion = "1.04",
                api_key = "",
                userAgent = "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; US)",
                deviceMake = "Apple",
                deviceModel = "RealityDevice17,1",
                osName = "visionOS",
                osVersion = "26.6.0.23O770",
                utcOffsetMinutes = 0,
                xClientName = 101,
            )

        fun visionOsUserAgent(countryCode: String?): String {
            val cc = countryCode?.takeIf { it.isNotBlank() } ?: "US"
            return "com.google.visionos.youtube/1.04(RealityDevice17,1; U; CPU visionOS 26_6_0 like Mac OS X; $cc)"
        }

        val WEB =
            YouTubeClient(
                clientName = "WEB",
                clientVersion = "2.20250312.04.00",
                api_key = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX3",
                userAgent = USER_AGENT_WEB,
            )

        val WEB_REMIX =
            YouTubeClient(
                clientName = "WEB_REMIX",
                clientVersion = "1.20260304.03.00",
                api_key = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30",
                userAgent = USER_AGENT_WEB,
                referer = REFERER_YOUTUBE_MUSIC,
                isYouTubeMusicClient = true,
            )

        val WEB_EMBEDDED =
            YouTubeClient(
                clientName = "WEB_EMBEDDED_PLAYER",
                clientVersion = "2.20260708.00.00",
                api_key = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30",
                userAgent = USER_AGENT_WEB,
                referer = "https://www.youtube.com/",
                xClientName = 56,
            )

        val WEB_CREATOR =
            YouTubeClient(
                clientName = "WEB_CREATOR",
                clientVersion = "1.20260708.06.00",
                api_key = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX30",
                userAgent = USER_AGENT_WEB,
                referer = "https://www.youtube.com/",
                xClientName = 62,
            )

        val TVHTML5_SIMPLY =
            YouTubeClient(
                clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                clientVersion = "2.0",
                api_key = "AIzaSyDCU8hByM-4DrUqRUYnGn-3llEO78bcxq8",
                userAgent = "Mozilla/5.0 (PlayStation; PlayStation 4/12.00) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.4 Safari/605.1.15",
                xClientName = 85,
            )

        val TVHTML5 =
            YouTubeClient(
                clientName = "TVHTML5",
                clientVersion = "5.20260707",
                api_key = "AIzaSyDCU8hByM-4DrUqRUYnGn-3llEO78bcxq8",
                deviceMake = "Samsung",
                deviceModel = "UKS9800",
                osName = "Tizen",
                osVersion = "2.4.0",
                userAgent = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
                xClientName = 7,
            )

        val IOS_PRODUCER =
            YouTubeClient(
                clientName = "IOS_PRODUCER",
                clientVersion = "0.147.945",
                api_key = "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
                deviceMake = "Apple",
                deviceModel = "iPhone16,2",
                osName = "iPhone",
                osVersion = "18.3.2.22D82",
                userAgent = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                xClientName = 92,
            )

        val IOS =
            YouTubeClient(
                clientName = "IOS",
                clientVersion = "21.26.4",
                deviceMake = "Apple",
                deviceModel = "iPhone16,2",
                userAgent = USER_AGENT_IOS,
                api_key = "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
                osName = "iPhone",
                osVersion = "18.6.22G90",
                timeZone = "UTC",
                utcOffsetMinutes = 0,
                xClientName = 5,
            )

        val MWEB =
            YouTubeClient(
                clientName = "MWEB",
                clientVersion = "2.20241202.07.00",
                api_key = "AIzaSyC9XL3ZjWddXya6X74dJoCTL-WEYFDNX3",
                userAgent = USER_AGENT_MWEB,
                timeZone = "UTC",
                utcOffsetMinutes = 0,
                xClientName = 2,
            )
    }
}

/**
 * YouTube Music clients (`WEB_REMIX`, `ANDROID_MUSIC`) report `loudnessDb` relative to `-7 LUFS`,
 * whereas standard YouTube clients (`ANDROID`, `IOS`, `TVHTML5`, `VISIONOS`, etc.) report it
 * relative to `-14 LUFS` — an exact `+7.0 dB` offset. Standardizes any non-Music client's
 * `loudnessDb` onto the YouTube Music `-7 LUFS` reference so fallback clients never introduce a
 * 7 dB jump in ReplayGain normalization.
 */
internal const val YOUTUBE_TO_YTMUSIC_LOUDNESS_OFFSET_DB = -7.0

fun normalizeLoudnessDbToYtMusicScale(
    client: YouTubeClient,
    rawLoudnessDb: Double?,
): Double? {
    if (rawLoudnessDb == null || !rawLoudnessDb.isFinite()) return rawLoudnessDb
    return if (client.isYouTubeMusicClient) {
        rawLoudnessDb
    } else {
        rawLoudnessDb + YOUTUBE_TO_YTMUSIC_LOUDNESS_OFFSET_DB
    }
}