package com.wantox86.kangfilex.domain.stream

import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.thumbnail.MediaKind
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRules
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Pilihan "selalu putar langsung" yang tersimpan. */
interface StreamPreference {
    val alwaysStream: StateFlow<Boolean>
    fun setAlwaysStream(value: Boolean)
}

/** Yang dibutuhkan alur buka-file untuk memutar video server tanpa unduh. */
interface StreamGateway : StreamPreference {
    fun canStream(file: VfsFile): Boolean

    /** Blocking: memastikan server dan berkas bisa dibaca, lalu mengembalikan URI. */
    @Throws(IOException::class)
    fun prepare(file: VfsFile, mime: String): String

    /** Cabut tautan yang tidak jadi dipakai. */
    fun discard(uri: String)
}

class HubStreamGateway(
    private val hub: StreamHub,
    private val registry: VfsProviderRegistry,
    preference: StreamPreference,
    private val uriFor: (token: String, name: String) -> String
) : StreamGateway, StreamPreference by preference {

    private val issued = ConcurrentHashMap<String, String>()

    override fun canStream(file: VfsFile): Boolean =
        !file.isDirectory && file.size > 0L &&
            ThumbnailRules.mediaKind(file.name) == MediaKind.VIDEO &&
            registry.findProvider(file.providerId) is RemoteStreamSource

    override fun prepare(file: VfsFile, mime: String): String {
        val source = registry.findProvider(file.providerId) as? RemoteStreamSource
            ?: throw IOException("Server tidak terhubung")
        // Koneksinya dipertahankan sebentar oleh sumber, jadi player tidak login dua kali.
        source.openStream(file.path).close()
        val token = hub.register(source, file.path, file.name, file.size, mime)
        return uriFor(token, file.name).also { issued[it] = token }
    }

    override fun discard(uri: String) {
        issued.remove(uri)?.let(hub::revoke)
    }
}
