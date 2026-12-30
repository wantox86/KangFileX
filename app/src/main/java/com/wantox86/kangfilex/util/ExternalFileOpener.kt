package com.wantox86.kangfilex.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import com.wantox86.kangfilex.domain.open.OpenCache
import com.wantox86.kangfilex.domain.open.OpenLaunchGuard
import com.wantox86.kangfilex.domain.open.OpenLaunchResult
import com.wantox86.kangfilex.domain.open.OpenRequest
import com.wantox86.kangfilex.service.StreamKeepAliveService
import java.io.File

/** Lapisan tipis Android untuk membuka/membagikan file lewat FileProvider (tidak pernah file://). */
object ExternalFileOpener {

    fun mimeFromExtension(extension: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)

    private fun authority(context: Context) = "${context.packageName}.fileprovider"

    fun open(context: Context, request: OpenRequest): OpenLaunchResult {
        request.stream?.let { return openStream(context, request, Uri.parse(it.uri)) }
        val uri = try {
            FileProvider.getUriForFile(context, authority(context), File(request.path))
        } catch (_: IllegalArgumentException) {
            return OpenLaunchResult.FAILED
        }
        OpenCache(File(context.cacheDir, OpenCache.DIR_NAME)).touch(File(request.path))
        return view(context, request, uri)
    }

    private fun openStream(context: Context, request: OpenRequest, uri: Uri): OpenLaunchResult {
        // Dimulai selagi app masih di depan: FGS tidak boleh dimulai dari background.
        StreamKeepAliveService.start(context)
        return view(context, request, uri)
    }

    /** Izin baca hanya diberikan ke aplikasi yang menerima intent ini. */
    private fun view(context: Context, request: OpenRequest, uri: Uri): OpenLaunchResult {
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
