package com.wantox86.kangfilex.data.ssh

import kotlinx.coroutines.flow.Flow

/** Host SSH yang sudah dipercaya pengguna. [host] disimpan lowercase. */
data class KnownHost(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprintSha256: String,
    val trustedAt: Long
)

/**
 * Penyimpanan known hosts. Method non-Flow bersifat BLOCKING (dipanggil dari thread I/O JSch),
 * jangan panggil dari main thread.
 */
interface KnownHostStore {
    fun findByHostPort(host: String, port: Int): List<KnownHost>

    /** Hapus semua entri (host, port) lalu simpan [entry] (atomik) — dipakai untuk trust baru & Replace Trusted Key. */
    fun replaceAll(entry: KnownHost)

    fun remove(host: String, port: Int, keyType: String)

    fun observeAll(): Flow<List<KnownHost>>
}
