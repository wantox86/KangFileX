package com.wantox86.kangfilex.data.sftp

import com.wantox86.kangfilex.data.ssh.FakeKnownHostStore
import com.wantox86.kangfilex.data.ssh.HostKeyFingerprint
import com.wantox86.kangfilex.data.ssh.KnownHost
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.domain.vfs.HostKeyConfirmer
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tes integrasi MANUAL terhadap server SFTP sungguhan (mis. container Docker sementara). TIDAK jalan di CI:
 * dilewati (assume) kecuali env berikut terisi. Tidak ada credential di repo; semua dari env.
 *
 *  KF_SFTP_IT_HOST, KF_SFTP_IT_PORT, KF_SFTP_IT_USER, KF_SFTP_IT_PASSWORD   (wajib)
 *  KF_SFTP_IT_FP        fingerprint host key server saat ini (`SHA256:...`) (opsional, diverifikasi bila ada)
 *  KF_SFTP_IT_ROOT      folder kerja yang boleh ditulis (default `/config`)
 *  KF_SFTP_IT_KEY_FILE / KF_SFTP_IT_KEY_PASS   private key uji (opsional)
 *  KF_SFTP_IT_OLD_FP    fingerprint host key LAMA (untuk uji mismatch nyata setelah server ganti key) (opsional)
 */
class SftpIntegrationManualTest {

    private val env = System.getenv()
    private val host = env["KF_SFTP_IT_HOST"]
    private val port = env["KF_SFTP_IT_PORT"]?.toIntOrNull() ?: 22
    private val user = env["KF_SFTP_IT_USER"]
    private val password = env["KF_SFTP_IT_PASSWORD"]
    private val root = env["KF_SFTP_IT_ROOT"] ?: "/config"

    private fun requireServer() =
        assumeTrue("KF_SFTP_IT_* tidak diset: tes integrasi manual dilewati", host != null && user != null && password != null)

    private class ScriptedConfirmer(private val decision: HostKeyDecision) : HostKeyConfirmer {
        val prompts = CopyOnWriteArrayList<HostKeyPrompt>()
        override suspend fun confirm(prompt: HostKeyPrompt): HostKeyDecision {
            prompts.add(prompt)
            return decision
        }
    }

    private fun config(auth: AuthType = AuthType.PASSWORD, pw: String? = null) = ServerConfig(
        id = "it-" + System.nanoTime(),
        label = "it",
        protocol = ProtocolType.SFTP,
        host = host!!,
        port = port,
        rootPath = root,
        username = user,
        authType = auth
    )

    private fun provider(
        store: FakeKnownHostStore,
        confirmer: HostKeyConfirmer,
        auth: AuthType = AuthType.PASSWORD,
        secret: String? = password
    ) = SftpVfsProvider(
        config(auth), secret, JschSftpConnector(store, confirmer, connectTimeoutMillis = 8_000, socketTimeoutMillis = 15_000)
    )

    private fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun firstConnectTrustThenSilentReconnect() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val confirmer = ScriptedConfirmer(HostKeyDecision.TRUST)
        val p = provider(store, confirmer)

        assertTrue(p.connect().exceptionOrNull()?.toString(), p.connect().isSuccess)
        assertEquals(1, confirmer.prompts.size)
        val prompt = confirmer.prompts.single()
        assertFalse(prompt.isChanged)
        assertTrue(prompt.fingerprint.startsWith("SHA256:"))
        env["KF_SFTP_IT_FP"]?.let { assertEquals(it, prompt.fingerprint) }
        assertEquals(1, store.rows.size)
        p.disconnect()

        val again = ScriptedConfirmer(HostKeyDecision.REJECT)
        val p2 = provider(store, again)
        assertTrue(p2.connect().isSuccess)
        assertEquals("host yang sudah dipercaya tidak boleh bertanya lagi", 0, again.prompts.size)
        p2.disconnect()
    }

    @Test
    fun firstConnectRejectedLeavesNothingTrusted() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val p = provider(store, ScriptedConfirmer(HostKeyDecision.REJECT))

        val e = p.connect().exceptionOrNull() as VfsConnectionException

        assertEquals(ConnectionErrorKind.HOST_KEY_REJECTED, e.kind)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun noUiFailsClosed() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val p = provider(store, HostKeyConfirmer { HostKeyDecision.UNAVAILABLE })

        val e = p.connect().exceptionOrNull() as VfsConnectionException

        assertEquals(ConnectionErrorKind.HOST_KEY_UNVERIFIED, e.kind)
        assertTrue(store.rows.isEmpty())
    }

    @Test
    fun mismatchRejectThenExplicitReplace() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val oldFp = env["KF_SFTP_IT_OLD_FP"] ?: "SHA256:" + "A".repeat(43)
        for (type in listOf("ssh-ed25519", "ecdsa-sha2-nistp256", "ssh-rsa")) {
            store.replaceAll(KnownHost(host!!.lowercase(), port, type, oldFp, 1L))
            val reject = ScriptedConfirmer(HostKeyDecision.REJECT)

            val e = provider(store, reject).connect().exceptionOrNull() as VfsConnectionException

            assertEquals(ConnectionErrorKind.HOST_KEY_CHANGED, e.kind)
            val p = reject.prompts.single()
            assertTrue(p.isChanged)
            assertEquals(oldFp, p.previousFingerprint)
            assertTrue(p.fingerprint != oldFp)
            assertEquals("key lama harus tetap terpercaya setelah ditolak", oldFp, store.rows.single().fingerprintSha256)

            val replace = ScriptedConfirmer(HostKeyDecision.TRUST)
            val ok = provider(store, replace)
            assertTrue(ok.connect().exceptionOrNull()?.toString(), ok.connect().isSuccess)
            assertEquals(p.fingerprint, store.rows.single().fingerprintSha256)
            ok.disconnect()
            store.rows.clear()
        }
    }

    @Test
    fun wrongPasswordIsAuthFailedAndDoesNotLeakSecret() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val bad = "salah-" + System.nanoTime()
        val p = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST), secret = bad)

        val e = p.connect().exceptionOrNull() as VfsConnectionException

        assertEquals(ConnectionErrorKind.AUTH_FAILED, e.kind)
        assertFalse(e.toString().contains(bad))
        assertFalse(generateSequence<Throwable>(e) { it.cause }.any { it.message.orEmpty().contains(bad) && it !is com.jcraft.jsch.JSchException })
    }

    @Test
    fun listUploadDownloadMd5AndFileOps() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val p = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST))
        assertTrue(p.connect().exceptionOrNull()?.toString(), p.connect().isSuccess)
        val dir = "$root/kfit-${System.nanoTime()}"
        assertTrue(p.createDirectory(dir).isSuccess)
        try {
            val names = listOf("biasa.bin", "ada spasi.bin", "unicode ☀ 日本 ü.bin", "glob[1]*?.bin", "back\\slash.bin", "-dash.bin", "'kutip\".bin")
            val rnd = Random(42)
            for (n in names) {
                val data = ByteArray(300_000 + n.length) .also { rnd.nextBytes(it) }
                p.openOutputStream("$dir/$n", overwrite = true).use { it.write(data) }
                val back = p.openInputStream("$dir/$n").use { it.readBytes() }
                assertEquals("md5 $n", md5(data), md5(back))
            }
            val listed = p.listFiles(dir).getOrThrow().map { it.name }.toSet()
            assertEquals(names.toSet(), listed)
            assertTrue(p.exists("$dir/${names[2]}"))
            assertTrue(p.exists("$dir/glob[1]*?.bin"))
            assertFalse(p.exists("$dir/glob1x.bin"))

            // besar > beberapa MB, streaming
            val big = ByteArray(8 * 1024 * 1024).also { rnd.nextBytes(it) }
            p.openOutputStream("$dir/besar.bin", true).use { out ->
                var off = 0
                while (off < big.size) { val n = minOf(65536, big.size - off); out.write(big, off, n); off += n }
            }
            assertEquals(big.size.toLong(), p.listFiles(dir).getOrThrow().first { it.name == "besar.bin" }.size)
            val digest = MessageDigest.getInstance("MD5")
            p.openInputStream("$dir/besar.bin").use { ins ->
                val buf = ByteArray(65536)
                while (true) { val n = ins.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
            }
            assertEquals(md5(big), digest.digest().joinToString("") { "%02x".format(it) })

            // overwrite=false pada file yang ada
            val ex = runCatching { p.openOutputStream("$dir/besar.bin", overwrite = false) }.exceptionOrNull()
            assertTrue(ex.toString(), ex is java.nio.file.FileAlreadyExistsException)

            // rename + mkdir nested + delete recursive
            assertTrue(p.rename("$dir/biasa.bin", "$dir/ganti nama ☀.bin").isSuccess)
            assertTrue(p.createDirectory("$dir/sub").isSuccess)
            assertTrue(p.createDirectory("$dir/sub").exceptionOrNull() is java.nio.file.FileAlreadyExistsException)
            p.openOutputStream("$dir/sub/x", true).use { it.write(1) }
            assertTrue(p.delete("$dir/sub", recursive = false).isFailure)
            assertTrue(p.delete("$dir/sub", recursive = true).isSuccess)
            assertFalse(p.exists("$dir/sub"))
            assertTrue(p.delete("$dir/ghoib", false).isFailure)
        } finally {
            p.delete(dir, recursive = true)
            p.disconnect()
        }
    }

    @Test
    fun globAndBackslashNamedDirectoriesMkdirRenameListDelete() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val p = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST))
        assertTrue(p.connect().exceptionOrNull()?.toString(), p.connect().isSuccess)
        val dir = "$root/kfit-glob-${System.nanoTime()}"
        assertTrue(p.createDirectory(dir).isSuccess)
        try {
            val names = listOf("glob[1]*?", "back\\slash", "x*y", "a[1]", "q?", "[..]", "*")
            for (n in names) {
                val d = "$dir/$n"
                val mk = p.createDirectory(d)
                assertTrue("mkdir $n: ${mk.exceptionOrNull()}", mk.isSuccess)
                assertTrue("exists $n", p.exists(d))
                // mkdir kedua harus dikenali sebagai sudah ada (stat meng-unquote, mkdir tidak boleh menyimpang)
                assertTrue(p.createDirectory(d).exceptionOrNull() is java.nio.file.FileAlreadyExistsException)
                p.openOutputStream("$d/f.txt", true).use { it.write(7) }
                assertEquals("list isi $n", listOf("f.txt"), p.listFiles(d).getOrThrow().map { it.name })
            }
            // Tidak ada folder 'literal backslash' hasil mkdir salah-quote: nama persis sama dengan yang dibuat.
            assertEquals(names.toSet(), p.listFiles(dir).getOrThrow().map { it.name }.toSet())

            for (n in names) {
                val renamed = "$n-ren"
                val rr = p.rename("$dir/$n", "$dir/$renamed")
                assertTrue("rename $n: ${rr.exceptionOrNull()}", rr.isSuccess)
                assertFalse(p.exists("$dir/$n"))
                assertTrue(p.exists("$dir/$renamed"))
            }
            assertEquals(names.map { "$it-ren" }.toSet(), p.listFiles(dir).getOrThrow().map { it.name }.toSet())
            // rename file ke nama bergaya glob
            p.openOutputStream("$dir/plain.bin", true).use { it.write(1) }
            assertTrue(p.rename("$dir/plain.bin", "$dir/g[2]*?.bin").isSuccess)
            assertTrue(p.exists("$dir/g[2]*?.bin"))
            for (n in names) assertTrue("delete $n", p.delete("$dir/$n-ren", recursive = true).isSuccess)
            assertTrue(p.delete("$dir/g[2]*?.bin", false).isSuccess)
            assertTrue(p.listFiles(dir).getOrThrow().isEmpty())
        } finally {
            p.delete(dir, recursive = true)
            p.disconnect()
        }
    }

    @Test
    fun serverEntriesWithControlCharsAreHiddenFromListing() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val p = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST))
        assertTrue(p.connect().isSuccess)
        val dir = "$root/kfit-ctl-${System.nanoTime()}"
        assertTrue(p.createDirectory(dir).isSuccess)
        try {
            p.openOutputStream("$dir/aman.txt", true).use { it.write(1) }
            p.openOutputStream("$dir/nl\nbaris.txt", true).use { it.write(1) }
            p.openOutputStream("$dir/bel\u0007.txt", true).use { it.write(1) }
            assertEquals(listOf("aman.txt"), p.listFiles(dir).getOrThrow().map { it.name })
        } finally {
            p.disconnect()
            // bersihkan lewat konektor baru tanpa filter tidak mungkin; hapus recursive aman karena entri tersaring
            // dilewati -> sisanya dibersihkan oleh penghapusan kontainer sementara.
        }
    }

    @Test
    fun cancelledUploadLeavesNoPartialAfterCallerCleanup() = runBlocking {
        requireServer()
        val store = FakeKnownHostStore()
        val p = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST))
        assertTrue(p.connect().isSuccess)
        val path = "$root/kfit-cancel-${System.nanoTime()}.bin"
        val out = p.openOutputStream(path, true)
        out.write(ByteArray(1_000_000))
        // Perilaku TransferEngine saat batal: tutup stream, lalu hapus tujuan di blok NonCancellable.
        runCatching { out.close() }
        assertTrue(p.delete(path, false).isSuccess)
        assertFalse(p.exists(path))
        p.disconnect()
    }

    @Test
    fun reconnectsAfterServerDropsSession() = runBlocking {
        requireServer()
        val container = env["KF_SFTP_IT_CONTAINER"]
        assumeTrue("KF_SFTP_IT_CONTAINER tidak diset", container != null)
        val store = FakeKnownHostStore()
        val p = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST))
        assertTrue(p.connect().isSuccess)
        assertTrue(p.listFiles(root).isSuccess)

        val proc = ProcessBuilder("docker", "restart", container!!).redirectErrorStream(true).start()
        proc.inputStream.readBytes(); proc.waitFor()
        Thread.sleep(8_000)

        val r = p.listFiles(root)
        assertTrue("harus reconnect otomatis setelah server restart: ${r.exceptionOrNull()}", r.isSuccess)
        p.disconnect()
    }

    @Test
    fun privateKeyAuthWithAndWithoutPassphrase() = runBlocking {
        requireServer()
        val keyFile = env["KF_SFTP_IT_KEY_FILE"]
        assumeTrue("KF_SFTP_IT_KEY_FILE tidak diset", keyFile != null)
        val pass = env["KF_SFTP_IT_KEY_PASS"]
        val bytes = File(keyFile!!).readBytes()
        val store = FakeKnownHostStore()

        val ok = provider(
            store, ScriptedConfirmer(HostKeyDecision.TRUST), AuthType.PRIVATE_KEY,
            SftpSecret.encodeKey(bytes, pass)
        )
        assertTrue(ok.connect().exceptionOrNull()?.toString(), ok.connect().isSuccess)
        assertTrue(ok.listFiles(root).isSuccess)
        ok.disconnect()

        if (pass != null) {
            val none = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST), AuthType.PRIVATE_KEY, SftpSecret.encodeKey(bytes, null))
            val e1 = none.connect().exceptionOrNull() as VfsConnectionException
            assertEquals(SftpErrors.PASSPHRASE_REQUIRED_MESSAGE, e1.message)
            val wrong = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST), AuthType.PRIVATE_KEY, SftpSecret.encodeKey(bytes, "salah"))
            val e2 = wrong.connect().exceptionOrNull() as VfsConnectionException
            assertEquals(SftpErrors.PASSPHRASE_WRONG_MESSAGE, e2.message)
        }
        // key yang tidak terdaftar di server -> auth gagal
        val other = com.jcraft.jsch.KeyPair.genKeyPair(com.jcraft.jsch.JSch(), com.jcraft.jsch.KeyPair.RSA, 2048)
        val bos = java.io.ByteArrayOutputStream(); other.writePrivateKey(bos)
        val stranger = provider(store, ScriptedConfirmer(HostKeyDecision.TRUST), AuthType.PRIVATE_KEY, SftpSecret.encodeKey(bos.toByteArray(), null))
        assertEquals(ConnectionErrorKind.AUTH_FAILED, (stranger.connect().exceptionOrNull() as VfsConnectionException).kind)
        assertNotNull(HostKeyFingerprint.ALLOWED_KEY_TYPES)
        assertNull(null)
    }
}
