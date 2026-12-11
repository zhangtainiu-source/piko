package dev.piko.shared.data

import dev.piko.shared.smoke.FakePikPakServer
import dev.piko.shared.smoke.MemoryPreferences
import dev.piko.shared.smoke.awaitUntil
import dev.piko.shared.smoke.smoke
import io.github.nihildigit.pikpak.FileKind
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.imageThumbnailUrlOf
import io.github.nihildigit.pikpak.thumbnailUrlOf
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FolderImageCoverTest {
    @Test
    fun pickPreferredFolderImageCoverUrlFollowsFolderCoverPriorityAndHashFallback() {
        val plainSmall = FileStat(id = "i1", name = "1001.jpg", size = "100", hash = "H1", thumbnailLink = "https://cdn/1001.jpg")
        val plainLarge = FileStat(id = "i2", name = "2002.jpg", size = "500", hash = "H2", thumbnailLink = "")
        val coverNamed = FileStat(id = "i3", name = "ACZD-169_cover.jpeg", size = "200", hash = "H3", thumbnailLink = "https://cdn/cover.jpg")
        val infuseCover = FileStat(id = "i4", name = "folder.jpg", size = "150", hash = "H4", thumbnailLink = "https://cdn/folder.jpg")
        val video = FileStat(id = "v1", name = "ACZD-169.mp4", size = "999999", hash = "HV", thumbnailLink = "https://cdn/video.jpg")

        assertEquals(
            "https://cdn/folder.jpg",
            pickPreferredFolderImageCoverUrl("ACZD-169", listOf(video, plainSmall, plainLarge, coverNamed, infuseCover)),
        )
        assertEquals(
            "https://cdn/cover.jpg",
            pickPreferredFolderImageCoverUrl("ACZD-169", listOf(video, plainSmall, plainLarge, coverNamed)),
        )
        assertEquals(
            imageThumbnailUrlOf("H2"),
            pickPreferredFolderImageCoverUrl("ACZD-169", listOf(video, plainSmall, plainLarge)),
        )
        assertNull(pickPreferredFolderImageCoverUrl("ACZD-169", listOf(video)))
    }

    @Test
    fun withVaultCoversPrefersDirectFolderImageInMemoryAndSqliteTree() {
        val dir = Files.createTempDirectory("piko-folder-image-cover").toFile()
        val server = FakePikPakServer()
        val provider = server.provider()
        val repo = PikoDriveRepository(
            clientManager = provider,
            preferences = MemoryPreferences(),
            treeDatabaseFactory = DesktopPikoTreeDatabaseFactory(dir),
        )
        try {
            repo.enterAccount(provider.currentClient.value!!.account)
            val withImage = FileStat(kind = FileKind.FOLDER, id = "f-img", name = "NVH-003", thumbnailLink = "https://server/video-frame.jpg")
            val withoutImage = FileStat(kind = FileKind.FOLDER, id = "f-noimg", name = "PMGG-020", thumbnailLink = "https://server/fallback.jpg")
            repo.driveTreeIndex.putFolderListing("", listOf(withImage, withoutImage))
            repo.driveTreeIndex.putFolderListing(
                "f-img",
                listOf(
                    FileStat(id = "v-1", parentId = "f-img", name = "NVH-003.mp4", size = "5000", hash = "VH1", thumbnailLink = "https://server/v1.jpg"),
                    FileStat(id = "img-1", parentId = "f-img", name = "NVH-003_cover.jpeg", size = "300", hash = "IH1", thumbnailLink = "https://cdn/nvh-cover.jpg"),
                ),
            )
            repo.driveTreeIndex.putFolderListing(
                "f-noimg",
                listOf(
                    FileStat(id = "v-2", parentId = "f-noimg", name = "PMGG-020.mp4", size = "4000", hash = "VH2", thumbnailLink = "https://server/v2.jpg"),
                ),
            )

            val result = repo.withVaultCovers(listOf(withImage, withoutImage)).associateBy { it.id }
            assertEquals("https://cdn/nvh-cover.jpg", result.getValue("f-img").thumbnailLink)
            assertEquals("https://server/fallback.jpg", result.getValue("f-noimg").thumbnailLink)
        } finally {
            repo.enterAccount(null)
            dir.deleteRecursively()
        }
    }

    @Test
    fun withVaultCoversKeepsVaultCoverPriorityForVaultedFolders() = smoke {
        val manifest = """
            {"entries":[
              {"id":"v-entry","name":"movie.mp4","size":1000,"gcid":"VAULTGCID","addedAt":1759000000000}
            ]}
        """.trimIndent()
        val server = FakePikPakServer()
        val folder = server.addFolder("Archived")
        server.addFile(".piko-vault-v1-0123456789abcdef.json", folder.id, content = manifest.encodeToByteArray())
        server.addFile("folder.jpg", folder.id, content = ByteArray(16), hash = "REALIMG")
        val provider = server.provider()
        val repo = PikoDriveRepository(provider, MemoryPreferences())

        repo.listBrowsable(folder.id, PikoFileSortOrder.NAME_ASC).getOrThrow()
        repo.fetchVaultCover(folder.id)
        awaitUntil("归档目录状态可见") { folder.id in repo.vaultedFolders.value }

        val folderStat = FileStat(kind = FileKind.FOLDER, id = folder.id, name = folder.name, thumbnailLink = "https://server/default.jpg")
        val covered = repo.withVaultCovers(listOf(folderStat)).single()
        assertEquals(thumbnailUrlOf("VAULTGCID"), covered.thumbnailLink)
    }
}
