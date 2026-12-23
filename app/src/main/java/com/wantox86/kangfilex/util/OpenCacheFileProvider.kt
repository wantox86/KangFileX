package com.wantox86.kangfilex.util

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import com.wantox86.kangfilex.domain.open.OpenCache
import java.io.File

/**
 * [FileProvider] yang mencatat pemakaian file cache: tiap aplikasi tujuan membaca URI, TTL 24 jam dihitung
 * ulang, sehingga file yang masih dipakai tidak disapu [OpenCache.purgeStale].
 */
class OpenCacheFileProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val descriptor = super.openFile(uri, mode)
        context?.let { ctx ->
            val root = File(ctx.cacheDir, OpenCache.DIR_NAME)
            OpenCache.cachedFileFor(root, uri.pathSegments)?.let { OpenCache(root).touch(it) }
        }
        return descriptor
    }
}
