package dev.piko.shared.upload

import kotlin.test.Test
import kotlin.test.assertEquals

class ClipboardImageNamingTest {
    @Test
    fun `subfolder first paste uses folder cover name and subsequent pastes use folder name sequence`() {
        val names = resolvePastedImageFileNames(
            folderName = "ACZD-169",
            isRootFolder = false,
            existingFileNames = listOf("ACZD-169.mp4"),
            extensions = listOf("jpg", "png", "webp"),
            timestampTag = "20261213_213000",
        )
        assertEquals(listOf("folder.jpg", "ACZD-169.png", "ACZD-169_2.webp"), names)
    }

    @Test
    fun `subfolder with existing folder cover skips folder name and avoids case-insensitive collisions`() {
        val names = resolvePastedImageFileNames(
            folderName = "ACZD-169",
            isRootFolder = false,
            existingFileNames = listOf("Folder.JPG", "aczd-169.jpg", "ACZD-169_2.jpg"),
            extensions = listOf(".JPEG", "jpg"),
            timestampTag = "20261213_213000",
        )
        assertEquals(listOf("ACZD-169_3.jpeg", "ACZD-169_4.jpg"), names)
    }

    @Test
    fun `root folder always uses timestamp names without creating folder cover`() {
        val names = resolvePastedImageFileNames(
            folderName = "我的网盘",
            isRootFolder = true,
            existingFileNames = listOf("paste_20261213_213000.jpg"),
            extensions = listOf("jpg", "png"),
            timestampTag = "20261213_213000",
        )
        assertEquals(listOf("paste_20261213_213000_2.jpg", "paste_20261213_213000_3.png"), names)
    }

    @Test
    fun `illegal folder characters are cleaned and empty name falls back to timestamp`() {
        val cleaned = resolvePastedImageFileNames(
            folderName = "  A/B:C... ",
            isRootFolder = false,
            existingFileNames = listOf("folder.png"),
            extensions = listOf("unknown_ext"),
            timestampTag = "20261213_213000",
        )
        assertEquals(listOf("ABC.jpg"), cleaned)

        val fallback = resolvePastedImageFileNames(
            folderName = "///...",
            isRootFolder = false,
            existingFileNames = listOf("folder.jpg"),
            extensions = listOf("png"),
            timestampTag = "20261213_213000",
        )
        assertEquals(listOf("paste_20261213_213000.png"), fallback)
    }
}
