package dev.piko.shared.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectOriginalPlaybackTest {
    @Test
    fun nativeOriginalMediaContainersWithHttpUrlsAreEligible() {
        for (name in listOf("movie.mp4", "CLIP.MOV", "episode.m4v", "song.m4a", "track.mp3", "voice.aac", "sound.wav")) {
            val info = PlayableMediaInfo(
                fileId = "f1",
                name = name,
                gcid = "gcid-1",
                currentUrl = "https://cdn.example.com/media/$name",
                durationSeconds = 120L,
                currentResolution = ORIGINAL_QUALITY,
                availableVariants = emptyList(),
                isOrigin = true,
            )
            assertTrue(isDirectOriginalCandidate(info), name)
        }
    }

    @Test
    fun unsupportedContainersTranscodesImagesAndNonHttpUrlsAreExcluded() {
        for (name in listOf("movie.mkv", "clip.webm", "stream.ts", "old.avi", "photo.jpg", "pic.png")) {
            val info = PlayableMediaInfo(
                fileId = "f1",
                name = name,
                gcid = "gcid-1",
                currentUrl = "https://cdn.example.com/media/$name",
                durationSeconds = 120L,
                currentResolution = ORIGINAL_QUALITY,
                availableVariants = emptyList(),
                isOrigin = true,
            )
            assertFalse(isDirectOriginalCandidate(info), name)
        }

        val transcoded = PlayableMediaInfo(
            fileId = "f1",
            name = "movie.mp4",
            gcid = "gcid-1",
            currentUrl = "https://cdn.example.com/transcode.ts",
            durationSeconds = 120L,
            currentResolution = "1080",
            availableVariants = emptyList(),
            mediaId = "m1",
            isOrigin = false,
        )
        assertFalse(isDirectOriginalCandidate(transcoded))

        val localOrEmpty = PlayableMediaInfo(
            fileId = "f1",
            name = "movie.mp4",
            gcid = "gcid-1",
            currentUrl = "/var/mobile/movie.mp4",
            durationSeconds = 120L,
            currentResolution = ORIGINAL_QUALITY,
            availableVariants = emptyList(),
            isOrigin = true,
        )
        assertFalse(isDirectOriginalCandidate(localOrEmpty))
        assertFalse(isDirectOriginalCandidate(localOrEmpty.copy(currentUrl = "")))
    }

    @Test
    fun avPlayerNativeContainerHelperSeparatesNativeFromLegacyFormats() {
        for (name in listOf("movie.mp4", "CLIP.MOV", "episode.m4v", "stream.ts", "index.m3u8", "song.mp3", "audio.m4a", "lossless.flac", "noext")) {
            assertTrue(isAvPlayerNativeOriginalName(name), name)
        }
        for (name in listOf("old.wmv", "CLIP.WMV", "disc.avi", "movie.mkv", "clip.flv", "legacy.rmvb", "old.rm", "video.asf", "web.webm", "dvd.vob")) {
            assertFalse(isAvPlayerNativeOriginalName(name), name)
        }
    }
}
