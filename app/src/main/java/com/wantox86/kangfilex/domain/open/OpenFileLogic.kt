package com.wantox86.kangfilex.domain.open

import android.content.ActivityNotFoundException
import com.wantox86.kangfilex.domain.model.VfsFile
import java.io.File

/** Permintaan membuka satu file lokal (path absolut di filesystem lokal, bisa salinan cache) lewat aplikasi lain. */
data class OpenRequest(
    val path: String,
    val displayName: String,
    val mime: String,
    /** Terisi = putar langsung dari server; [path] tidak dipakai. */
    val stream: StreamTarget? = null
) {
    val extension: String get() = MimeResolver.extensionOf(displayName)
}

/** URI stream dan berkas asalnya (untuk jatuh kembali ke jalur unduh). */
data class StreamTarget(val uri: String, val file: VfsFile)

/** Resolver MIME murni dari ekstensi nama file; pencarian sebenarnya (MimeTypeMap) disuntikkan agar bisa dites. */
object MimeResolver {
    const val FALLBACK = "application/octet-stream"

    /** Ekstensi huruf kecil tanpa titik; kosong bila tak ada (".bashrc" dan "nama." dianggap tanpa ekstensi). */
    fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return ""
        return name.substring(dot + 1).lowercase()
    }

    fun resolve(name: String, lookup: (String) -> String?): String {
        val ext = extensionOf(name)
        if (ext.isEmpty()) return FALLBACK
        val found = try {
            lookup(ext)
        } catch (_: RuntimeException) {
            null
        }
        return found?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it.contains('/') } ?: FALLBACK
    }
}

enum class OpenLaunchResult { LAUNCHED, NO_APP, FAILED }

/** Memisahkan penanganan ActivityNotFoundException dari Activity supaya bisa dites. */
object OpenLaunchGuard {
    fun tryLaunch(start: () -> Unit): OpenLaunchResult = try {
        start()
        OpenLaunchResult.LAUNCHED
    } catch (_: ActivityNotFoundException) {
        OpenLaunchResult.NO_APP
    } catch (_: SecurityException) {
        OpenLaunchResult.FAILED
    } catch (_: IllegalArgumentException) {
        OpenLaunchResult.FAILED
    }
}

/** Keputusan apa yang dilakukan saat sebuah file di-tap. */
sealed interface OpenPlan {
    /** Buka langsung dari path lokal (di bawah root penyimpanan utama yang dicakup FileProvider). */
    data object DirectLocal : OpenPlan

    /** Salin dulu ke cache (remote, atau lokal di luar root FileProvider); [needsConfirm] bila besar. */
    data class CopyToCache(val needsConfirm: Boolean) : OpenPlan
}

object OpenPlanner {
    const val LARGE_FILE_BYTES: Long = 100L * 1024 * 1024

    fun plan(
        file: VfsFile,
        localProviderId: String,
        primaryStorageRoot: String?,
        largeThreshold: Long = LARGE_FILE_BYTES
    ): OpenPlan {
        val isLocal = file.providerId == localProviderId
        if (isLocal && primaryStorageRoot != null && isUnder(file.path, primaryStorageRoot)) {
            return OpenPlan.DirectLocal
        }
        return OpenPlan.CopyToCache(needsConfirm = file.size > largeThreshold)
    }

    internal fun isUnder(path: String, root: String): Boolean {
        val p = try { File(path).canonicalPath } catch (_: Exception) { return false }
        val r = try { File(root).canonicalPath } catch (_: Exception) { return false }
        return p == r || p.startsWith(if (r.endsWith(File.separator)) r else r + File.separator)
    }
}
