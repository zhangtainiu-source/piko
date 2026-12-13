package dev.piko.shared.upload

import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

private const val APP_UPLOAD_URI_PREFIX = "piko-app-upload:"
private const val IMPORTS_PREFIX = "imports/"

/**
 * 清理已完成或已移除任务对应的应用私有一次性导入副本（仅限 `piko-app-upload:imports/<uuid>/...`）：
 * - 严格拒绝非 `imports/` 路径、路径穿越或越界符号链接，绝不误删用户保存在文稿根目录的下载文件；
 * - 仅删除指定常规文件，随后自底向上清理变为空目录的父目录，最多向上删到 `imports/<uuid>` 为止，
 *   避免同一批次文件夹上传中误删其他仍在队列中的同目录文件。
 */
internal fun cleanupManagedImportFile(managedRoot: String, uri: String): Boolean {
    if (!uri.startsWith(APP_UPLOAD_URI_PREFIX)) return false
    val relativePath = uri.removePrefix(APP_UPLOAD_URI_PREFIX)
    if (!relativePath.startsWith(IMPORTS_PREFIX)) return false
    if ('\\' in relativePath || '\u0000' in relativePath || ':' in relativePath) return false
    val segments = relativePath.split('/')
    // 至少包含 imports/<uuid>/<fileName> 三段
    if (segments.size < 3) return false
    if (segments[0] != "imports") return false
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false

    val rootPath = Path(managedRoot)
    val rootPhysical = runCatching { SystemFileSystem.resolve(rootPath) }.getOrNull() ?: return false
    val importsRoot = Path(rootPath, "imports")
    val importsPhysical = runCatching { SystemFileSystem.resolve(importsRoot) }.getOrNull() ?: return false
    if (!isWithinDirectory(importsPhysical, rootPhysical)) return false

    val batchRoot = Path(importsRoot, segments[1])
    val batchPhysical = runCatching { SystemFileSystem.resolve(batchRoot) }.getOrNull() ?: return false
    if (!isStrictlyInside(batchPhysical, importsPhysical)) return false

    val target = Path(rootPath, relativePath)
    val metadata = SystemFileSystem.metadataOrNull(target) ?: return false
    if (!metadata.isRegularFile) return false
    val targetPhysical = runCatching { SystemFileSystem.resolve(target) }.getOrNull() ?: return false
    if (!isWithinDirectory(targetPhysical, batchPhysical)) return false

    SystemFileSystem.delete(target, mustExist = false)
    pruneEmptyAncestors(startDir = target.parent, stopAtInclusive = batchRoot, importsPhysical = importsPhysical)
    return true
}

private fun pruneEmptyAncestors(
    startDir: Path?,
    stopAtInclusive: Path,
    importsPhysical: Path,
) {
    val stopKey = normalizedPathText(stopAtInclusive)
    var current = startDir
    while (current != null) {
        val physical = runCatching { SystemFileSystem.resolve(current) }.getOrNull() ?: break
        if (!isStrictlyInside(physical, importsPhysical)) break
        val children = runCatching { SystemFileSystem.list(current) }.getOrNull() ?: break
        if (children.isNotEmpty()) break
        SystemFileSystem.delete(current, mustExist = false)
        if (normalizedPathText(current) == stopKey) break
        current = current.parent
    }
}

private fun normalizedPathText(path: Path): String = path.toString().replace('\\', '/').trimEnd('/')

private fun isWithinDirectory(child: Path, parent: Path): Boolean {
    val c = normalizedPathText(child)
    val p = normalizedPathText(parent)
    return c == p || c.startsWith("$p/")
}

private fun isStrictlyInside(child: Path, parent: Path): Boolean {
    val c = normalizedPathText(child)
    val p = normalizedPathText(parent)
    return c.startsWith("$p/")
}
