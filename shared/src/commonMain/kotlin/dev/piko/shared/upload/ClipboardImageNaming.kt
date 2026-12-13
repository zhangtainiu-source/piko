package dev.piko.shared.upload

import dev.piko.shared.data.DriveNames
import dev.piko.shared.state.INFUSE_COVER_IMAGE_EXTENSIONS
import dev.piko.shared.state.isInfuseFolderCoverName
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock

/**
 * 为从剪贴板直接粘贴到当前目录的图片生成上传文件名（命名策略 A，仅基于本地已有文件名判重，零额外网络请求）：
 * - 根目录：一律使用 `paste_<timestampTag>.<ext>`（重名或单次多张递增 `_2`、`_3`）；
 * - 普通子目录：
 *   1. 若目录内尚无 `folder.<图片后缀>`，本次第 1 张优先命名为 `folder.<ext>`（同时作为目录封面与 Infuse 封面）；
 *   2. 已有 `folder.*` 或本次第 2 张起，采用清理后的文件夹名 `<cleanFolderName>.<ext>`，冲突时依次递增 `_2`、`_3`；
 *   3. 文件夹名清理后为空时回退为 `paste_<timestampTag>`。
 */
fun resolvePastedImageFileNames(
    folderName: String,
    isRootFolder: Boolean,
    existingFileNames: Collection<String>,
    extensions: List<String>,
    timestampTag: String = currentPasteTimestampTag(),
): List<String> {
    if (extensions.isEmpty()) return emptyList()
    val occupied = existingFileNames.mapTo(HashSet()) { it.lowercase() }
    var hasFolderCover = existingFileNames.any { isInfuseFolderCoverName(it) }
    val safeTag = timestampTag.ifBlank { "image" }
    val fallbackBase = "paste_$safeTag"
    val folderBase = if (isRootFolder) fallbackBase else DriveNames.clean(folderName).ifBlank { fallbackBase }

    return buildList(extensions.size) {
        for (rawExt in extensions) {
            val ext = normalizePastedImageExtension(rawExt)
            val chosen = if (!isRootFolder && !hasFolderCover) {
                hasFolderCover = true
                pickUniqueFileName("folder", ext, occupied)
            } else {
                pickUniqueFileName(folderBase, ext, occupied)
            }
            occupied += chosen.lowercase()
            add(chosen)
        }
    }
}

private fun normalizePastedImageExtension(raw: String): String {
    val cleaned = raw.trim().trimStart('.').lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
    return if (cleaned in INFUSE_COVER_IMAGE_EXTENSIONS) cleaned else "jpg"
}

private fun pickUniqueFileName(base: String, ext: String, occupiedLower: Set<String>): String {
    val first = "$base.$ext"
    if (first.lowercase() !in occupiedLower) return first
    var index = 2
    while (true) {
        val candidate = "${base}_$index.$ext"
        if (candidate.lowercase() !in occupiedLower) return candidate
        index++
    }
}

private fun currentPasteTimestampTag(): String {
    val local = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    fun Int.two(): String = toString().padStart(2, '0')
    val datePart = local.date.toString().replace("-", "")
    return "${datePart}_${local.hour.two()}${local.minute.two()}${local.second.two()}"
}
