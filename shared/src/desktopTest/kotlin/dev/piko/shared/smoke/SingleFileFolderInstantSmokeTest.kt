package dev.piko.shared.smoke

import dev.piko.shared.data.InstantMagnetRepository
import dev.piko.shared.data.OfflinePackTracker
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.data.PreviewTempFolder
import dev.piko.shared.state.InstantSaveOutcome
import dev.piko.shared.state.InstantSaveRecords
import dev.piko.shared.state.InstantSheetState
import dev.piko.shared.state.SaveTargetContext
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SingleFileFolderInstantSmokeTest {
    private fun singleFileResourceListBody(name: String, size: Long, gcid: String): String = buildJsonObject {
        put("list_id", "L")
        put("list", buildJsonObject {
            put("page_size", 500)
            put("resources", buildJsonArray {
                add(buildJsonObject {
                    put("id", "r-$name")
                    put("name", name)
                    put("file_size", size.toString())
                    put("is_dir", false)
                    put("meta", buildJsonObject { put("hash", gcid) })
                })
            })
        })
    }.toString()

    @Test
    fun singleFileCreateFolderTogglePersistsStripsExtensionAndSavesInsideNewFolder() = smoke { scope ->
        val server = FakePikPakServer()
        val target = server.addFolder("星越かなめ")
        val prefs = MemoryPreferences()
        val provider = server.provider()
        val drive = PikoDriveRepository(provider, prefs)
        val instant = InstantMagnetRepository(provider)
        val preview = PreviewTempFolder(provider, drive, instant, scope)
        val packs = OfflinePackTracker(instant, drive, prefs)
        val records = InstantSaveRecords(provider, null, scope)
        val targetCrumb = PikoPathBreadcrumb(target.id, target.name)
        fun sheet(magnet: String) = InstantSheetState(
            instantRepo = instant,
            driveRepo = drive,
            preferences = prefs,
            previewFolder = preview,
            packTracker = packs,
            saveRecords = records,
            scope = scope,
            initialMagnet = magnet,
            saveTargetContext = SaveTargetContext.fixed(targetCrumb),
        )

        val avMagnet = "magnet:?xt=urn:btih:" + "1".repeat(40)
        server.indexMagnet(avMagnet, singleFileResourceListBody("hhd800.com@ACZD-169.mp4", 4_400_000_000L, "GCID-ACZD169"))

        val first = sheet(avMagnet)
        awaitUntil("单文件番号磁链解析完成") { first.resolution != null && first.selectedEntryCount == 1 }
        assertTrue(first.offersCreateFolderForSingle)
        assertFalse(first.willCreateFolder)

        first.updateCreateFolderForSingle(true)
        awaitUntil("偏好已持久化") { prefs.createFolderForSingleFlow.value }
        assertTrue(first.willCreateFolder)
        assertEquals("ACZD-169", first.folderNameToSave)

        val savedOutcome = scope.async(start = CoroutineStart.UNDISPATCHED) { first.outcomes.first() }
        first.saveSelection()
        val outcome = assertIs<InstantSaveOutcome.InstantSaved>(savedOutcome.await())
        assertEquals("ACZD-169", outcome.target.name)
        val createdFolder = assertNotNull(server.children(target.id).firstOrNull { it.isFolder && it.name == "ACZD-169" })
        assertTrue(server.children(createdFolder.id).any { !it.isFolder && it.name == "ACZD-169.mp4" })

        // 普通无番号单文件：应记住开关状态并自动去掉扩展名作为默认目录名
        val plainMagnet = "magnet:?xt=urn:btih:" + "2".repeat(40)
        server.indexMagnet(plainMagnet, singleFileResourceListBody("clip.mp4", 12_000L, "GCID-CLIP"))
        val restored = sheet(plainMagnet)
        awaitUntil("新面板自动恢复开关并解析普通单文件") { restored.resolution != null && restored.createFolderForSingle }
        assertTrue(restored.willCreateFolder)
        assertEquals("clip", restored.folderNameToSave)
    }

    @Test
    fun singleSelectedNestedVideoInMultiFileTorrentCreatesFlatFolderWithoutExtraSubdir() = smoke { scope ->
        val server = FakePikPakServer()
        val target = server.addFolder("收藏")
        val prefs = MemoryPreferences().apply { createFolderForSingleFlow.value = true }
        val provider = server.provider()
        val drive = PikoDriveRepository(provider, prefs)
        val instant = InstantMagnetRepository(provider)
        val preview = PreviewTempFolder(provider, drive, instant, scope)
        val packs = OfflinePackTracker(instant, drive, prefs)
        val records = InstantSaveRecords(provider, null, scope)
        val targetCrumb = PikoPathBreadcrumb(target.id, target.name)

        val magnet = "magnet:?xt=urn:btih:" + "3".repeat(40)
        server.indexMagnet(
            magnet,
            resourceListBody(
                rootName = "NVH-003-U",
                files = listOf(
                    Triple("sub/NVH-003-U.mp4", 8_500_000_000L, "GCID-NVH003"),
                    Triple("最新位址獲取.txt", 136L, "GCID-AD"),
                ),
            ),
        )

        val state = InstantSheetState(
            instantRepo = instant,
            driveRepo = drive,
            preferences = prefs,
            previewFolder = preview,
            packTracker = packs,
            saveRecords = records,
            scope = scope,
            initialMagnet = magnet,
            saveTargetContext = SaveTargetContext.fixed(targetCrumb),
        )
        awaitUntil("多文件磁链解析并默认仅选正片") { state.resolution != null && state.createFolderForSingle }
        // 确保只选中唯一视频项
        for (i in state.items.indices) {
            val isVideo = state.items[i].file.name.endsWith(".mp4")
            val selected = i in state.selectedIndices
            if (isVideo != selected) state.toggleItem(i)
        }
        assertEquals(1, state.selectedEntryCount)
        assertTrue(state.offersCreateFolderForSingle)
        assertTrue(state.willCreateFolder)

        val savedOutcome = scope.async(start = CoroutineStart.UNDISPATCHED) { state.outcomes.first() }
        state.saveSelection()
        val outcome = assertIs<InstantSaveOutcome.InstantSaved>(savedOutcome.await())
        val folder = assertNotNull(server.children(target.id).firstOrNull { it.isFolder && it.id == outcome.target.id })
        val children = server.children(folder.id)
        assertTrue(children.none { it.isFolder && it.name == "sub" }, "单选嵌套视频新建文件夹时不应再多套一层 sub 子目录")
        assertTrue(children.any { !it.isFolder && it.name.endsWith(".mp4") })
    }
}
