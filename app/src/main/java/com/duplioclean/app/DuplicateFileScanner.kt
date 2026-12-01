package com.duplioclean.app

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors

data class ScannedFile(
    val file: File,
    val name: String,
    val modifiedAtMillis: Long,
    val sizeBytes: Long,
    val sha256: String,
    val duplicateCount: Int
)

/** Finds byte-for-byte duplicates among recognizable user documents and safe downloads. */
object DuplicateFileScanner {
    data class Result(val indexedFileCount: Int, val duplicates: List<ScannedFile>)

    private val documentExtensions = setOf(
        "pdf", "doc", "docx", "dot", "dotx", "odt", "rtf", "txt", "md", "csv",
        "xls", "xlsx", "ods", "ppt", "pptx", "odp", "epub"
    )
    private val safeDownloadExtensions = documentExtensions + setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "tif", "tiff",
        "mp3", "m4a", "wav", "ogg", "mp4", "m4v", "mov", "webm", "zip", "rar", "7z", "tar", "gz"
    )
    private val blockedExtensions = setOf(
        "apk", "apks", "xapk", "aab", "dex", "so", "jar", "exe", "msi", "dll", "sys",
        "bat", "cmd", "sh", "bin", "obb"
    )

    fun scan(roots: List<File>, onProgress: (completed: Int, total: Int) -> Unit): Result {
        val eligibleFiles = roots.flatMap { root ->
            root.walkTopDown()
                .onEnter { directory ->
                    directory == root || directory.name != ".thumbnails" &&
                        !directory.name.equals("Android", ignoreCase = true) &&
                        !directory.name.startsWith(".")
                }
                .filter { it.isFile && it.canRead() && isEligibleUserFile(it) }
                .toList()
        }.distinctBy { it.absolutePath }

        val candidates = eligibleFiles.groupBy { it.length() }.values
            .filter { it.size > 1 }
            .flatten()
        val groupsByHash = LinkedHashMap<String, MutableList<ScannedFile>>()

        val hashingPool = Executors.newFixedThreadPool(3)
        try {
            val completion = ExecutorCompletionService<ScannedFile?>(hashingPool)
            candidates.forEach { file -> completion.submit(Callable { hash(file) }) }
            repeat(candidates.size) { index ->
                completion.take().get()?.let { scanned ->
                    groupsByHash.getOrPut(scanned.sha256) { ArrayList() }.add(scanned)
                }
                if ((index + 1) % 50 == 0 || index + 1 == candidates.size) {
                    onProgress(index + 1, candidates.size)
                }
            }
        } finally {
            hashingPool.shutdownNow()
        }

        val duplicates = groupsByHash.values
            .filter { it.size > 1 }
            .flatMap { files -> files.map { it.copy(duplicateCount = files.size) } }
        return Result(eligibleFiles.size, duplicates)
    }

    private fun isEligibleUserFile(file: File): Boolean {
        val extension = file.extension.lowercase()
        if (extension.isBlank() || extension in blockedExtensions) return false
        if (file.name.startsWith(".")) return false
        val baseName = file.nameWithoutExtension
        if (baseName.matches(Regex("(?i)[0-9a-f]{24,}")) ||
            baseName.matches(Regex("(?i)[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
        ) return false

        val pathSegments = file.absolutePath.split(File.separatorChar)
        if (pathSegments.any { it.equals("Android", ignoreCase = true) || it.startsWith(".") }) return false
        val isDownload = pathSegments.any {
            it.equals("Download", ignoreCase = true) || it.equals("Downloads", ignoreCase = true)
        }
        return extension in documentExtensions || (isDownload && extension in safeDownloadExtensions)
    }

    private fun hash(file: File): ScannedFile? = runCatching {
        val initialSize = file.length()
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        if (!file.isFile || file.length() != initialSize) return null
        ScannedFile(
            file = file,
            name = file.name,
            modifiedAtMillis = file.lastModified(),
            sizeBytes = initialSize,
            sha256 = digest.digest().joinToString("") { byte -> "%02x".format(byte) },
            duplicateCount = 1
        )
    }.getOrNull()
}
