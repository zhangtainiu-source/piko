package dev.piko.shared.state

import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InfuseCoverAdapterTest {
    private fun file(
        name: String,
        size: Long = 100_000L,
        hash: String = "H_$name",
        mimeType: String = "image/jpeg",
    ) = FileStat(
        kind = FileKind.FILE,
        id = "id:$name",
        name = name,
        size = size.toString(),
        hash = hash,
        mimeType = mimeType,
    )

    @Test
    fun `isInfuseFolderCoverName matches folder image names case-insensitively`() {
        assertTrue(isInfuseFolderCoverName("folder.jpg"))
        assertTrue(isInfuseFolderCoverName("Folder.PNG"))
        assertTrue(isInfuseFolderCoverName("FOLDER.webp"))
        assertFalse(isInfuseFolderCoverName("folder.mp4"))
        assertFalse(isInfuseFolderCoverName("folder"))
        assertFalse(isInfuseFolderCoverName("poster.jpg"))
    }

    @Test
    fun `selectInfuseCoverSource skips when folder cover already exists`() {
        val existing = listOf(
            FileStat(kind = FileKind.FILE, id = "v", name = "movie.mp4", size = "5000000", hash = "HV", mimeType = "video/mp4"),
            file("cover.jpg", size = 300_000L, hash = "HI"),
            file("folder.png", size = 300_000L, hash = "HI"),
        )
        assertNull(selectInfuseCoverSource(existing))
    }

    @Test
    fun `selectInfuseCoverSource handles numeric single image and prefers matched cover among multiple images`() {
        val numericSingle = listOf(
            FileStat(kind = FileKind.FILE, id = "v", name = "SSIS-001.mp4", size = "5000000", hash = "HV", mimeType = "video/mp4"),
            file("1796973999123.png", size = 180_000L, hash = "HN", mimeType = "image/png"),
        )
        val pickedSingle = selectInfuseCoverSource(numericSingle)
        assertEquals("id:1796973999123.png", pickedSingle?.id)
        assertEquals("folder.png", infuseFolderCoverFileName(pickedSingle!!))

        val multiWithPairedCover = listOf(
            FileStat(kind = FileKind.FILE, id = "v", name = "JUFD-735.mp4", size = "8000000", hash = "HV", mimeType = "video/mp4"),
            file("jufd00735pl.jpg", size = 180_000L, hash = "H_COVER"),
            file("bonus-huge.jpg", size = 900_000L, hash = "H_BONUS"),
        )
        assertEquals("id:jufd00735pl.jpg", selectInfuseCoverSource(multiWithPairedCover)?.id)

        val multiNoPaired = listOf(
            FileStat(kind = FileKind.FILE, id = "v", name = "clip.mp4", size = "8000000", hash = "HV", mimeType = "video/mp4"),
            file("1001.jpg", size = 120_000L, hash = "H1"),
            file("1002.webp", size = 650_000L, hash = "H2", mimeType = "image/webp"),
        )
        val pickedLargest = selectInfuseCoverSource(multiNoPaired)
        assertEquals("id:1002.webp", pickedLargest?.id)
        assertEquals("folder.webp", infuseFolderCoverFileName(pickedLargest!!))
    }

    @Test
    fun `redundantInfuseFolderCoverIds only hides folder cover matching same-folder image hash and size`() {
        val orig = file("1796973999123.jpg", size = 250_000L, hash = "abc123")
        val matchingCover = file("folder.jpg", size = 250_000L, hash = "ABC123")
        val differentSizeCover = file("Folder.png", size = 260_000L, hash = "ABC123", mimeType = "image/png")
        assertEquals(setOf(matchingCover.id), redundantInfuseFolderCoverIds(listOf(orig, matchingCover, differentSizeCover)))
    }
}
