package com.wantox86.kangfilex.data.sftp

import java.util.Base64

/**
 * Secret SFTP yang disimpan di `CredentialVault` sebagai satu String terenkripsi:
 *  - Password auth: password apa adanya.
 *  - Private key auth: `KFXKEY1\n<base64 isi key>\n<base64 passphrase>` (isi key DIBACA langsung dari file
 *    yang dipilih, bukan URI SAF).
 *
 * Tidak pernah dicatat ke log; [toString] disamarkan.
 */
object SftpSecret {

    private const val KEY_PREFIX = "KFXKEY1"

    /** Batas ukuran file private key (byte). */
    const val MAX_KEY_BYTES = 64 * 1024

    class KeyMaterial(val privateKey: ByteArray, val passphrase: ByteArray?) {
        override fun toString(): String = "KeyMaterial(***)"
    }

    sealed interface KeyCheck {
        data object Ok : KeyCheck
        data class Invalid(val message: String) : KeyCheck
    }

    fun encodeKey(privateKeyText: ByteArray, passphrase: String?): String {
        val enc = Base64.getEncoder()
        val pass = passphrase?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        return try {
            KEY_PREFIX + "\n" + enc.encodeToString(privateKeyText) + "\n" + enc.encodeToString(pass)
        } finally {
            pass.fill(0)
        }
    }

    fun isKeySecret(secret: String?): Boolean = secret != null && secret.startsWith("$KEY_PREFIX\n")

    /** Mengurai secret mode private key; `null` bila format tidak dikenali. Pemanggil sebaiknya me-nol-kan array hasil. */
    fun decodeKey(secret: String?): KeyMaterial? {
        if (!isKeySecret(secret)) return null
        val parts = secret!!.split('\n')
        if (parts.size != 3) return null
        return try {
            val dec = Base64.getDecoder()
            val key = dec.decode(parts[1])
            val pass = dec.decode(parts[2])
            KeyMaterial(key, pass.takeIf { it.isNotEmpty() })
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Validasi dangkal isi file yang dipilih sebagai private key teks (PEM/OpenSSH). Bukan validasi kripto
     * (itu dilakukan JSch saat load); tujuannya memberi pesan jelas untuk file yang jelas salah.
     */
    fun checkKeyFile(bytes: ByteArray, truncated: Boolean): KeyCheck {
        if (truncated || bytes.size > MAX_KEY_BYTES) {
            return KeyCheck.Invalid("File terlalu besar untuk private key (maks ${MAX_KEY_BYTES / 1024} KB)")
        }
        if (bytes.isEmpty()) return KeyCheck.Invalid("File kosong")
        val head = String(bytes, 0, minOf(bytes.size, 64), Charsets.ISO_8859_1)
        if (head.startsWith("PuTTY-User-Key-File")) {
            return KeyCheck.Invalid("Format PuTTY (.ppk) belum didukung; ekspor ke OpenSSH/PEM")
        }
        if (!head.trimStart().startsWith("-----BEGIN ")) {
            return KeyCheck.Invalid("Bukan private key berformat PEM/OpenSSH")
        }
        val text = String(bytes, Charsets.ISO_8859_1)
        if (text.contains("-----BEGIN PUBLIC KEY-----") || text.contains("-----BEGIN SSH2 PUBLIC KEY-----")) {
            return KeyCheck.Invalid("Ini public key, pilih file private key")
        }
        return KeyCheck.Ok
    }
}
