package com.wantox86.kangfilex.domain.vfs

import java.io.IOException

enum class ConnectionErrorKind {
    TIMEOUT,
    UNREACHABLE,
    AUTH_FAILED,
    SHARE_NOT_FOUND,
    CONFIG_INVALID,
    TLS_ERROR,
    HOST_KEY_REJECTED,
    HOST_KEY_CHANGED,
    HOST_KEY_UNVERIFIED,
    UNKNOWN
}

/**
 * Kegagalan koneksi ke server dengan kategori yang jelas untuk UI (Test Connection / Connect).
 * Pesan HARUS aman ditampilkan ke user: tidak boleh memuat password/secret.
 */
class VfsConnectionException(
    val kind: ConnectionErrorKind,
    message: String = defaultMessage(kind),
    cause: Throwable? = null
) : IOException(message, cause) {

    companion object {
        fun defaultMessage(kind: ConnectionErrorKind): String = when (kind) {
            ConnectionErrorKind.TIMEOUT -> "Koneksi timeout, server tidak merespons"
            ConnectionErrorKind.UNREACHABLE -> "Server tidak terjangkau, cek host/IP, port, dan jaringan"
            ConnectionErrorKind.AUTH_FAILED -> "Autentikasi gagal, cek username dan password"
            ConnectionErrorKind.SHARE_NOT_FOUND -> "Share tidak ditemukan di server"
            ConnectionErrorKind.CONFIG_INVALID -> "Konfigurasi server tidak valid"
            ConnectionErrorKind.TLS_ERROR -> "Gagal membangun koneksi aman (TLS), cek sertifikat server"
            ConnectionErrorKind.HOST_KEY_REJECTED -> "Host key server ditolak, koneksi dibatalkan"
            ConnectionErrorKind.HOST_KEY_CHANGED ->
                "Host key server BERUBAH dan tidak dipercaya, koneksi dibatalkan (kemungkinan serangan MITM)"
            ConnectionErrorKind.HOST_KEY_UNVERIFIED ->
                "Host key server tidak dapat diverifikasi: buka aplikasi dan hubungkan server secara manual untuk mempercayai host ini"
            ConnectionErrorKind.UNKNOWN -> "Gagal terhubung ke server"
        }
    }
}
