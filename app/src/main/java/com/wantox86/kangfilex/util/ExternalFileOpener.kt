package com.wantox86.kangfilex.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.wantox86.kangfilex.domain.open.OpenCache
import com.wantox86.kangfilex.domain.open.OpenLaunchGuard
import com.wantox86.kangfilex.domain.open.OpenLaunchResult
import com.wantox86.kangfilex.domain.open.OpenRequest
import java.io.File

/** Lapisan tipis Android untuk membuka/membagikan file lewat FileProvider (tidak pernah file://). */
object ExternalFileOpener {

    fun mimeFromExtension(extension: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)

    private fun authority(context: Context) = "${context.packageName}.fileprovider"

    fun open(context: Context, request: OpenRequest): OpenLaunchResult {
        val uri = request.streamUri?.let(android.net.Uri::parse) ?: try {
            FileProvider.getUriForFile(context, authority(context), File(request.path))
        } catch (_: IllegalArgumentException) {
            return OpenLaunchResult.FAILED
        }
        if (request.streamUri == null) {
            OpenCache(File(context.cacheDir, OpenCache.DIR_NAME)).touch(File(request.path))
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, request.mime)
            clipData = ClipData.newRawUri(request.displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return OpenLaunchGuard.tryLaunch { context.startActivity(intent) }
    }

    fun share(context: Context, request: OpenRequest): OpenLaunchResult {
        val uri = try {
            FileProvider.getUriForFile(context, authority(context), File(request.path))
        } catch (_: IllegalArgumentException) {
            return OpenLaunchResult.FAILED
        }
        OpenCache(File(context.cacheDir, OpenCache.DIR_NAME)).touch(File(request.path))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = request.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(request.displayName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return OpenLaunchGuard.tryLaunch { context.startActivity(Intent.createChooser(send, request.displayName)) }
    }
}
