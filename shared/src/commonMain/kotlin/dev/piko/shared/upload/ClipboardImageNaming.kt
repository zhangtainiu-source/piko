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
    val occupiedFullNames = existingFileNames.mapTo(HashSet()) { it.lowercase() }
    val occupiedImageStems = HashSet<String>()
    for (name in existingFileNames) {
        imageStemLowerOrNull(name)?.let { occupiedImageStems += it }
    }
    var hasFolderCover = existingFileNames.any { isInfuseFolderCoverName(it) }
    val safeTag = timestampTag.ifBlank { "image" }
    val fallbackBase = "paste_$safeTag"
    val folderBase = if (isRootFolder) fallbackBase else DriveNames.clean(folderName).ifBlank { fallbackBase }

    return buildList(extensions.size) {
        for (rawExt in extensions) {
            val ext = normalizePastedImageExtension(rawExt)
            val (stem, fileName) = if (!isRootFolder && !hasFolderCover) {
                hasFolderCover = true
                pickUniqueFileName("folder", ext, occupiedFullNames, occupiedImageStems)
            } else {
                pickUniqueFileName(folderBase, ext, occupiedFullNames, occupiedImageStems)
            }
            occupiedFullNames += fileName.lowercase()
            occupiedImageStems += stem.lowercase()
            add(fileName)
        }
    }
}

private fun imageStemLowerOrNull(name: String): String? {
    val fileName = name.substringAfterLast('/')
    val dot = fileName.lastIndexOf('.')
    if (dot <= 0 || dot == fileName.lastIndex) return null
    val ext = fileName.substring(dot + 1).lowercase()
    if (ext !in INFUSE_COVER_IMAGE_EXTENSIONS) return null
    return fileName.substring(0, dot).lowercase()
}

private fun normalizePastedImageExtension(raw: String): String {
    val cleaned = raw.trim().trimStart('.').lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
    return if (cleaned in INFUSE_COVER_IMAGE_EXTENSIONS) cleaned else "jpg"
}

private fun pickUniqueFileName(
    base: String,
    ext: String,
    occupiedFullNames: Set<String>,
    occupiedImageStems: Set<String>,
): Pair<String, String> {
    val firstFile = "$base.$ext"
    if (base.lowercase() !in occupiedImageStems && firstFile.lowercase() !in occupiedFullNames) {
        return base to firstFile
    }
    var index = 2
    while (true) {
        val candidateStem = "${base}_$index"
        val candidateFile = "$candidateStem.$ext"
        if (candidateStem.lowercase() !in occupiedImageStems && candidateFile.lowercase() !in occupiedFullNames) {
            return candidateStem to candidateFile
        }
        index++
    }
}

private fun currentPasteTimestampTag(): String {
    val local = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
    fun Int.two(): String = toString().padStart(2, '0')
    val datePart = local.date.toString().replace("-", "")
    return "${datePart}_${local.hour.two()}${local.minute.two()}${local.second.two()}"
}
