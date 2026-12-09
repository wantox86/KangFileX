package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.EntryNames
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.nio.file.NoSuchFileException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.coroutineContext

class TransferEngine(
    private val sourceProvider: VfsProvider,
    private val destProvider: VfsProvider = sourceProvider,
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val cleanupBackoffMs: List<Long> = listOf(300L, 1000L, 2000L)
) {

    private val _leftoverPartials = CopyOnWriteArrayList<String>()

    /** Daftar file parsial di tujuan yang gagal dihapus setelah semua percobaan cleanup (tanpa secret). */
    val leftoverPartials: List<String>
        get() = _leftoverPartials.toList()

    init {
        require(bufferSize > 0) { "Ukuran buffer harus lebih besar dari 0" }
    }

    suspend fun execute(
        request: TransferRequest,
        onProgress: (TransferProgress) -> Unit = {},
        onConflict: suspend (ConflictInfo) -> ConflictDecision
    ): TransferResult = withContext(ioDispatcher) {
        _leftoverPartials.clear()
        if (request.sources.isEmpty()) {
            throw TransferException("Daftar file sumber tidak boleh kosong")
        }

        val destDir = ConflictResolver.normalizePath(request.destDirPath)
        if (destDir.isEmpty()) {
            throw TransferException("Direktori tujuan tidak valid")
        }

        val sameProvider = sourceProvider.providerId == destProvider.providerId

        // Guard self-copy / subfolder BEFORE any write I/O. Dibandingkan pada bentuk path biasa DAN kanonis
        // (symlink diselesaikan), supaya tujuan yang lewat symlink ke dalam folder sumber juga tertolak.
        if (sameProvider) {
            val canonicalDest = canonicalOrNormalized(destProvider, destDir)
            for (source in request.sources) {
                // Symlink tidak pernah ditelusuri (dilewati), jadi tidak relevan untuk guard ini.
                if (source.isDirectory && !source.isSymlink) {
                    val normalizedSource = ConflictResolver.normalizePath(source.path)
                    val canonicalSource = canonicalOrNormalized(sourceProvider, source.path)
                    val isInside = isSelfOrInside(destDir, normalizedSource) ||
                        isSelfOrInside(canonicalDest, canonicalSource)
                    if (isInside) {
                        throw TransferException(
                            "Tidak bisa menyalin/memindahkan folder '${safeDisplayName(source.name)}' ke dirinya sendiri atau subfoldernya"
                        )
                    }
                }
            }
        }

        if (!destProvider.exists(destDir)) {
            destProvider.createDirectory(destDir).getOrElse { cause ->
                throw TransferException("Gagal membuat direktori tujuan", cause)
            }
        }

        // Phase 1: Preparation - recursively expand directories and count total files & bytes
        // visitedCanonicalPaths = himpunan path kanonis folder pada jalur rekursi saat ini (deteksi siklus).
        val visitedCanonicalPaths = HashSet<String>()
        val plannedSources = request.sources.map { planEntry(it, depth = 0, visitedCanonicalPaths) }
        val totalFiles = plannedSources.sumOf { it.totalFileCount }
        val totalBytes = plannedSources.sumOf { it.totalByteSize }

        val session = ExecutionSession(
            request = request,
            sameProvider = sameProvider,
            totalFiles = totalFiles,
            totalBytes = totalBytes,
            startTimeMs = nowMillis(),
            onProgress = onProgress,
            onConflict = onConflict
        )

        for (planned in plannedSources) {
            coroutineContext.ensureActive()
            session.processEntry(
                entry = planned,
                targetDirPath = destDir,
                allowFastPathMove = true
            )
        }

        if (!session.hasEmittedProgress) {
            session.emitProgress(currentFileName = "", force = true)
        }

        TransferResult(
            filesTransferred = session.filesTransferred,
            filesSkipped = session.filesSkipped,
            bytesTransferred = session.transferredBytes,
            errors = session.errors.toList(),
            symlinksSkipped = session.symlinksSkipped,
            skippedSymlinkNames = session.skippedSymlinkNames.toList()
        )
    }

    private fun isSelfOrInside(candidate: String, ancestor: String): Boolean {
        if (candidate == ancestor) return true
        return if (ancestor == "/") candidate.startsWith("/") && candidate != "/" else candidate.startsWith("$ancestor/")
    }

    private suspend fun canonicalOrNormalized(provider: VfsProvider, path: String): String {
        val normalized = ConflictResolver.normalizePath(path)
        return try {
            ConflictResolver.normalizePath(provider.canonicalPath(path)).ifEmpty { normalized }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            normalized
        }
    }

    private suspend fun planEntry(
        file: VfsFile,
        depth: Int,
        visitedCanonicalPaths: MutableSet<String>
    ): PlannedEntry {
        coroutineContext.ensureActive()
        // Symlink (file maupun folder) tidak ditelusuri dan tidak dihitung: akan dilewati saat eksekusi.
        if (file.isSymlink) {
            return PlannedEntry(file = file, children = emptyList(), totalFileCount = 0, totalByteSize = 0L)
        }
        if (!file.isDirectory) {
            return PlannedEntry(
                file = file,
                children = emptyList(),
                totalFileCount = 1,
                totalByteSize = file.size.coerceAtLeast(0L)
            )
        }
        if (depth >= MAX_RECURSION_DEPTH) {
            throw TransferException(
                "Struktur folder terlalu dalam (lebih dari $MAX_RECURSION_DEPTH tingkat) pada '${safeDisplayName(file.name)}'; " +
                    "transfer dibatalkan sebelum ada yang ditulis"
            )
        }
        val canonical = canonicalOrNormalized(sourceProvider, file.path)
        if (!visitedCanonicalPaths.add(canonical)) {
            throw TransferException(
                "Terdeteksi loop folder pada '${safeDisplayName(file.name)}' (folder yang sama muncul lagi di dalam dirinya); " +
                    "transfer dibatalkan sebelum ada yang ditulis"
            )
        }
        try {
            val children = sourceProvider.listFiles(file.path).getOrElse { cause ->
                throw TransferException("Gagal membaca isi folder '${safeDisplayName(file.name)}'", cause)
            }
            val plannedChildren = children.map { planEntry(it, depth + 1, visitedCanonicalPaths) }
            return PlannedEntry(
                file = file,
                children = plannedChildren,
                totalFileCount = plannedChildren.sumOf { it.totalFileCount },
                totalByteSize = plannedChildren.sumOf { it.totalByteSize }
            )
        } finally {
            visitedCanonicalPaths.remove(canonical)
        }
    }

    private suspend fun findExistingFile(destPath: String): VfsFile? {
        val parent = ConflictResolver.parentPath(destPath)
        val targetName = ConflictResolver.fileName(destPath)
        val normalizedDest = ConflictResolver.normalizePath(destPath)
        if (parent.isEmpty()) return null
        return destProvider.listFiles(parent).getOrNull()?.firstOrNull { item ->
            ConflictResolver.normalizePath(item.path) == normalizedDest || item.name == targetName
        }
    }

    private suspend fun verifyDestinationFile(
        destPath: String,
        expectedSize: Long,
        copiedBytes: Long
    ): Boolean {
        if (copiedBytes != expectedSize) return false
        val destFile = findExistingFile(destPath)
        if (destFile != null) {
            return !destFile.isDirectory && destFile.size == expectedSize
        }
        return destProvider.exists(destPath)
    }

    /**
     * Menghapus file parsial di tujuan dengan retry + backoff di dalam konteks NonCancellable.
     * Mengembalikan `true` jika file berhasil dihapus atau sudah tidak ada di tujuan.
     */
    private suspend fun cleanupPartial(destFilePath: String, displayName: String): Boolean {
        val maxAttempts = 1 + cleanupBackoffMs.size
        for (attempt in 0 until maxAttempts) {
            val outcome: Result<Unit> = try {
                destProvider.delete(destFilePath, recursive = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }

            if (outcome.isSuccess) {
                return true
            }
            val failure = outcome.exceptionOrNull()
            if (failure != null && isFileNotFound(failure)) {
                return true
            }

            if (attempt < cleanupBackoffMs.size) {
                delay(cleanupBackoffMs[attempt].coerceAtLeast(0L))
            }
        }
        _leftoverPartials.add("$displayName ($destFilePath)")
        return false
    }

    private fun findUploadUnverified(error: Throwable): UploadUnverifiedException? {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 16) {
            if (current is UploadUnverifiedException) {
                return current
            }
            val next = current.cause
            if (next === current) break
            current = next
            depth++
        }
        return null
    }

    private fun safeDisplayName(name: String): String =
        TransferFailureMessages.truncateName(TransferFailureMessages.sanitize(name))

    private fun isFileNotFound(error: Throwable): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 16) {
            if (current is FileNotFoundException || current is NoSuchFileException) {
                return true
            }
            val next = current.cause
            if (next === current) break
            current = next
            depth++
        }
        return false
    }

    private inner class ExecutionSession(
        private val request: TransferRequest,
        private val sameProvider: Boolean,
        private val totalFiles: Int,
        private val totalBytes: Long,
        private val startTimeMs: Long,
        private val onProgress: (TransferProgress) -> Unit,
        private val onConflict: suspend (ConflictInfo) -> ConflictDecision
    ) {
        var filesTransferred: Int = 0
            private set
        var filesSkipped: Int = 0
            private set
        var transferredBytes: Long = 0L
            private set
        var hasEmittedProgress: Boolean = false
            private set
        val errors: MutableList<String> = mutableListOf()
        var symlinksSkipped: Int = 0
            private set
        val skippedSymlinkNames: MutableList<String> = mutableListOf()

        private var filesCompleted: Int = 0
        private var progressBytes: Long = 0L
        private var lastProgressEmitMs: Long = Long.MIN_VALUE
        private var rememberedAction: ConflictAction? = null

        suspend fun processEntry(
            entry: PlannedEntry,
            targetDirPath: String,
            allowFastPathMove: Boolean
        ): Boolean {
            coroutineContext.ensureActive()

            val source = entry.file

            // Defense in depth: nama dari provider (server) tak dipercaya. Nama kosong/`.`/`..`/memuat `/`, NUL, atau karakter kontrol C0/C1 (mis. CRLF: injeksi perintah FTP)
            // bisa menulis di luar folder tujuan (path traversal). Gagal per-item, tidak ada penulisan sama sekali,
            // dan pada MOVE sumbernya tidak dihapus (return false).
            if (!EntryNames.isSafeListedName(source.name)) {
                filesSkipped += entry.totalFileCount
                filesCompleted += entry.totalFileCount
                progressBytes += entry.totalByteSize
                errors.add(
                    "Entri '${safeDisplayName(source.name)}' dilewati: nama dari sumber tidak aman " +
                        "(memuat pemisah path, NUL, atau karakter kontrol seperti CR/LF)"
                )
                emitProgress(currentFileName = "", force = true)
                return false
            }

            // Kebijakan symlink (file ATAU folder): tidak ditelusuri, tidak disalin, tidak dihapus. Dicatat terpisah
            // (symlinksSkipped), bukan sebagai galat dan bukan di filesSkipped, supaya tidak terhitung ganda.
            // Pada MOVE mengembalikan false sehingga folder induk sumber dipertahankan (link & targetnya tak tersentuh).
            if (source.isSymlink) {
                symlinksSkipped += 1
                if (skippedSymlinkNames.size < TransferResult.MAX_SKIPPED_SYMLINK_NAMES) {
                    skippedSymlinkNames.add(safeDisplayName(source.name))
                }
                emitProgress(currentFileName = "", force = true)
                return false
            }

            val initialDestPath = ConflictResolver.joinPath(targetDirPath, source.name)

            val finalDestPath: String
            val overwrite: Boolean
            val isMergeDir: Boolean

            if (destProvider.exists(initialDestPath)) {
                val action = resolveConflictAction(source, initialDestPath)
                when (action) {
                    ConflictAction.SKIP -> {
                        filesSkipped += entry.totalFileCount
                        filesCompleted += entry.totalFileCount
                        progressBytes += entry.totalByteSize
                        emitProgress(currentFileName = source.name, force = true)
                        return false
                    }
                    ConflictAction.AUTO_RENAME -> {
                        val unique = ConflictResolver.uniqueName(
                            provider = destProvider,
                            dirPath = targetDirPath,
                            originalName = source.name,
                            isDirectory = source.isDirectory
                        )
                        finalDestPath = ConflictResolver.joinPath(targetDirPath, unique)
                        overwrite = false
                        isMergeDir = false
                    }
                    ConflictAction.OVERWRITE -> {
                        val existing = findExistingFile(initialDestPath)
                        if (existing != null && existing.isDirectory != source.isDirectory) {
                            val sourceType = if (source.isDirectory) "folder" else "file"
                            val existingType = if (existing.isDirectory) "folder" else "file"
                            errors.add(
                                "Tidak bisa menimpa: '${safeDisplayName(source.name)}' adalah $sourceType tetapi tujuan sudah ada sebagai $existingType"
                            )
                            filesCompleted += entry.totalFileCount
                            progressBytes += entry.totalByteSize
                            emitProgress(currentFileName = source.name, force = true)
                            return false
                        }
                        finalDestPath = initialDestPath
                        overwrite = true
                        isMergeDir = source.isDirectory
                    }
                }
            } else {
                finalDestPath = initialDestPath
                overwrite = false
                isMergeDir = false
            }

            // Guard against overwriting an entry onto itself (e.g. same parent directory)
            if (sameProvider &&
                ConflictResolver.normalizePath(finalDestPath) == ConflictResolver.normalizePath(source.path)
            ) {
                filesTransferred += entry.totalFileCount
                filesCompleted += entry.totalFileCount
                transferredBytes += entry.totalByteSize
                progressBytes += entry.totalByteSize
                emitProgress(currentFileName = source.name, force = true)
                return true
            }

            // Fast-path MOVE via provider rename when no overwrite/merge is needed
            if (request.operation == TransferOperation.MOVE &&
                sameProvider &&
                allowFastPathMove &&
                !overwrite &&
                !isMergeDir
            ) {
                val renameResult = sourceProvider.rename(source.path, finalDestPath)
                if (renameResult.isSuccess) {
                    filesTransferred += entry.totalFileCount
                    filesCompleted += entry.totalFileCount
                    transferredBytes += entry.totalByteSize
                    progressBytes += entry.totalByteSize
                    emitProgress(currentFileName = source.name, force = true)
                    return true
                }
            }

            return if (source.isDirectory) {
                processDirectory(entry, finalDestPath, isMergeDir)
            } else {
                processFile(source, finalDestPath, overwrite)
            }
        }

        private suspend fun processDirectory(
            entry: PlannedEntry,
            destDirPath: String,
            isMergeDir: Boolean
        ): Boolean {
            val source = entry.file
            if (!isMergeDir) {
                val createResult = destProvider.createDirectory(destDirPath)
                if (createResult.isFailure) {
                    val reason = createResult.exceptionOrNull()?.message ?: "kesalahan I/O"
                    errors.add("Gagal membuat folder '${safeDisplayName(source.name)}': $reason")
                    return false
                }
            }

            var allChildrenSucceeded = true
            for (child in entry.children) {
                coroutineContext.ensureActive()
                val childOk = processEntry(
                    entry = child,
                    targetDirPath = destDirPath,
                    allowFastPathMove = false
                )
                if (!childOk) {
                    allChildrenSucceeded = false
                }
            }

            if (request.operation == TransferOperation.MOVE && allChildrenSucceeded) {
                val deleteResult = sourceProvider.delete(source.path, recursive = true)
                if (deleteResult.isFailure) {
                    errors.add("Gagal menghapus folder sumber '${safeDisplayName(source.name)}'")
                    return false
                }
            }

            return allChildrenSucceeded
        }

        /**
         * Menyalin satu file secara streaming dari sumber ke tujuan.
         *
         * Jika terjadi [UploadUnverifiedException] (termasuk pada rantai `cause`), berkas tujuan
         * TIDAK dihapus oleh cleanup karena belum terbukti parsial; penghitung byte tetap di-rollback,
         * error dicatat, dan pada operasi [TransferOperation.MOVE] sumber tidak dihapus.
         *
         * Batasan yang diketahui (known limitation): pada mode [ConflictAction.OVERWRITE],
         * file tujuan lama sudah ter-truncate saat stream output dibuka. Akibatnya, jika
         * transfer dibatalkan atau gagal di tengah jalan (selain [UploadUnverifiedException]),
         * file tujuan (termasuk isi lamanya) akan dihapus bersama sisa parsial sesuai spesifikasi
         * penghapusan file parsial.
         */
        private suspend fun processFile(
            source: VfsFile,
            destFilePath: String,
            overwrite: Boolean
        ): Boolean {
            var outputOpened = false
            var copiedBytesForFile = 0L
            val displayName = ConflictResolver.fileName(destFilePath).ifEmpty { source.name }
            try {
                sourceProvider.openInputStream(source.path).use { input ->
                    destProvider.openOutputStream(destFilePath, overwrite).use { output ->
                        outputOpened = true
                        val buffer = ByteArray(bufferSize)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            coroutineContext.ensureActive()
                            output.write(buffer, 0, read)
                            val readLong = read.toLong()
                            copiedBytesForFile += readLong
                            transferredBytes += readLong
                            progressBytes += readLong
                            emitProgress(currentFileName = source.name, force = false)
                        }
                        output.flush()
                    }
                }
            } catch (ce: CancellationException) {
                if (outputOpened) {
                    withContext(NonCancellable) {
                        cleanupPartial(destFilePath, displayName)
                    }
                }
                throw ce
            } catch (e: Exception) {
                val unverified = findUploadUnverified(e)
                var partialLeftBehind = false
                if (outputOpened && unverified == null) {
                    partialLeftBehind = withContext(NonCancellable) {
                        !cleanupPartial(destFilePath, displayName)
                    }
                }
                transferredBytes -= copiedBytesForFile
                progressBytes -= copiedBytesForFile
                errors.add(TransferFailureMessages.describeCopyFailure(e, source.name))
                if (partialLeftBehind) {
                    errors.add("File parsial tertinggal di tujuan: ${safeDisplayName(displayName)}")
                }
                return false
            }

            if (request.operation == TransferOperation.MOVE) {
                val verified = verifyDestinationFile(
                    destPath = destFilePath,
                    expectedSize = source.size.coerceAtLeast(0L),
                    copiedBytes = copiedBytesForFile
                )
                if (!verified) {
                    errors.add("Verifikasi ukuran file '${safeDisplayName(source.name)}' gagal setelah transfer")
                    return false
                }
                val deleteResult = sourceProvider.delete(source.path, recursive = false)
                if (deleteResult.isFailure) {
                    errors.add("Gagal menghapus file sumber '${safeDisplayName(source.name)}'")
                    filesTransferred++
                    filesCompleted++
                    emitProgress(currentFileName = source.name, force = true)
                    return false
                }
            }

            filesTransferred++
            filesCompleted++
            emitProgress(currentFileName = source.name, force = true)
            return true
        }

        private suspend fun resolveConflictAction(
            source: VfsFile,
            destPath: String
        ): ConflictAction {
            rememberedAction?.let { return it }
            val existingDest = findExistingFile(destPath)
            val decision = onConflict(
                ConflictInfo(
                    sourceFile = source,
                    destPath = destPath,
                    existingDest = existingDest
                )
            )
            if (decision.applyToAll) {
                rememberedAction = decision.action
            }
            return decision.action
        }

        fun emitProgress(currentFileName: String, force: Boolean) {
            val now = nowMillis()
            if (!force && lastProgressEmitMs != Long.MIN_VALUE && (now - lastProgressEmitMs) < PROGRESS_THROTTLE_MS) {
                return
            }
            lastProgressEmitMs = now
            hasEmittedProgress = true
            val elapsedMs = now - startTimeMs
            val speedBytesPerSec = if (elapsedMs > 0L) {
                (progressBytes.toDouble() * 1000.0 / elapsedMs.toDouble()).toLong()
            } else {
                0L
            }
            onProgress(
                TransferProgress(
                    jobId = request.jobId,
                    operation = request.operation,
                    currentFileName = currentFileName,
                    filesCompleted = filesCompleted,
                    totalFiles = totalFiles,
                    bytesTransferred = progressBytes,
                    totalBytes = totalBytes,
                    speedBytesPerSec = speedBytesPerSec
                )
            )
        }
    }

    private data class PlannedEntry(
        val file: VfsFile,
        val children: List<PlannedEntry>,
        val totalFileCount: Int,
        val totalByteSize: Long
    )

    companion object {
        const val DEFAULT_BUFFER_SIZE: Int = 128 * 1024
        private const val PROGRESS_THROTTLE_MS: Long = 100L
        const val MAX_RECURSION_DEPTH: Int = RecursionLimits.MAX_DEPTH
    }
}
