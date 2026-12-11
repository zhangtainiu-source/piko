package dev.piko.shared.state

import dev.piko.data.repository.FileCategory
import dev.piko.data.repository.fileCategory
import dev.piko.shared.data.DriveChange
import dev.piko.shared.data.PikoDriveRepository
import dev.piko.shared.data.PikoPathBreadcrumb
import dev.piko.shared.data.isDriveFolderId
import dev.piko.shared.data.isPikoInternalFolder
import dev.piko.shared.data.isVaulted
import dev.piko.shared.data.runSuspendCatching
import dev.piko.shared.naming.AttachmentKind
import dev.piko.shared.naming.analyzeMediaBatch
import io.github.nihildigit.pikpak.FileStat
import io.github.nihildigit.pikpak.ResolvedFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal val INFUSE_COVER_IMAGE_EXTENSIONS: Set<String> = setOf(
    "jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif", "avif",
)

/**
 * 判断文件名是否符合 Infuse 目录封面命名规范（不区分大小写的 `folder.<合法图片后缀>`）。
 */
internal fun isInfuseFolderCoverName(name: String): Boolean {
    val fileName = name.substringAfterLast('/')
    val dot = fileName.lastIndexOf('.')
    if (dot <= 0 || dot == fileName.lastIndex) return false
    val stem = fileName.substring(0, dot)
    val ext = fileName.substring(dot + 1).lowercase()
    return stem.equals("folder", ignoreCase = true) && ext in INFUSE_COVER_IMAGE_EXTENSIONS
}

/**
 * 找出同一目录内既名为 `folder.<图片后缀>`、又与同目录某张原图（非 `folder.*`）内容与大小完全相同的冗余封面副本 ID。
 * 列表渲染时隐藏这些副本，避免同一张图片在目录里出现两遍；若 `folder.*` 找不到对应原图，则保留显示。
 */
internal fun redundantInfuseFolderCoverIds(files: List<FileStat>): Set<String> {
    if (files.size < 2) return emptySet()
    val nonCoverKeys = HashSet<String>()
    val coverCandidates = ArrayList<FileStat>()
    for (file in files) {
        if (file.isFolder || file.hash.isBlank() || file.sizeBytes <= 0L) continue
        if (isInfuseFolderCoverName(file.name)) {
            coverCandidates += file
        } else {
            nonCoverKeys += "${file.hash.uppercase()}:${file.sizeBytes}"
        }
    }
    if (coverCandidates.isEmpty() || nonCoverKeys.isEmpty()) return emptySet()
    val redundantIds = HashSet<String>(coverCandidates.size)
    for (cover in coverCandidates) {
        val key = "${cover.hash.uppercase()}:${cover.sizeBytes}"
        if (key in nonCoverKeys) {
            redundantIds += cover.id
        }
    }
    return redundantIds
}

/**
 * 为候选源图生成对应后缀的 Infuse 文件夹封面文件名（保留源图扩展名，未知后缀回退为 `jpg`）。
 */
internal fun infuseFolderCoverFileName(source: FileStat): String {
    val fileName = source.name.substringAfterLast('/')
    val ext = fileName.substringAfterLast('.', "").lowercase()
    val resolvedExt = if (ext in INFUSE_COVER_IMAGE_EXTENSIONS) ext else "jpg"
    return "folder.$resolvedExt"
}

/**
 * 从单个文件夹的直接子项中挑选最合适的 Infuse 封面源图（策略 B：仅检查是否已有 `folder.*`）：
 * 1. 若目录中已存在 `folder.<图片后缀>`，返回 null（不重复创建）；
 * 2. 若仅有一张可秒传的有效图片（含纯数字文件名图片），直接选中；
 * 3. 若有多张图片，优先采用 Piko 解析出的 `AttachmentKind.COVER` 封面图中体积最大者，否则取所有候选图中体积最大者。
 */
internal fun selectInfuseCoverSource(files: List<FileStat>): FileStat? {
    val regular = files.filter { !it.isFolder && !it.trashed }
    if (regular.any { isInfuseFolderCoverName(it.name) }) return null
    val imageCandidates = regular.filter {
        it.fileCategory() == FileCategory.IMAGE && it.hash.isNotBlank() && it.sizeBytes > 0L
    }
    if (imageCandidates.isEmpty()) return null
    if (imageCandidates.size == 1) return imageCandidates.single()

    val candidateIdSet = imageCandidates.mapTo(HashSet()) { it.id }
    val batch = analyzeMediaBatch(regular.map { it.toMediaFileInput() })
    val coverIds = HashSet<String>()
    for (work in batch.works) {
        for (section in work.sections) {
            for (entry in section.entries) {
                for (entryFile in entry.files) {
                    for (attachment in entryFile.attachments) {
                        if (attachment.kind == AttachmentKind.COVER) {
                            val stat = regular[attachment.index]
                            if (stat.id in candidateIdSet) {
                                coverIds += stat.id
                            }
                        }
                    }
                }
            }
        }
    }
    val preferred = imageCandidates.filter { it.id in coverIds }
    return (preferred.ifEmpty { imageCandidates }).maxByOrNull { it.sizeBytes }
}

data class InfuseCoverTask(
    val folderId: String,
    val folderName: String,
    val source: FileStat,
    val targetName: String,
)

data class InfuseCoverPlan(
    val rootName: String,
    val scannedFolderCount: Int,
    val tasks: List<InfuseCoverTask>,
    val skippedAlreadyHasCover: Int,
    val skippedNoImage: Int,
)

data class InfuseCoverResult(
    val createdCount: Int,
    val failedCount: Int,
)

/**
 * 扫描目标文件夹的直接子目录（若无子目录且当前目录为真实云端目录，则检查自身），
 * 规划需要通过云端秒建生成的 `folder.<后缀>` 封面副本。全程零下载流量且不修改原图名称。
 */
suspend fun planInfuseFolderCovers(
    driveRepo: PikoDriveRepository,
    rootFolder: PikoPathBreadcrumb,
): Result<InfuseCoverPlan> = runSuspendCatching {
    val rootEntries = driveRepo.listAllFiles(rootFolder.id).getOrThrow()
        .filterNot { it.trashed }
    val subfolders = rootEntries.filter {
        it.isFolder && !it.isVaulted && !isPikoInternalFolder(it, rootFolder.id)
    }
    val tasks = ArrayList<InfuseCoverTask>()
    var scannedCount = 0
    var skippedAlreadyHasCover = 0
    var skippedNoImage = 0

    fun inspectFolder(folderId: String, folderName: String, children: List<FileStat>) {
        scannedCount++
        val regular = children.filter { !it.isFolder && !it.trashed }
        if (regular.any { isInfuseFolderCoverName(it.name) }) {
            skippedAlreadyHasCover++
            return
        }
        val source = selectInfuseCoverSource(children)
        if (source == null) {
            skippedNoImage++
        } else {
            tasks += InfuseCoverTask(
                folderId = folderId,
                folderName = folderName,
                source = source,
                targetName = infuseFolderCoverFileName(source),
            )
        }
    }

    if (subfolders.isNotEmpty()) {
        for (sub in subfolders) {
            currentCoroutineContext().ensureActive()
            val children = driveRepo.listAllFiles(sub.id).getOrNull()?.filterNot { it.trashed }
            if (children == null) {
                scannedCount++
                skippedNoImage++
                continue
            }
            inspectFolder(sub.id, sub.name, children)
        }
    } else if (isDriveFolderId(rootFolder.id)) {
        inspectFolder(rootFolder.id, rootFolder.name, rootEntries)
    }

    InfuseCoverPlan(
        rootName = rootFolder.name,
        scannedFolderCount = scannedCount,
        tasks = tasks,
        skippedAlreadyHasCover = skippedAlreadyHasCover,
        skippedNoImage = skippedNoImage,
    )
}

/**
 * 执行 Infuse 封面秒建计划：仅构造 [ResolvedFile] 调 `instantCreate`，不拉取或重传图片字节；
 * 全部提交完成后统一触发一次目录刷新。
 */
suspend fun applyInfuseFolderCovers(
    driveRepo: PikoDriveRepository,
    plan: InfuseCoverPlan,
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
): InfuseCoverResult {
    if (plan.tasks.isEmpty()) return InfuseCoverResult(0, 0)
    var createdCount = 0
    var failedCount = 0
    val touchedFolders = LinkedHashSet<String>(plan.tasks.size)
    plan.tasks.forEachIndexed { index, task ->
        currentCoroutineContext().ensureActive()
        val resolved = ResolvedFile(
            path = task.targetName,
            size = task.source.sizeBytes,
            gcid = task.source.hash,
            mimeType = task.source.mimeType.takeIf { it.isNotBlank() },
        )
        val created = driveRepo.instantCreate(resolved, task.folderId, notifyChange = false)
        if (created.isSuccess) {
            createdCount++
            touchedFolders += task.folderId
        } else {
            failedCount++
        }
        onProgress(index + 1, plan.tasks.size)
    }
    if (touchedFolders.isNotEmpty()) {
        driveRepo.applyChange(DriveChange.ContentsChanged(touchedFolders))
    }
    return InfuseCoverResult(createdCount = createdCount, failedCount = failedCount)
}
