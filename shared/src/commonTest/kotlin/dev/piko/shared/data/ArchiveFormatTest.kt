package dev.piko.shared.data

import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.TaskPhase
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArchiveFormatTest {

    @Test
    fun everyVolumeIsRecognisedIncludingTheFirst() {
        for (name in listOf("Show.part1.rar", "Show.PART001.RAR", "Show.part10.rar", "Pack.7z.001", "Pack.zip.002", "Pack.z01", "Old.r00")) {
            assertTrue(isArchiveVolume(name), name)
            assertFalse(isExtractableArchive(name), name)
        }
    }

    @Test
    fun namesThatOnlyLookLikeVolumesStayPlainArchives() {
        assertTrue(isExtractableArchive("part2.rar"))
        assertTrue(isExtractableArchive("Show.part.rar"))
        assertTrue(isExtractableArchive("Pack.ZIP"))
        assertTrue(isExtractableArchive("Movie.iso"))
        assertTrue(isExtractableArchive("Movie.ISO"))
        assertTrue(isExtractableArchive("Backup.tar.gz"))
        assertTrue(isExtractableArchive("Archive.tgz"))
        assertTrue(isExtractableArchive("Archive.bz2"))
        assertTrue(isExtractableArchive("Archive.xz"))
        assertTrue(isExtractableArchive("Installer.cab"))
        assertTrue(isExtractableArchive("Folder.tar"))
        assertFalse(isArchiveVolume("Episode.2019.mkv"))
        assertFalse(isExtractableArchive("zip"))
    }

    @Test
    fun fileStatRecognisesMimeTypesWithoutStandardExtension() {
        val isoByMime = FileStat(
            id = "iso-1",
            kind = FileKind.FILE,
            name = "disc-image",
            mimeType = "application/x-iso9660-image",
            phase = TaskPhase.COMPLETE,
        )
        assertTrue(isoByMime.isExtractableArchive)

        val video = FileStat(
            id = "vid-1",
            kind = FileKind.FILE,
            name = "movie.mkv",
            mimeType = "video/x-matroska",
            phase = TaskPhase.COMPLETE,
        )
        assertFalse(video.isExtractableArchive)
    }
}
