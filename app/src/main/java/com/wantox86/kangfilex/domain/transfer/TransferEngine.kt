package com.wantox86.kangfilex.domain.transfer

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.EntryNames
import com.wantox86.kangfilex.domain.vfs.RecursionLimits
import com.wantox86.kangfilex.domain.vfs.UploadUnverifiedException
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.AbortableStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.job
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.nio.file.NoSuchFileException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.coroutineContext

/**
 * Mesin salin/pindah. Kebijakan symlink (KF-30):
 * - Symlink (file maupun folder) di SUMBER tidak pernah ditelusuri, disalin, atau dihapus; dilaporkan terpisah.
 * - TUJUAN yang berupa symlink diikuti seperti `cp`/`mv` (m6): menyalin ke `L/` menulis ke target `L`. Karena itu
 *   guard "folder ke dirinya sendiri" memakai path kanonis, dan MOVE folder ditolak bila kanonis tak diketahui
 *   (FTP/SMB/SFTP tanpa realpath) sementara jalur tujuan melewati symlink.
 * - Keterbatasan TOCTOU (m7): pemeriksaan (listing/kanonis) dan operasi tidak atomik. Dengan `java.io`/SFTP/FTP/SMB
 *   tak ada pembukaan `O_NOFOLLOW` per komponen; symlink yang dibuat pihak lain SELAMA transfer bisa lolos
 *   pemeriksaan awal. Sebelum menghapus SETIAP folder sumber pada MOVE ada dua penjaga (tujuan di dalam subtree
 *   sumber, dan verifikasi ulang listing: entri di luar rencana -> sumber dipertahankan, hasil parsial). Ini menahan
 *   kasus terburuk (kehilangan data), termasuk server yang menyelesaikan symlink di sisi server tanpa memberi tahu
 *   klien (Samba/SMB, FTP), tetapi bukan jaminan penuh (jendela waktu antara verifikasi dan hapus tetap ada).
 * - Deteksi reparse SMB hanya pada server Windows (lihat `SmbDeletePlanner`).
 * - Server yang menyelesaikan symlink di sisi server tanpa path kanonis (Samba/SMB, FTP), ronde 4:
 *   (a) MOVE folder dengan FileId (SMB): SEBELUM menulis apa pun, FileId tiap komponen path tujuan (dari listing induk
 *   yang sudah dibaca penjaga jalur) dicocokkan dengan FileId semua folder di pohon rencana sumber; cocok = tujuan
 *   ada di dalam sumber (alias) -> ditolak tanpa menulis apa pun. Biaya listing tambahan: 0. Tanpa FileId (FTP):
 *   setelah folder tujuan dibuat, pohon sumber dipindai ulang level demi level (early exit) mencari entri baru.
 *   (b) Konflik OVERWRITE/merge pada tujuan yang ternyata sumber itu sendiri (alias induk, mis. `L -> P`, pindah
 *   `P/S` ke `L`): identitas sumber vs tujuan dibandingkan (path kanonis, FileId, atau heuristik nama+ukuran+mtime
 *   anak langsung) dan ditolak bila sama atau tak bisa dipastikan berbeda (fail-safe: bisa menolak salinan identik
 *   yang sah di server tanpa kanonis/FileId). Pemeriksaan identitas hanya pada tingkat atas (anak merge dianggap
 *   berbeda bila induknya terbukti berbeda).
 *   Keterbatasan: server dengan FileId tak unik bisa memicu penolakan palsu; COPY `S -> L` (`L -> S`) menghasilkan `S/S`
 *   satu tingkat (tak tak-berujung karena rencana dibuat sebelum menulis).
 *   (c) KF-34: anak merge yang ADA di server (`existsStrict`) tetapi tak tampil di listing induk (`existing == null`:
 *   listing gagal atau symlink disembunyikan parser) tak punya FileId untuk M-1; identitasnya dibuktikan lewat path
 *   kanonis, bila tak bisa -> ditolak per-item (fail-closed, folder itu tak disentuh). Folder yang sungguh tak ada
 *   (existsStrict=false) tetap dibuat/ditulis seperti biasa. Cek folder akar tujuan juga `existsStrict` (galat jaringan
 *   menghentikan transfer sebelum menulis; flag "dibuat engine" tak pernah true untuk folder lama). Tujuan yang HANYA
 *   beda huruf besar/kecil dari sumber di provider case-insensitive (SMB) ditolak dengan pesan khusus (fail-safe: tak
 *   pernah dilaporkan sukses karena klaim case-insensitive provider tak bisa dibuktikan).
 *   Keterbatasan yang DIKETAHUI dan sengaja tidak diubah: hardlink Local/SFTP tidak tercakup; COPY ke alias menghasilkan
 *   `S/S` sekali (terbatas); rename SMB di server sebagai operasi atomik tak dicakup pemeriksaan ini; FileId tak unik
 *   menolak merge yang sah (fail-safe); symlink yang tak terlihat dari listing mana pun tak bisa dideteksi klien.
 */
class TransferEngine(
    private val sourceProvider: VfsProvider,
    private val destProvider: VfsProvider = sourceProvider,
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val cleanupBackoffMs: List<Long> = listOf(300L, 1000L, 2000L),
    /** Batas total waktu menghapus file parsial; lewat batas dicatat sebagai leftover supaya Cancel tidak menggantung. */
    private val cleanupTimeoutMs: Long = DEFAULT_CLEANUP_TIMEOUT_MS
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
        // FileId komponen path tujuan yang sudah ada (null = penjaga ini tak dijalankan / tak ada FileId).
        var destWalkIds: List<Long>? = null
        var canonicalSafe = false

        // Guard self-copy / subfolder BEFORE any write I/O. Dibandingkan pada bentuk path biasa DAN kanonis
        // (symlink diselesaikan), supaya tujuan yang lewat symlink ke dalam folder sumber juga tertolak.
        if (sameProvider) {
            val ci = destProvider.caseInsensitive
            val canonicalDestKnown = canonicalOrNull(destProvider, destDir)
            val canonicalDest = canonicalDestKnown ?: destDir
            var canonicalKnownForAll = canonicalDestKnown != null
            canonicalSafe = false
            var movesDirectory = false
            for (source in request.sources) {
                // Symlink tidak pernah ditelusuri (dilewati), jadi tidak relevan untuk guard ini.
                if (source.isDirectory && !source.isSymlink) {
                    movesDirectory = true
                    val normalizedSource = ConflictResolver.normalizePath(source.path)
                    val canonicalSourceKnown = canonicalOrNull(sourceProvider, source.path)
                    if (canonicalSourceKnown == null) canonicalKnownForAll = false
                    val canonicalSource = canonicalSourceKnown ?: normalizedSource
                    val isInside = isSelfOrInside(destDir, normalizedSource, ci) ||
                        isSelfOrInside(canonicalDest, canonicalSource, ci)
                    if (isInside) {
                        throw TransferException(
                            "Tidak bisa menyalin/memindahkan folder '${safeDisplayName(source.name)}' ke dirinya sendiri atau subfoldernya"
                        )
                    }
                }
            }
            canonicalSafe = canonicalKnownForAll
            // Provider yang tak bisa memberi path kanonis (FTP/SMB, atau realpath SFTP gagal): tujuan yang dicapai
            // lewat symlink bisa ternyata berada di dalam folder sumber (L -> S, pindahkan S ke L). MOVE lalu
            // menyalin ke S/S dan menghapus S beserta salinannya = data hilang. Tak bisa dibuktikan aman -> tolak.
            if (request.operation == TransferOperation.MOVE && movesDirectory && !canonicalKnownForAll) {
                val walk = destPathWalk(destProvider, destDir)
                if (walk.risk != null) throw TransferException(walk.risk)
                destWalkIds = walk.dirIds
            }
        }

        // Phase 1: Preparation - recursively expand directories and count total files & bytes
        // visitedCanonicalPaths = himpunan path kanonis folder pada jalur rekursi saat ini (deteksi siklus).
        // (Dijalankan sebelum membuat folder tujuan: galat/penolakan di sini tidak meninggalkan apa pun di tujuan.)
        val visitedCanonicalPaths = HashSet<String>()
        val plannedSources = request.sources.map { planEntry(it, depth = 0, visitedCanonicalPaths) }

        // Pemeriksaan MENYELURUH berbasis FileId sebelum menulis apa pun (B-1): tak ada komponen path tujuan (yang
        // sudah ada) boleh beridentitas sama dengan folder mana pun di pohon sumber (alias ke S, S/sub, S/C, ...).
        // treeIds = FileId semua folder di pohon rencana sumber; juga dipakai cek merge/OVERWRITE (M-1).
        val treeIds = HashSet<Long>()
        var treeKnown = true
        if (sameProvider) {
            fun collect(p: PlannedEntry) {
                if (!p.file.isDirectory || p.file.isSymlink) return
                if (p.file.hasKnownFileId) treeIds.add(p.file.fileId) else treeKnown = false
                p.children.forEach(::collect)
            }
            plannedSources.forEach(::collect)
        }
        var destIdsVerified = false
        if (destWalkIds != null) {
            if (destWalkIds.any { it in treeIds }) {
                throw TransferException(
                    "Tujuan berada di dalam folder yang dipindah (symlink/alias yang diselesaikan server); " +
                        "dihentikan SEBELUM ada yang ditulis, tidak ada data yang diubah. Pilih tujuan lain atau pakai Salin"
                )
            }
            destIdsVerified = treeKnown && destWalkIds.isNotEmpty()
        }

        // existsStrict (fail-closed): galat jaringan = tak diketahui, BUKAN "belum ada". `exists` biasa menelan galat
        // lalu mengira folder lama sebagai baru sehingga flag rootCreatedByEngine bisa salah true (folder lama dibuang).
        var rootCreatedByEngine = false
        var createdIntermediates = 0
        val rootExists = try {
            destProvider.existsStrict(destDir)
        } catch (ce: CancellationException) {
            throw ce
        } catch (cause: Throwable) {
            throw TransferException(
                "Folder tujuan tidak bisa diperiksa (galat jaringan); dihentikan sebelum ada yang ditulis, coba lagi",
                cause
            )
        }
        if (!rootExists) {
            createdIntermediates = countMissingAncestors(destDir)
            destProvider.createDirectory(destDir).getOrElse { cause ->
                throw TransferException("Gagal membuat direktori tujuan", cause)
            }
            rootCreatedByEngine = true
        }
        val totalFiles = plannedSources.sumOf { it.totalFileCount }
        val totalBytes = plannedSources.sumOf { it.totalByteSize }

        val session = ExecutionSession(
            request = request,
            sameProvider = sameProvider,
            // Pindai ulang pohon sumber setelah folder tujuan dibuat: hanya bila jalur kanonis tak diketahui DAN
            // pemeriksaan FileId tak bisa dipakai (FTP/SMB tanpa FileId).
            scanSourceAfterCreate = request.operation == TransferOperation.MOVE && sameProvider &&
                !destIdsVerified && !canonicalSafe,
            sourceTreeIds = treeIds,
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

        // Rescan menolak dan folder akar tujuan baru dibuat engine ini: buang (non-rekursif; gagal bila tak kosong).
        if (rootCreatedByEngine && session.rescanRejected && session.filesTransferred == 0 && session.filesSkipped == 0) {
            val removed = try {
                destProvider.delete(destDir, recursive = false).isSuccess
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (!removed) {
                session.errors.add(leftoverRootMessage(destDir, createdIntermediates))
            } else if (createdIntermediates > 0) {
                session.errors.add(
                    "$createdIntermediates folder perantara di atas '${safeDisplayName(ConflictResolver.fileName(destDir))}' " +
                        "juga baru dibuat transfer ini dan tidak dibuang otomatis; hapus manual bila tak diperlukan"
                )
            }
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

    private fun isSelfOrInside(candidate: String, ancestor: String, ignoreCase: Boolean = false): Boolean {
        val c = if (ignoreCase) candidate.lowercase() else candidate
        val a = if (ignoreCase) ancestor.lowercase() else ancestor
        if (c == a) return true
        return if (a == "/") c.startsWith("/") && c != "/" else c.startsWith("$a/")
    }

    /**
     * Jumlah folder leluhur [destDir] yang belum ada (akan ikut dibuat `createDirectory` berlapis). Best effort:
     * galat saat memeriksa menghentikan hitungan (hanya dipakai untuk pesan jujur, bukan untuk keputusan keamanan).
     */
    private suspend fun countMissingAncestors(destDir: String): Int {
        var count = 0
        var parent = ConflictResolver.parentPath(destDir)
        var guard = 0
        while (parent.isNotEmpty() && parent != "/" && guard++ < MAX_RECURSION_DEPTH) {
            val present = try {
                destProvider.existsStrict(parent)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return count
            }
            if (present) break
            count++
            parent = ConflictResolver.parentPath(parent)
        }
        return count
    }

    /**
     * Pesan jujur saat folder akar tujuan yang baru dibuat engine gagal dibuang: klaim "kosong" hanya bila listing
     * membuktikannya; bila ada isi atau tak bisa diperiksa, katakan itu. Folder perantara dilaporkan terpisah.
     */
    private suspend fun leftoverRootMessage(destDir: String, intermediates: Int): String {
        val shown = safeDisplayName(ConflictResolver.fileName(destDir))
        val listing = try {
            destProvider.listFiles(destDir).getOrNull()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        val base = when {
            listing == null ->
                "Folder tujuan '$shown' yang baru dibuat tidak bisa dibuang dan tersisa (isinya tak bisa diperiksa), periksa dan hapus manual"
            listing.isEmpty() -> "Folder tujuan '$shown' yang baru dibuat tersisa (kosong), hapus manual"
            else -> "Folder tujuan '$shown' yang baru dibuat tidak bisa dibuang karena ada isinya (${listing.size} entri), periksa manual"
        }
        return if (intermediates > 0) {
            "$base; $intermediates folder perantara di atasnya juga baru dibuat dan tidak dibuang otomatis"
        } else {
            base
        }
    }

    /** Path kanonis dari provider, atau `null` bila tak diketahui (lihat [VfsProvider.canonicalPathOrNull]). */
    private suspend fun canonicalOrNull(provider: VfsProvider, path: String): String? =
        try {
            provider.canonicalPathOrNull(path)?.let { ConflictResolver.normalizePath(it) }?.takeIf { it.isNotEmpty() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

    private suspend fun canonicalOrNormalized(provider: VfsProvider, path: String): String =
        canonicalOrNull(provider, path) ?: ConflictResolver.normalizePath(path)

    private enum class Identity { SAME, DIFFERENT, UNKNOWN }

    private class DestWalk(val risk: String?, val dirIds: List<Long>?)

    /**
     * Pengaman MOVE folder untuk provider tanpa path kanonis: telusuri tiap komponen path tujuan lewat listing
     * induknya. `risk` berisi pesan galat bila ada komponen berupa symlink atau jalur tak bisa diverifikasi (termasuk
     * galat jaringan pada `existsStrict`: fail-closed); `null` bila aman (atau komponen belum ada, jadi akan dibuat
     * sebagai folder biasa). `dirIds` = FileId semua komponen folder yang sudah ada BILA semuanya diketahui
     * (selain itu `null`), dipakai pemeriksaan alias berbasis identitas tanpa listing tambahan.
     */
    private suspend fun destPathWalk(provider: VfsProvider, destDir: String): DestWalk {
        val norm = ConflictResolver.normalizePath(destDir)
        if (norm.isEmpty() || norm == "/") return DestWalk(null, null)
        val ci = provider.caseInsensitive
        var current = if (norm.startsWith("/")) "/" else ""
        val ids = ArrayList<Long>()
        var idsKnown = true
        for (segment in norm.trim('/').split('/').filter { it.isNotEmpty() }) {
            coroutineContext.ensureActive()
            val listing = try {
                provider.listFiles(current).getOrNull()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } ?: return DestWalk(
                "Jalur tujuan tidak bisa diverifikasi (bukan symlink ke folder sumber?); " +
                    "memindahkan folder dihentikan demi keamanan, coba Salin atau pilih tujuan lain",
                null
            )
            val entry = listing.firstOrNull { it.name.equals(segment, ignoreCase = ci) }
            if (entry == null) {
                // Tak muncul di listing: bisa memang belum ada (aman), atau symlink yang disembunyikan parser
                // (mis. MLSD `OS.unix=slink`). Bila ternyata ada -> tak terverifikasi, bukan aman.
                val probe = ConflictResolver.joinPath(current, segment)
                val present = try {
                    provider.existsStrict(probe)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Galat jaringan: TAK terverifikasi (fail-closed), bukan "tidak ada".
                    return DestWalk(
                        "Jalur tujuan '${safeDisplayName(segment)}' tidak bisa diverifikasi (galat jaringan saat memeriksa); " +
                            "memindahkan folder dihentikan demi keamanan, coba lagi atau pakai Salin",
                        null
                    )
                }
                if (!present) return DestWalk(null, if (idsKnown) ids else null)
                return DestWalk(
                    "Jalur tujuan '${safeDisplayName(segment)}' ada di server tetapi tidak tampil di listing " +
                        "(kemungkinan symlink tersembunyi); memindahkan folder dihentikan demi keamanan, " +
                        "coba Salin atau pilih tujuan lain",
                    null
                )
            }
            if (entry.isSymlink) {
                return DestWalk(
                    "Tujuan dicapai lewat symlink '${safeDisplayName(entry.name)}'; memindahkan folder ke sini " +
                        "ditolak karena server ini tak bisa memastikan tujuannya di luar folder yang dipindah " +
                        "(bisa menghapus data). Buka path aslinya, atau pakai Salin",
                    null
                )
            }
            if (entry.isDirectory) {
                if (entry.hasKnownFileId) ids.add(entry.fileId) else idsKnown = false
            }
            current = ConflictResolver.joinPath(current, entry.name)
        }
        return DestWalk(null, if (idsKnown) ids else null)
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
        // Kanonis per folder hanya bila murah (lokal); SFTP realpath = 1 round-trip per folder, tak sepadan
        // (symlink dilewati, jadi loop hanya mungkin lewat bind-mount/hardlink dir yang dibatasi MAX_DEPTH).
        val canonical = if (sourceProvider.canonicalPathIsCheap) {
            canonicalOrNormalized(sourceProvider, file.path)
        } else {
            ConflictResolver.normalizePath(file.path)
        }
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
        val ci = destProvider.caseInsensitive
        val listing = destProvider.listFiles(parent).getOrNull() ?: return null
        val exact = listing.firstOrNull { item ->
            ConflictResolver.normalizePath(item.path) == normalizedDest || item.name == targetName
        }
        if (exact != null || !ci) return exact
        // Provider case-insensitive (SMB): existsStrict tak membedakan huruf, jadi entri 'docs' di listing adalah
        // tujuan sah untuk 'Docs'. Tanpa ini anak merge salah dianggap "tersembunyi" (false positive backstop KF-34).
        val lower = targetName.lowercase(Locale.ROOT)
        return listing.firstOrNull { it.name.lowercase(Locale.ROOT) == lower }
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
     *
     * Total waktu dibatasi [cleanupTimeoutMs]. Karena I/O kontrol FTP blocking (tidak peka pembatalan coroutine),
     * saat batas habis [VfsProvider.abortInFlightOperations] dipanggil agar thread yang masih memegang koneksi
     * kontrol/mutex provider langsung gagal dan mutex terlepas; operasi tujuan berikutnya membuka koneksi baru.
     * Selama jeda singkat itu operasi lain pada provider yang sama menunggu mutex. Hasil: file dicatat tertinggal.
     */
    private suspend fun cleanupPartial(destFilePath: String, displayName: String): Boolean {
        // Server mati total: delete bisa menunggu timeout kontrol berlapis (puluhan detik x percobaan).
        // Batasi total waktu; bila lewat, catat sebagai file parsial tertinggal.
        // Attempts dijalankan di coroutine terpisah: withContext(ioDispatcher) pada provider bisa berjalan inline
        // di thread pemanggil, dan I/O blocking di sana akan membuat withTimeout tak pernah sempat menembak.
        val scope = CoroutineScope(ioDispatcher + SupervisorJob())
        val attempts = scope.async { cleanupPartialAttempts(destFilePath) }
        val done = try {
            withTimeoutOrNull(cleanupTimeoutMs.coerceAtLeast(1L)) { attempts.await() }
        } finally {
            if (!attempts.isCompleted) attempts.cancel()
            scope.cancel()
        }
        if (done == true) return true
        if (done == null) runCatching { destProvider.abortInFlightOperations() }
        _leftoverPartials.add("$displayName ($destFilePath)")
        return false
    }

    private suspend fun cleanupPartialAttempts(destFilePath: String): Boolean {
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
        private val scanSourceAfterCreate: Boolean,
        private val sourceTreeIds: Set<Long>,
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
        /** Pemindaian ulang pohon sumber menolak MOVE (tujuan ternyata di dalam sumber). */
        var rescanRejected: Boolean = false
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
                // Dihitung sebagai galat saja (bukan juga filesSkipped) agar ringkasan tidak menghitung ganda.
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

            // Fail-closed: galat jaringan (FTP/SMB menelan exception di exists) = tak terverifikasi, jangan menulis.
            val destExists = try {
                destProvider.existsStrict(initialDestPath)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                errors.add(
                    "Tujuan '${safeDisplayName(source.name)}' tidak bisa diperiksa (galat jaringan); " +
                        "dilewati demi keamanan, tidak ada yang ditulis. Coba lagi"
                )
                filesCompleted += entry.totalFileCount
                progressBytes += entry.totalByteSize
                emitProgress(currentFileName = source.name, force = true)
                return false
            }
            if (destExists) {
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
                        val destNorm = ConflictResolver.normalizePath(initialDestPath)
                        val srcNorm = ConflictResolver.normalizePath(source.path)
                        val exactSame = destNorm == srcNorm
                        // Server SMB tak membedakan huruf besar/kecil: tujuan yang hanya beda huruf dari sumber ADALAH
                        // sumber itu sendiri. Tetap ditolak (fail-safe; tak pernah dilaporkan "berhasil" karena
                        // provider bisa saja salah mengklaim case-insensitive) tetapi dengan pesan yang jelas.
                        val caseOnlySame = !exactSame && destProvider.caseInsensitive &&
                            destNorm.equals(srcNorm, ignoreCase = true)
                        // M-1: folder tujuan yang sudah ada tak boleh beridentitas sama dengan folder mana pun di pohon
                        // sumber (alias ke S/sub, dst). Berlaku di semua tingkat (listing induk sudah dibaca di atas).
                        if (sameProvider && source.isDirectory && existing != null && existing.isDirectory &&
                            existing.hasKnownFileId && existing.fileId in sourceTreeIds && !exactSame
                        ) {
                            errors.add(
                                if (caseOnlySame) caseOnlyRefusal(source.name)
                                else "Tidak bisa menimpa '${safeDisplayName(source.name)}': folder tujuan sama dengan/di dalam folder sumber " +
                                    "(alias server atau FileId tak unik). Tidak ada yang ditulis; pilih tujuan lain"
                            )
                            filesCompleted += entry.totalFileCount
                            progressBytes += entry.totalByteSize
                            emitProgress(currentFileName = source.name, force = true)
                            return false
                        }
                        // Cek identitas: tingkat atas selalu (anak merge dianggap berbeda bila induknya terbukti
                        // berbeda). Backstop anak merge (ronde 5, KF-34): folder yang ADA di server (existsStrict) tetapi
                        // tak tampil di listing induk (existing == null: listing gagal atau symlink disembunyikan
                        // parser) tak bisa dicek FileId-nya (M-1 melewatinya) -> buktikan identitas lewat kanonis, bila
                        // tak bisa tolak fail-closed. Folder yang sungguh tak ada tak sampai sini (destExists=false).
                        val hiddenChildDir = sameProvider && source.isDirectory && existing == null && !allowFastPathMove
                        if (sameProvider && (allowFastPathMove || hiddenChildDir) && !exactSame) {
                            val identity = identityOf(source, existing, initialDestPath)
                            if (identity != Identity.DIFFERENT) {
                                errors.add(
                                    when {
                                        caseOnlySame -> caseOnlyRefusal(source.name)
                                        hiddenChildDir ->
                                            "Tidak bisa menggabungkan folder '${safeDisplayName(source.name)}': tujuannya ada di server " +
                                                "tetapi tak tampil di listing (listing gagal atau symlink/alias tersembunyi), jadi tak bisa " +
                                                "dipastikan bukan bagian dari sumber. Folder ini tidak disentuh; pilih tujuan lain"
                                        else ->
                                            "Tidak bisa menimpa '${safeDisplayName(source.name)}': tujuan mungkin sama dengan sumber " +
                                                "(alias di server) atau tak bisa dipastikan berbeda. Tidak ada yang ditulis; " +
                                                "bila memang file/folder yang sama persis, pilih Lewati"
                                    }
                                )
                                filesCompleted += entry.totalFileCount
                                progressBytes += entry.totalByteSize
                                emitProgress(currentFileName = source.name, force = true)
                                return false
                            }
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
                processDirectory(entry, finalDestPath, isMergeDir, topLevel = allowFastPathMove, rootDestDir = targetDirPath)
            } else {
                processFile(source, finalDestPath, overwrite)
            }
        }

        private suspend fun processDirectory(
            entry: PlannedEntry,
            destDirPath: String,
            isMergeDir: Boolean,
            topLevel: Boolean,
            rootDestDir: String
        ): Boolean {
            val source = entry.file
            if (!isMergeDir) {
                val createResult = destProvider.createDirectory(destDirPath)
                if (createResult.isFailure) {
                    val reason = createResult.exceptionOrNull()?.message ?: "kesalahan I/O"
                    errors.add("Gagal membuat folder '${safeDisplayName(source.name)}': $reason")
                    return false
                }
                // Pemindaian ulang pohon sumber (hanya tingkat atas, hanya bila FileId/kanonis tak bisa dipakai): bila
                // membuat folder tujuan ternyata memunculkan entri baru DI MANA PUN di pohon sumber, tujuan berada di
                // dalam sumber lewat symlink yang diselesaikan server (Samba/FTP). Hentikan SEBELUM ada file yang
                // disalin/dihapus; folder kosong yang baru dibuat tadi dibuang lagi (non-rekursif).
                if (scanSourceAfterCreate && topLevel) {
                    val extra = newEntriesInSourceTree(entry)
                    if (extra == null || extra.isNotEmpty()) {
                        rescanRejected = true
                        val removed = try {
                            destProvider.delete(destDirPath, recursive = false).isSuccess
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            false
                        }
                        val progressNote = if (filesTransferred > 0) {
                            "${filesTransferred} file dari item lain sudah dipindah/disalin sebelum ini ke ${safeDisplayName(rootDestDir)}"
                        } else {
                            "belum ada file yang ditulis oleh transfer ini"
                        }
                        val leftover = if (removed) "" else
                            "; folder kosong '${safeDisplayName(destDirPath)}' tersisa di tujuan, hapus manual"
                        errors.add(
                            "Folder '${safeDisplayName(source.name)}' tidak dipindah: tujuan ternyata berada di dalam " +
                                "folder sumber (symlink yang diselesaikan server) atau sumber tak bisa diverifikasi. " +
                                "Isi folder ini tidak disentuh ($progressNote$leftover); pilih tujuan lain atau pakai Salin"
                        )
                        return false
                    }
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
                // Penjaga sebelum menghapus SETIAP folder sumber (bukan hanya tingkat atas): tujuan tak boleh di dalam
                // subtree folder ini, dan isi folder saat ini tak boleh memuat entri yang tidak ada di rencana
                // (mis. salinan tujuan muncul di dalam sumber lewat symlink yang disembunyikan server, atau file
                // baru dari pihak lain). Bila curiga: folder dipertahankan, hasil dihitung parsial.
                val keepReason = sourceKeepReason(entry, destDirPath, rootDestDir, topLevel)
                if (keepReason != null) {
                    errors.add(keepReason)
                    return false
                }
                val deleteResult = sourceProvider.delete(source.path, recursive = true)
                if (deleteResult.isFailure) {
                    errors.add("Gagal menghapus folder sumber '${safeDisplayName(source.name)}'")
                    return false
                }
            }

            return allChildrenSucceeded
        }

        /** Entri di listing sumber SEKARANG yang tidak ada di rencana; `null` bila listing gagal (tak terverifikasi). */
        private suspend fun newEntriesInSource(entry: PlannedEntry): List<VfsFile>? {
            val ci = sourceProvider.caseInsensitive
            val planned = entry.children.mapTo(HashSet()) { if (ci) it.file.name.lowercase(Locale.ROOT) else it.file.name }
            val now = try {
                sourceProvider.listFiles(entry.file.path).getOrNull()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } ?: return null
            return now.filter { (if (ci) it.name.lowercase(Locale.ROOT) else it.name) !in planned }
        }

        /**
         * Pindai ulang SELURUH pohon sumber (hanya folder yang ada di rencana, tanpa mengikuti symlink terdeteksi,
         * kedalaman dibatasi rencana/[MAX_RECURSION_DEPTH]) mencari entri yang tidak ada di rencana; early exit pada
         * temuan pertama. `null` bila listing gagal (tak terverifikasi). Biaya: 1 listing per folder sumber.
         */
        private suspend fun newEntriesInSourceTree(entry: PlannedEntry, depth: Int = 0): List<VfsFile>? {
            coroutineContext.ensureActive()
            if (depth >= MAX_RECURSION_DEPTH) return null
            val extra = newEntriesInSource(entry) ?: return null
            if (extra.isNotEmpty()) return extra
            for (child in entry.children) {
                if (!child.file.isDirectory || child.file.isSymlink) continue
                val deeper = newEntriesInSourceTree(child, depth + 1) ?: return null
                if (deeper.isNotEmpty()) return deeper
            }
            return emptyList()
        }

        private fun caseOnlyRefusal(name: String): String =
            "Tidak bisa menimpa '${safeDisplayName(name)}': tujuan hanya beda huruf besar/kecil dari sumber " +
                "(server SMB umumnya tak membedakannya, jadi kemungkinan ini file/folder yang sama). " +
                "Tidak ada yang ditulis; pilih Lewati"

        private suspend fun listOrNull(provider: VfsProvider, path: String): List<VfsFile>? =
            try {
                provider.listFiles(path).getOrNull()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }

        /**
         * Apakah tujuan [existing] (di [destPath]) ITU SENDIRI sumber [source] lewat alias server? Berurutan:
         * path kanonis (keduanya diketahui), FileId (keduanya diketahui), lalu heuristik fail-safe tanpa
         * FileId/kanonis: file = nama+ukuran+mtime sama; folder = himpunan anak langsung (nama, jenis, ukuran,
         * mtime) sama. Tak bisa ditentukan -> [Identity.UNKNOWN] (dianggap tidak aman oleh pemanggil).
         */
        private suspend fun identityOf(source: VfsFile, existing: VfsFile?, destPath: String): Identity {
            val srcCanon = canonicalOrNull(sourceProvider, source.path)
            val dstCanon = canonicalOrNull(destProvider, destPath)
            if (srcCanon != null && dstCanon != null) {
                val ci = destProvider.caseInsensitive
                return if (srcCanon == dstCanon || (ci && srcCanon.equals(dstCanon, ignoreCase = true))) Identity.SAME
                else Identity.DIFFERENT
            }
            if (existing == null) return Identity.UNKNOWN
            if (source.hasKnownFileId && existing.hasKnownFileId) {
                return if (source.fileId == existing.fileId) Identity.SAME else Identity.DIFFERENT
            }
            if (!source.isDirectory) {
                return if (source.size == existing.size && source.lastModified == existing.lastModified) Identity.SAME
                else Identity.DIFFERENT
            }
            val a = listOrNull(sourceProvider, source.path) ?: return Identity.UNKNOWN
            if (a.isEmpty()) return Identity.DIFFERENT // tak ada yang bisa hilang/tertimpa
            val b = listOrNull(destProvider, existing.path) ?: return Identity.UNKNOWN
            fun key(f: VfsFile) = "${f.name}|${f.isDirectory}|${f.size}|${f.lastModified}"
            return if (a.map(::key).sorted() == b.map(::key).sorted()) Identity.SAME else Identity.DIFFERENT
        }

        /**
         * Alasan folder sumber HARUS dipertahankan (pesan galat) atau `null` bila aman dihapus.
         * 1) invarian jalur: tujuan di dalam subtree sumber (versi kanonis hanya untuk tingkat atas; string untuk
         *    semua tingkat); 2) verifikasi ulang: listing sumber SEKARANG tak boleh punya entri di luar rencana.
         *    Ini provider-agnostik dan menutup kasus server yang menyelesaikan symlink di sisi server tanpa
         *    memberi tahu klien (Samba lewat SMB, symlink yang dibuang parser MLSD FTP): salinan `S/S` akan muncul
         *    sebagai entri baru di `S`.
         */
        private suspend fun sourceKeepReason(
            entry: PlannedEntry,
            destDirPath: String,
            rootDestDir: String,
            topLevel: Boolean
        ): String? {
            val source = entry.file
            val shown = safeDisplayName(source.name)
            if (destinationInsideSource(source.path, destDirPath, rootDestDir, canonical = topLevel)) {
                return "Folder sumber '$shown' sengaja dipertahankan: tujuan berada " +
                    "di dalam folder sumber, menghapusnya akan ikut membuang salinannya"
            }
            val extra = newEntriesInSource(entry)
                ?: return "Folder sumber '$shown' dipertahankan: isinya tidak bisa diverifikasi ulang sebelum " +
                    "dihapus. Salinan sudah ada di tujuan, periksa manual lalu hapus sumbernya sendiri bila perlu"
            if (extra.isNotEmpty()) {
                val names = extra.take(3).joinToString(", ") { "'${safeDisplayName(it.name)}'" }
                return "Folder sumber '$shown' dipertahankan: ada entri baru di dalamnya ($names" +
                    "${if (extra.size > 3) ", ..." else ""}) yang tidak ada saat transfer direncanakan " +
                    "(bisa salinan tujuan lewat symlink di server, atau file baru dari pihak lain). " +
                    "Salinan sudah di tujuan, periksa manual"
            }
            return null
        }

        private suspend fun destinationInsideSource(
            sourcePath: String,
            vararg destPaths: String,
            canonical: Boolean = true
        ): Boolean {
            if (!sameProvider) return false
            val ci = destProvider.caseInsensitive
            val srcNorm = ConflictResolver.normalizePath(sourcePath)
            val srcCanon = if (canonical) canonicalOrNull(sourceProvider, sourcePath) else null
            for (d in destPaths) {
                if (isSelfOrInside(ConflictResolver.normalizePath(d), srcNorm, ci)) return true
                if (!canonical) continue
                val dCanon = canonicalOrNull(destProvider, d)
                if (srcCanon != null && dCanon != null && isSelfOrInside(dCanon, srcCanon, ci)) return true
            }
            return false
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
        @OptIn(InternalCoroutinesApi::class)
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
                        // Read/write soket yang menggantung tidak peka terhadap pembatalan coroutine;
                        // saat dibatalkan, putus paksa stream yang mendukungnya supaya langsung lepas.
                        val abortHandle = coroutineContext.job.invokeOnCompletion(onCancelling = true) { cause ->
                            if (cause != null) abortInBackground(input, output)
                        }
                        try {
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
                        } finally {
                            abortHandle.dispose()
                        }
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
                if (!coroutineContext.job.isActive) {
                    // Exception I/O akibat abort paksa saat Cancel: perlakukan sebagai pembatalan, bukan kegagalan.
                    if (outputOpened) {
                        withContext(NonCancellable) {
                            cleanupPartial(destFilePath, displayName)
                        }
                    }
                    throw CancellationException("Transfer dibatalkan").apply { initCause(e) }
                }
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

        /** Abort di thread terpisah: penutupan soket TLS bisa blocking dan Cancel dipanggil dari thread UI. */
        private fun abortInBackground(vararg streams: Any) {
            val targets = streams.filterIsInstance<AbortableStream>()
            if (targets.isEmpty()) return
            Thread({ targets.forEach { runCatching { it.abort() } } }, "transfer-abort")
                .apply { isDaemon = true }
                .start()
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
        const val DEFAULT_CLEANUP_TIMEOUT_MS: Long = 12_000L
        private const val PROGRESS_THROTTLE_MS: Long = 100L
        const val MAX_RECURSION_DEPTH: Int = RecursionLimits.MAX_DEPTH
    }
}
