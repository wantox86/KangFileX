package com.wantox86.kangfilex.util

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import com.wantox86.kangfilex.di.AppContainer
import com.wantox86.kangfilex.domain.stream.StreamHub
import com.wantox86.kangfilex.service.StreamKeepAliveService
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Video di server sebagai file descriptor yang bisa di-seek, tanpa unduh penuh. URI hanya berisi token acak dan
 * nama berkas; lihat [StreamHub]. Hanya baca, tidak exported.
 */
class SmbStreamProvider : ContentProvider() {

    override fun onCreate() = true

    private val hub: StreamHub? get() = AppContainer.instance?.streamHub

    private fun tokenOf(uri: Uri): String? = uri.pathSegments.firstOrNull()

    private fun entryFor(uri: Uri): StreamHub.Entry? = tokenOf(uri)?.let { hub?.entry(it) }

    override fun getType(uri: Uri): String? = entryFor(uri)?.mime

    override fun query(uri: Uri, projection: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? {
        val entry = entryFor(uri) ?: return null
        val columns = (projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(columns.toTypedArray()).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) entry.size else entry.name })
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("hanya baca")
        val context = requireNotNull(context)
        val stream = try {
            val streams = hub ?: throw IOException("aplikasi belum siap")
            streams.open(tokenOf(uri).orEmpty())
        } catch (e: IOException) {
            throw FileNotFoundException(e.message)
        }
        val thread = HandlerThread("smb-stream-fd").apply { start() }
        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = stream.size

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
                stream.read(offset, data, size)
            } catch (e: Exception) {
                Log.w(TAG, "read failed at $offset: ${e.javaClass.simpleName}")
                throw ErrnoException("onRead", OsConstants.EIO)
            }

            override fun onRelease() {
                stream.close()
                thread.quitSafely()
            }
        }
        return try {
            context.getSystemService(StorageManager::class.java)
                .openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
                // Player membuka ulang setelah service berhenti: coba hidupkan lagi (boleh ditolak sistem).
                .also { StreamKeepAliveService.start(context) }
        } catch (e: Exception) {
            stream.close()
            thread.quitSafely()
            throw FileNotFoundException("stream tidak bisa dibuat")
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0

    companion object {
        private const val TAG = "KfxStream"

        fun uriFor(packageName: String, token: String, name: String): String =
            Uri.Builder().scheme("content").authority("$packageName.stream")
                .appendPath(token).appendPath(name).build().toString()
    }
}
