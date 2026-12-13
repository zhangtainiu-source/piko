package dev.piko.shared.upload

import java.io.File
import java.nio.file.Files
import java.util.Comparator
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ManagedImportCleanupTest {
    private lateinit var tempDir: java.nio.file.Path
    private lateinit var root: File

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("piko-import-cleanup-")
        root = tempDir.resolve("documents").toFile().apply { mkdirs() }
    }

    @AfterTest
    fun tearDown() {
        Files.walk(tempDir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `cleans up single imported file and its empty uuid batch directory`() {
        val file = root.resolve("imports/batch-1/folder.jpg").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        assertTrue(cleanupManagedImportFile(root.path, "piko-app-upload:imports/batch-1/folder.jpg"))
        assertFalse(file.exists())
        assertFalse(root.resolve("imports/batch-1").exists())
        assertTrue(root.resolve("imports").exists(), "imports 根目录应保留不被误删")
    }

    @Test
    fun `folder batch cleanup preserves sibling pending files until last file is released`() {
        val first = root.resolve("imports/batch-2/album/sub/a.jpg").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val second = root.resolve("imports/batch-2/album/sub/b.jpg").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(2))
        }

        assertTrue(cleanupManagedImportFile(root.path, "piko-app-upload:imports/batch-2/album/sub/a.jpg"))
        assertFalse(first.exists())
        assertTrue(second.exists(), "同批次尚未完成的其他文件不得被提前删除")

        assertTrue(cleanupManagedImportFile(root.path, "piko-app-upload:imports/batch-2/album/sub/b.jpg"))
        assertFalse(second.exists())
        assertFalse(root.resolve("imports/batch-2").exists(), "最后一份文件回收后应逐级清理空目录")
    }

    @Test
    fun `ignores non-import files and rejects traversal paths`() {
        val userDownload = root.resolve("movie.mp4").apply { writeBytes(byteArrayOf(9)) }
        val escaped = root.resolve("secret.txt").apply { writeBytes(byteArrayOf(8)) }
        root.resolve("imports/batch-3").mkdirs()

        assertFalse(cleanupManagedImportFile(root.path, "piko-app-upload:movie.mp4"))
        assertFalse(cleanupManagedImportFile(root.path, "piko-app-upload:imports/batch-3/../../secret.txt"))
        assertFalse(cleanupManagedImportFile(root.path, "file:///tmp/movie.mp4"))
        assertTrue(userDownload.exists())
        assertTrue(escaped.exists())
    }
}
