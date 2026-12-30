package com.wantox86.kangfilex.util

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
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
import com.wantox86.kangfilex.domain.stream.ReadAheadReader
import com.wantox86.kangfilex.domain.stream.RemoteStreamSource
import com.wantox86.kangfilex.service.StreamKeepAliveService
import java.io.FileNotFoundException
import java.security.SecureRandom

/**
 * KF-45: video di server sebagai file descriptor yang bisa di-seek, tanpa unduh penuh. URI hanya berisi token
 * acak + nama berkas; server, path, dan kredensial tinggal di memori proses. Hanya baca.
 */
class SmbStreamProvider : ContentProvider() {

    private class Entry(val providerId: String, val path: String, val name: String, val size: Long, val mime: String)

    companion object {
        private const val TAG = "KfxStream"
        private const val MAX_ENTRIES = 8
        private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

        fun register(context: Context, providerId: String, path: String, name: String, size: Long, mime: String): Uri {
            val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val token = bytes.joinToString("") { "%02x".format(it) }
            synchronized(entries) {
                entries[token] = Entry(providerId, path, name, size, mime)
                while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
            }
            return Uri.Builder().scheme("content").authority("${context.packageName}.stream")
                .appendPath(token).appendPath(name).build()
        }

        private fun entryFor(uri: Uri): Entry? =
            uri.pathSegments.firstOrNull()?.let { synchronized(entries) { entries[it] } }
    }

    override fun onCreate() = true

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
        val entry = entryFor(uri) ?: throw FileNotFoundException("tautan stream sudah tidak berlaku")
        val source = AppContainer.instance?.providerRegistry?.findProvider(entry.providerId) as? RemoteStreamSource
            ?: throw FileNotFoundException("server tidak terhubung")
        val context = requireNotNull(context)
        val reader = ReadAheadReader(entry.size, { source.openStream(entry.path) })
        val thread = HandlerThread("smb-stream-fd").apply { start() }
        val opened = System.nanoTime()
        val callback = object : ProxyFileDescriptorCallback() {
            private var firstRead = true

            override fun onGetSize(): Long = entry.size

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int = try {
                reader.read(offset, data, 0, size).also {
                    if (firstRead) {
                        firstRead = false
                        Log.i(TAG, "first read after ${(System.nanoTime() - opened) / 1_000_000} ms")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "read failed at $offset: ${e.message}")
                throw ErrnoException("onRead", OsConstants.EIO)
            }

            override fun onRelease() {
                reader.close()
                Log.i(
                    TAG,
                    "released: reads=${reader.reads} served=${reader.bytesServed} fetched=${reader.bytesFetched} " +
                        "ms=${(System.nanoTime() - opened) / 1_000_000}"
                )
                StreamKeepAliveService.released()
                thread.quitSafely()
            }
        }
        return try {
            context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper)
            ).also {
                Log.i(TAG, "fd opened")
                StreamKeepAliveService.opened()
            }
        } catch (e: Exception) {
            reader.close()
            thread.quitSafely()
            throw FileNotFoundException("stream tidak bisa dibuat")
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
}
