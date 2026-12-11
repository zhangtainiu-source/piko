package dev.piko.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExternalPlayerUrlsTest {
    @Test
    fun preservesSignedUrlAsSingleParameter() {
        val source = "https://example.com/video.mp4?token=a%2Bb&name=中文 #1"
        val encoded = "https%3A%2F%2Fexample.com%2Fvideo.mp4%3Ftoken%3Da%252Bb%26name%3D%E4%B8%AD%E6%96%87%20%231"
        for (player in listOf("Infuse", "SenPlayer", "Rex", "VLC", "Outplayer")) {
            val result = requireNotNull(externalPlayerUrl(player, source))
            assertEquals(encoded, result.substringAfter("?url="))
        }
        assertEquals("nplayer-$source", externalPlayerUrl("nPlayer", source))
        assertNull(externalPlayerUrl("Unknown", source))
    }
}
