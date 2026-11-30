package com.photosweep.app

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
    val sha256: String
)

data class DuplicateFileGroup(val files: List<ScannedFile>)

/** Finds byte-for-byte duplicates in user-accessible shared storage. */
object DuplicateFileScanner {
    data class Result(val indexedFileCount: Int, val groups: List<DuplicateFileGroup>)

    fun scan(roots: List<File>, onProgress: (completed: Int, total: Int) -> Unit): Result {
        val allFiles = roots.flatMap { root ->
            root.walkTopDown()
                .onEnter { directory ->
                    directory == root || directory.name != ".thumbnails" &&
                        !(directory.parentFile?.name == "Android" && directory.name in setOf("data", "obb"))
                }
                .filter { it.isFile && it.canRead() }
                .toList()
        }.distinctBy { it.absolutePath }
        val candidates = allFiles.groupBy { it.length() }.values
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

        val groups = groupsByHash.values
            .filter { it.size > 1 }
            .map { files -> DuplicateFileGroup(files.sortedByDescending(ScannedFile::modifiedAtMillis)) }
            .sortedByDescending { group -> group.files.first().modifiedAtMillis }
        return Result(allFiles.size, groups)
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
            sha256 = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        )
    }.getOrNull()
}
