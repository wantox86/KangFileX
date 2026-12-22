package com.wantox86.kangfilex.data

import com.wantox86.kangfilex.data.ftp.FtpConnection
import com.wantox86.kangfilex.data.ftp.FtpConnector
import com.wantox86.kangfilex.data.ftp.FtpEntry
import com.wantox86.kangfilex.data.ftp.FtpVfsProvider
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.smb.SmbEntry
import com.wantox86.kangfilex.data.smb.SmbSessionConnector
import com.wantox86.kangfilex.data.smb.SmbShareSession
import com.wantox86.kangfilex.data.smb.SmbVfsProvider
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.ConflictAction
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.TransferEngine
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class CrossProtocolStreamingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val unicodeName = "Foto Liburan é 日本.txt"

    private fun smbConfig(id: String = "srv-smb-1"): ServerConfig = ServerConfig(
        id = id,
        label = "SMB Uji",
        protocol = ProtocolType.SMB,
        host = "192.168.1.50",
        port = 445,
        rootPath = "/",
        username = "tester",
        authType = AuthType.PASSWORD,
        shareName = "ShareUji"
    )

    private fun ftpConfig(id: String = "srv-ftp-1"): ServerConfig = ServerConfig(
        id = id,
        label = "FTP Uji",
        protocol = ProtocolType.FTPES,
        host = "192.168.1.60",
        port = 21,
        rootPath = "/",
        username = "tester",
        authType = AuthType.PASSWORD,
        passiveMode = true
    )

    private fun toLocalVfsFile(file: File): VfsFile = VfsFile(
        name = file.name,
        path = file.absolutePath,
        isDirectory = file.isDirectory,
        size = if (file.isDirectory) 0L else file.length(),
        lastModified = file.lastModified(),
        providerId = LocalVfsProvider.DEFAULT_PROVIDER_ID
    )

    @Test
    fun localToSmbAndSmbToLocalCopyFilesNestedFoldersAndUnicode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val local = LocalVfsProvider(ioDispatcher = dispatcher)
        val smbState = FakeSmbShareState()
        val smbConnector = FakeSmbConnector(smbState)
        val smb = SmbVfsProvider(
            config = smbConfig(),
            secret = "pw-uji",
            connector = smbConnector,
            ioDispatcher = dispatcher
        )

        val localSrc = tempFolder.newFolder("local_to_smb_src")
        val unicodeBytes = "Halo dari lokal ke SMB 日本".toByteArray(Charsets.UTF_8)
        val unicodeFile = File(localSrc, unicodeName).apply { writeBytes(unicodeBytes) }

        val nestedDir = File(localSrc, "proyek").apply { mkdirs() }
        val innerBytes = Random(101).nextBytes(12 * 1024)
        File(nestedDir, "sub/dalam").mkdirs()
        File(nestedDir, "sub/dalam/data.bin").writeBytes(innerBytes)
        File(nestedDir, "kosong").mkdirs()

        // 1. Local -> SMB
        val localToSmb = TransferEngine(
            sourceProvider = local,
            destProvider = smb,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )
        val uploadResult = localToSmb.execute(
            request = TransferRequest(
                jobId = "job-local-smb",
                operation = TransferOperation.COPY,
                sources = listOf(toLocalVfsFile(unicodeFile), toLocalVfsFile(nestedDir)),
                destDirPath = "/upload",
                destProviderId = smb.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(2, uploadResult.filesTransferred)
        assertEquals(unicodeBytes.size.toLong() + innerBytes.size.toLong(), uploadResult.bytesTransferred)
        assertTrue(uploadResult.errors.isEmpty())
        assertArrayEquals(unicodeBytes, smbState.files["upload/$unicodeName"])
        assertArrayEquals(innerBytes, smbState.files["upload/proyek/sub/dalam/data.bin"])
        assertTrue("upload/proyek/kosong" in smbState.directories)
        assertEquals(0, smbState.openHandleCount.get())

        // 2. SMB -> Local
        val localDst = tempFolder.newFolder("smb_to_local_dst")
        val smbEntries = smb.listFiles("/upload").getOrThrow()
        val smbToLocal = TransferEngine(
            sourceProvider = smb,
            destProvider = local,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )
        val downloadResult = smbToLocal.execute(
            request = TransferRequest(
                jobId = "job-smb-local",
                operation = TransferOperation.COPY,
                sources = smbEntries,
                destDirPath = localDst.absolutePath,
                destProviderId = local.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(2, downloadResult.filesTransferred)
        assertEquals(unicodeBytes.size.toLong() + innerBytes.size.toLong(), downloadResult.bytesTransferred)
        assertTrue(downloadResult.errors.isEmpty())
        assertArrayEquals(unicodeBytes, File(localDst, unicodeName).readBytes())
        assertArrayEquals(innerBytes, File(localDst, "proyek/sub/dalam/data.bin").readBytes())
        assertTrue(File(localDst, "proyek/kosong").isDirectory)
        assertEquals(0, smbState.openHandleCount.get())

        smb.disconnect()
    }

    @Test
    fun localToFtpAndFtpToLocalCopyFilesNestedFoldersAndUnicode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val local = LocalVfsProvider(ioDispatcher = dispatcher)
        val ftpState = FakeFtpServerState()
        val ftpConnector = FakeFtpConnector(ftpState)
        val ftp = FtpVfsProvider(
            config = ftpConfig(),
            secret = "pw-uji",
            connector = ftpConnector,
            ioDispatcher = dispatcher
        )

        val localSrc = tempFolder.newFolder("local_to_ftp_src")
        val unicodeBytes = "Halo dari lokal ke FTP é 日本".toByteArray(Charsets.UTF_8)
        val unicodeFile = File(localSrc, unicodeName).apply { writeBytes(unicodeBytes) }

        val nestedDir = File(localSrc, "berkas").apply { mkdirs() }
        val innerBytes = Random(202).nextBytes(10 * 1024)
        File(nestedDir, "lvl1/lvl2").mkdirs()
        File(nestedDir, "lvl1/lvl2/payload.bin").writeBytes(innerBytes)
        File(nestedDir, "empty_sub").mkdirs()

        // 1. Local -> FTP
        val localToFtp = TransferEngine(
            sourceProvider = local,
            destProvider = ftp,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )
        val uploadResult = localToFtp.execute(
            request = TransferRequest(
                jobId = "job-local-ftp",
                operation = TransferOperation.COPY,
                sources = listOf(toLocalVfsFile(unicodeFile), toLocalVfsFile(nestedDir)),
                destDirPath = "/pub",
                destProviderId = ftp.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(2, uploadResult.filesTransferred)
        assertEquals(unicodeBytes.size.toLong() + innerBytes.size.toLong(), uploadResult.bytesTransferred)
        assertTrue(uploadResult.errors.isEmpty())
        assertArrayEquals(unicodeBytes, ftpState.files["/pub/$unicodeName"])
        assertArrayEquals(innerBytes, ftpState.files["/pub/berkas/lvl1/lvl2/payload.bin"])
        assertTrue("/pub/berkas/empty_sub" in ftpState.directories)
        assertEquals(0, ftpState.activeDataConnections.get())
        assertEquals(ftpState.streamsOpenedCount.get(), ftpState.completePendingCount.get())

        // 2. FTP -> Local
        val localDst = tempFolder.newFolder("ftp_to_local_dst")
        val ftpEntries = ftp.listFiles("/pub").getOrThrow()
        val ftpToLocal = TransferEngine(
            sourceProvider = ftp,
            destProvider = local,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )
        val downloadResult = ftpToLocal.execute(
            request = TransferRequest(
                jobId = "job-ftp-local",
                operation = TransferOperation.COPY,
                sources = ftpEntries,
                destDirPath = localDst.absolutePath,
                destProviderId = local.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(2, downloadResult.filesTransferred)
        assertEquals(unicodeBytes.size.toLong() + innerBytes.size.toLong(), downloadResult.bytesTransferred)
        assertTrue(downloadResult.errors.isEmpty())
        assertArrayEquals(unicodeBytes, File(localDst, unicodeName).readBytes())
        assertArrayEquals(innerBytes, File(localDst, "berkas/lvl1/lvl2/payload.bin").readBytes())
        assertTrue(File(localDst, "berkas/empty_sub").isDirectory)
        assertEquals(0, ftpState.activeDataConnections.get())
        assertEquals(ftpState.streamsOpenedCount.get(), ftpState.completePendingCount.get())

        ftp.disconnect()
        assertEquals(0, ftpState.activeConnections.get())
    }

    @Test
    fun smbToFtpAndFtpToSmbCopyFilesNestedFoldersAndUnicode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val smbState = FakeSmbShareState()
        val smb = SmbVfsProvider(
            config = smbConfig(),
            secret = "pw-uji",
            connector = FakeSmbConnector(smbState),
            ioDispatcher = dispatcher
        )
        val ftpState = FakeFtpServerState()
        val ftp = FtpVfsProvider(
            config = ftpConfig(),
            secret = "pw-uji",
            connector = FakeFtpConnector(ftpState),
            ioDispatcher = dispatcher
        )

        val unicodeBytes = "Konten SMB <-> FTP é 日本".toByteArray(Charsets.UTF_8)
        val nestedBytes = Random(303).nextBytes(16 * 1024)
        smbState.putFile("asal/$unicodeName", unicodeBytes)
        smbState.putFile("asal/folder/dalam/item.bin", nestedBytes)
        smbState.putDir("asal/folder/kosong")

        // 1. SMB -> FTP
        val smbSources = smb.listFiles("/asal").getOrThrow()
        val smbToFtp = TransferEngine(
            sourceProvider = smb,
            destProvider = ftp,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )
        val toFtpResult = smbToFtp.execute(
            request = TransferRequest(
                jobId = "job-smb-ftp",
                operation = TransferOperation.COPY,
                sources = smbSources,
                destDirPath = "/dari_smb",
                destProviderId = ftp.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(2, toFtpResult.filesTransferred)
        assertEquals(unicodeBytes.size.toLong() + nestedBytes.size.toLong(), toFtpResult.bytesTransferred)
        assertTrue(toFtpResult.errors.isEmpty())
        assertArrayEquals(unicodeBytes, ftpState.files["/dari_smb/$unicodeName"])
        assertArrayEquals(nestedBytes, ftpState.files["/dari_smb/folder/dalam/item.bin"])
        assertTrue("/dari_smb/folder/kosong" in ftpState.directories)
        assertEquals(0, smbState.openHandleCount.get())
        assertEquals(0, ftpState.activeDataConnections.get())
        assertEquals(ftpState.streamsOpenedCount.get(), ftpState.completePendingCount.get())

        // 2. FTP -> SMB
        val ftpSources = ftp.listFiles("/dari_smb").getOrThrow()
        val ftpToSmb = TransferEngine(
            sourceProvider = ftp,
            destProvider = smb,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )
        val toSmbResult = ftpToSmb.execute(
            request = TransferRequest(
                jobId = "job-ftp-smb",
                operation = TransferOperation.COPY,
                sources = ftpSources,
                destDirPath = "/balik_smb",
                destProviderId = smb.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(2, toSmbResult.filesTransferred)
        assertEquals(unicodeBytes.size.toLong() + nestedBytes.size.toLong(), toSmbResult.bytesTransferred)
        assertTrue(toSmbResult.errors.isEmpty())
        assertArrayEquals(unicodeBytes, smbState.files["balik_smb/$unicodeName"])
        assertArrayEquals(nestedBytes, smbState.files["balik_smb/folder/dalam/item.bin"])
        assertTrue("balik_smb/folder/kosong" in smbState.directories)
        assertEquals(0, smbState.openHandleCount.get())
        assertEquals(0, ftpState.activeDataConnections.get())
        assertEquals(ftpState.streamsOpenedCount.get(), ftpState.completePendingCount.get())

        smb.disconnect()
        ftp.disconnect()
        assertEquals(0, ftpState.activeConnections.get())
    }

    @Test
    fun crossProtocolMoveDeletesSourceAndClosesAllHandles() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val local = LocalVfsProvider(ioDispatcher = dispatcher)
        val smbState = FakeSmbShareState()
        val smb = SmbVfsProvider(
            config = smbConfig(),
            secret = "pw-uji",
            connector = FakeSmbConnector(smbState),
            ioDispatcher = dispatcher
        )
        val ftpState = FakeFtpServerState()
        val ftp = FtpVfsProvider(
            config = ftpConfig(),
            secret = "pw-uji",
            connector = FakeFtpConnector(ftpState),
            ioDispatcher = dispatcher
        )

        val payload = Random(404).nextBytes(9000)
        val localSrcDir = tempFolder.newFolder("move_src")
        val localFile = File(localSrcDir, "pindah.bin").apply { writeBytes(payload) }

        // Local -> SMB (MOVE)
        val res1 = TransferEngine(local, smb, bufferSize = 4096, ioDispatcher = dispatcher).execute(
            request = TransferRequest(
                jobId = "job-move-local-smb",
                operation = TransferOperation.MOVE,
                sources = listOf(toLocalVfsFile(localFile)),
                destDirPath = "/stage",
                destProviderId = smb.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )
        assertEquals(1, res1.filesTransferred)
        assertTrue(res1.errors.isEmpty())
        assertFalse(localFile.exists())
        assertArrayEquals(payload, smbState.files["stage/pindah.bin"])
        assertEquals(0, smbState.openHandleCount.get())

        // SMB -> FTP (MOVE)
        val smbFile = smb.listFiles("/stage").getOrThrow().single()
        val res2 = TransferEngine(smb, ftp, bufferSize = 4096, ioDispatcher = dispatcher).execute(
            request = TransferRequest(
                jobId = "job-move-smb-ftp",
                operation = TransferOperation.MOVE,
                sources = listOf(smbFile),
                destDirPath = "/ftp_stage",
                destProviderId = ftp.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )
        assertEquals(1, res2.filesTransferred)
        assertTrue(res2.errors.isEmpty())
        assertFalse(smb.exists("/stage/pindah.bin"))
        assertArrayEquals(payload, ftpState.files["/ftp_stage/pindah.bin"])
        assertEquals(0, smbState.openHandleCount.get())
        assertEquals(0, ftpState.activeDataConnections.get())
        assertEquals(ftpState.streamsOpenedCount.get(), ftpState.completePendingCount.get())

        // FTP -> Local (MOVE)
        val localDstDir = tempFolder.newFolder("move_dst")
        val ftpFile = ftp.listFiles("/ftp_stage").getOrThrow().single()
        val res3 = TransferEngine(ftp, local, bufferSize = 4096, ioDispatcher = dispatcher).execute(
            request = TransferRequest(
                jobId = "job-move-ftp-local",
                operation = TransferOperation.MOVE,
                sources = listOf(ftpFile),
                destDirPath = localDstDir.absolutePath,
                destProviderId = local.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )
        assertEquals(1, res3.filesTransferred)
        assertTrue(res3.errors.isEmpty())
        assertFalse(ftp.exists("/ftp_stage/pindah.bin"))
        assertArrayEquals(payload, File(localDstDir, "pindah.bin").readBytes())
        assertEquals(0, ftpState.activeDataConnections.get())
        assertEquals(ftpState.streamsOpenedCount.get(), ftpState.completePendingCount.get())

        smb.disconnect()
        ftp.disconnect()
        assertEquals(0, ftpState.activeConnections.get())
    }

    @Test
    fun cancelMidStreamSmbToFtpDeletesPartialFileAndLeaksNoHandlesOrConnections() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val smbState = FakeSmbShareState()
        val smb = SmbVfsProvider(
            config = smbConfig(),
            secret = "pw-uji",
            connector = FakeSmbConnector(smbState),
            ioDispatcher = dispatcher
        )
        val ftpState = FakeFtpServerState()
        val ftp = FtpVfsProvider(
            config = ftpConfig(),
            secret = "pw-uji",
            connector = FakeFtpConnector(ftpState),
            ioDispatcher = dispatcher
        )

        val payload = Random(505).nextBytes(32 * 1024)
        smbState.putFile("src/cancel.bin", payload)

        var transferJob: Job? = null
        var writes = 0
        ftpState.onStoreWriteChunk = { path ->
            if (path == "/dst/cancel.bin") {
                writes++
                if (writes == 2) {
                    transferJob?.cancel()
                }
            }
        }

        val smbFile = smb.listFiles("/src").getOrThrow().single()
        val engine = TransferEngine(
            sourceProvider = smb,
            destProvider = ftp,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )

        var caughtCancellation = false
        transferJob = launch(dispatcher) {
            try {
                engine.execute(
                    request = TransferRequest(
                        jobId = "job-cancel-smb-ftp",
                        operation = TransferOperation.COPY,
                        sources = listOf(smbFile),
                        destDirPath = "/dst",
                        destProviderId = ftp.providerId
                    ),
                    onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
                )
            } catch (ce: CancellationException) {
                caughtCancellation = true
                throw ce
            }
        }

        transferJob.join()

        assertTrue(caughtCancellation)
        assertTrue(transferJob.isCancelled)
        assertTrue(writes >= 2)
        // File parsial di FTP dihapus; sumber SMB tetap utuh
        assertFalse(ftp.exists("/dst/cancel.bin"))
        assertTrue(smb.exists("/src/cancel.bin"))
        // Tidak ada handle SMB atau koneksi data FTP yang bocor
        assertEquals(0, smbState.openHandleCount.get())
        assertEquals(0, ftpState.activeDataConnections.get())
        // KF-36: Cancel kini meng-abort stream FTP (async) sehingga completePendingCommand boleh dilewati
        // (koneksi diputus paksa); yang penting tidak ada koneksi/handle bocor (diperiksa di atas/bawah).
        assertTrue(ftpState.completePendingCount.get() <= ftpState.streamsOpenedCount.get())

        smb.disconnect()
        ftp.disconnect()
        assertEquals(0, ftpState.activeConnections.get())
    }

    @Test
    fun smbAutoReconnectAcrossTransferSucceedsWithExactlyOneReconnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val local = LocalVfsProvider(ioDispatcher = dispatcher)
        val smbState = FakeSmbShareState()
        val payload = Random(606).nextBytes(8 * 1024)
        smbState.putFile("shared/pulih.bin", payload)

        val session1 = FakeSmbShareSession(smbState)
        val session2 = FakeSmbShareSession(smbState)
        val smbConnector = FakeSmbConnector(smbState, queued = mutableListOf(session1, session2))
        val smb = SmbVfsProvider(
            config = smbConfig(),
            secret = "pw-uji",
            connector = smbConnector,
            ioDispatcher = dispatcher
        )

        assertTrue(smb.connect().isSuccess)
        assertEquals(1, smbConnector.connectCount)

        // Simulasikan sesi SMB terputus sebelum transfer dimulai
        session1.isConnected = false
        assertFalse(smb.isConnected())

        val dstDir = tempFolder.newFolder("reconnect_dst")
        val sourceFile = VfsFile(
            name = "pulih.bin",
            path = "/shared/pulih.bin",
            isDirectory = false,
            size = payload.size.toLong(),
            lastModified = 1_700_000_000_000L,
            providerId = smb.providerId
        )

        val result = TransferEngine(
            sourceProvider = smb,
            destProvider = local,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        ).execute(
            request = TransferRequest(
                jobId = "job-smb-reconnect",
                operation = TransferOperation.COPY,
                sources = listOf(sourceFile),
                destDirPath = dstDir.absolutePath,
                destProviderId = local.providerId
            ),
            onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
        )

        assertEquals(1, result.filesTransferred)
        assertEquals(payload.size.toLong(), result.bytesTransferred)
        assertTrue(result.errors.isEmpty())
        assertArrayEquals(payload, File(dstDir, "pulih.bin").readBytes())
        // 1x connect awal + tepat 1x reconnect
        assertEquals(2, smbConnector.connectCount)
        assertTrue(session1.closed)
        assertTrue(smb.isConnected())
        assertEquals(0, smbState.openHandleCount.get())

        smb.disconnect()
    }

    @Test
    fun ftpToFtpCopyOnSameProviderDoesNotDeadlockWithTwoConcurrentStreams() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ftpState = FakeFtpServerState()
        val payload = Random(707).nextBytes(32 * 1024)
        ftpState.putFile("/src/duplikat.bin", payload)

        val ftp = FtpVfsProvider(
            config = ftpConfig(),
            secret = "pw-uji",
            connector = FakeFtpConnector(ftpState),
            ioDispatcher = dispatcher
        )

        val srcFile = ftp.listFiles("/src").getOrThrow().single()
        val engine = TransferEngine(
            sourceProvider = ftp,
            destProvider = ftp,
            bufferSize = 4096,
            ioDispatcher = dispatcher
        )

        val result = withTimeout(5_000L) {
            engine.execute(
                request = TransferRequest(
                    jobId = "job-ftp-to-ftp",
                    operation = TransferOperation.COPY,
                    sources = listOf(srcFile),
                    destDirPath = "/dst",
                    destProviderId = ftp.providerId
                ),
                onConflict = { ConflictDecision(ConflictAction.OVERWRITE) }
            )
        }

        assertEquals(1, result.filesTransferred)
        assertEquals(payload.size.toLong(), result.bytesTransferred)
        assertTrue(result.errors.isEmpty())
        assertArrayEquals(payload, ftpState.files["/dst/duplikat.bin"])
        assertArrayEquals(payload, ftpState.files["/src/duplikat.bin"])
        assertEquals(0, ftpState.activeDataConnections.get())
        assertEquals(2, ftpState.streamsOpenedCount.get())
        assertEquals(2, ftpState.completePendingCount.get())

        ftp.disconnect()
        assertEquals(0, ftpState.activeConnections.get())
    }

    @Test
    fun fakeFtpConnectionRejectsNextCommandWhenCompletePendingCommandIsSkipped() = runTest {
        val state = FakeFtpServerState()
        state.putFile("/a.txt", "abc".toByteArray())
        val conn = FakeFtpConnection(state).also { it.markOpened() }
        try {
            conn.retrieveStream("/a.txt").use { it.readBytes() }
            try {
                conn.list("/")
                fail("Expected IllegalStateException when completePendingCommand is not called")
            } catch (e: IllegalStateException) {
                assertEquals("Perintah FTP menggantung", e.message)
            }
            assertTrue(conn.completePendingCommand())
            assertEquals(1, conn.list("/").size)
        } finally {
            conn.close()
        }
        assertEquals(0, state.activeDataConnections.get())
        assertEquals(0, state.activeConnections.get())
    }

    private class FakeSmbShareState {
        val directories = linkedSetOf("")
        val files = linkedMapOf<String, ByteArray>()
        val openHandleCount = AtomicInteger(0)

        fun putDir(relPath: String) {
            val clean = relPath.trim('/')
            if (clean.isEmpty()) return
            var acc = ""
            for (seg in clean.split('/')) {
                acc = if (acc.isEmpty()) seg else "$acc/$seg"
                directories.add(acc)
            }
        }

        fun putFile(relPath: String, bytes: ByteArray) {
            val clean = relPath.trim('/')
            val idx = clean.lastIndexOf('/')
            if (idx > 0) putDir(clean.substring(0, idx))
            files[clean] = bytes.copyOf()
        }
    }

    private class FakeSmbConnector(
        private val state: FakeSmbShareState,
        private val queued: MutableList<FakeSmbShareSession> = mutableListOf()
    ) : SmbSessionConnector {
        var connectCount: Int = 0
            private set

        override fun connect(config: ServerConfig, secret: String?): SmbShareSession {
            connectCount++
            if (queued.isNotEmpty()) {
                return queued.removeAt(0)
            }
            return FakeSmbShareSession(state)
        }
    }

    private class FakeSmbShareSession(
        private val state: FakeSmbShareState
    ) : SmbShareSession {
        override var isConnected: Boolean = true
        var closed: Boolean = false
            private set

        override fun list(path: String): List<SmbEntry> {
            if (path !in state.directories) {
                throw FileNotFoundException("Folder tidak ditemukan: $path")
            }
            val prefix = if (path.isEmpty()) "" else "$path/"
            val result = mutableListOf<SmbEntry>()
            for (dir in state.directories) {
                if (dir.isEmpty() || dir == path) continue
                if (dir.startsWith(prefix)) {
                    val rem = dir.removePrefix(prefix)
                    if (!rem.contains('/')) {
                        result.add(SmbEntry(rem, isDirectory = true, size = 0L, lastModified = 1_700_000_000_000L))
                    }
                }
            }
            for ((filePath, bytes) in state.files) {
                if (filePath.startsWith(prefix)) {
                    val rem = filePath.removePrefix(prefix)
                    if (!rem.contains('/')) {
                        result.add(SmbEntry(rem, isDirectory = false, size = bytes.size.toLong(), lastModified = 1_700_000_000_000L))
                    }
                }
            }
            return result
        }

        override fun openRead(path: String): InputStream {
            val data = state.files[path] ?: throw FileNotFoundException("File tidak ditemukan: $path")
            state.openHandleCount.incrementAndGet()
            val delegate = ByteArrayInputStream(data)
            val closedFlag = AtomicBoolean(false)
            return object : InputStream() {
                override fun read(): Int = delegate.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
                override fun close() {
                    if (closedFlag.compareAndSet(false, true)) {
                        state.openHandleCount.decrementAndGet()
                        delegate.close()
                    }
                }
            }
        }

        override fun openWrite(path: String, overwrite: Boolean): OutputStream {
            if (!overwrite && (path in state.files || path in state.directories)) {
                throw FileAlreadyExistsException(path)
            }
            if (path in state.directories) {
                throw IOException("Target adalah folder: $path")
            }
            state.openHandleCount.incrementAndGet()
            state.files[path] = ByteArray(0)
            val buffer = ByteArrayOutputStream()
            val closedFlag = AtomicBoolean(false)
            return object : OutputStream() {
                override fun write(b: Int) {
                    buffer.write(b)
                    state.files[path] = buffer.toByteArray()
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    buffer.write(b, off, len)
                    state.files[path] = buffer.toByteArray()
                }

                override fun close() {
                    if (closedFlag.compareAndSet(false, true)) {
                        try {
                            state.files[path] = buffer.toByteArray()
                        } finally {
                            state.openHandleCount.decrementAndGet()
                        }
                    }
                }
            }
        }

        override fun mkdir(path: String) {
            if (path in state.directories || path in state.files) {
                throw FileAlreadyExistsException(path)
            }
            state.directories.add(path)
        }

        override fun delete(path: String, recursive: Boolean) {
            if (state.files.remove(path) != null) return
            if (path in state.directories) {
                val prefix = "$path/"
                val childDirs = state.directories.filter { it.startsWith(prefix) }
                val childFiles = state.files.keys.filter { it.startsWith(prefix) }
                if (!recursive && (childDirs.isNotEmpty() || childFiles.isNotEmpty())) {
                    throw IOException("Folder tidak kosong: $path")
                }
                childDirs.forEach { state.directories.remove(it) }
                childFiles.forEach { state.files.remove(it) }
                state.directories.remove(path)
                return
            }
            throw FileNotFoundException("Tidak ditemukan: $path")
        }

        override fun rename(oldPath: String, newPath: String) {
            if (newPath in state.files || newPath in state.directories) {
                throw FileAlreadyExistsException(newPath)
            }
            val content = state.files.remove(oldPath)
            if (content != null) {
                state.files[newPath] = content
                return
            }
            throw FileNotFoundException("Sumber tidak ditemukan: $oldPath")
        }

        override fun exists(path: String): Boolean =
            path.isEmpty() || path in state.files || path in state.directories

        override fun isDirectory(path: String): Boolean =
            path.isEmpty() || path in state.directories

        override fun close() {
            closed = true
            isConnected = false
        }
    }

    private class FakeFtpServerState {
        val directories = linkedSetOf("/")
        val files = linkedMapOf<String, ByteArray>()
        val activeConnections = AtomicInteger(0)
        val activeDataConnections = AtomicInteger(0)
        val streamsOpenedCount = AtomicInteger(0)
        val completePendingCount = AtomicInteger(0)
        var onStoreWriteChunk: ((path: String) -> Unit)? = null

        fun putDir(path: String) {
            val clean = path.trim('/')
            if (clean.isEmpty()) return
            var acc = ""
            for (seg in clean.split('/')) {
                acc += "/$seg"
                directories.add(acc)
            }
        }

        fun putFile(path: String, bytes: ByteArray) {
            val norm = if (path.startsWith("/")) path else "/$path"
            val idx = norm.lastIndexOf('/')
            if (idx > 0) putDir(norm.substring(0, idx))
            files[norm] = bytes.copyOf()
        }
    }

    private class FakeFtpConnector(
        private val state: FakeFtpServerState
    ) : FtpConnector {
        override fun open(config: ServerConfig, secret: String?): FtpConnection {
            return FakeFtpConnection(state).also { it.markOpened() }
        }
    }

    private class FakeFtpConnection(
        private val state: FakeFtpServerState
    ) : FtpConnection {
        private var alive: Boolean = true
        private var pendingCommand: Boolean = false
        private val openedFlag = AtomicBoolean(false)
        private val dataConnFlag = AtomicBoolean(false)
        private val closedFlag = AtomicBoolean(false)

        fun markOpened() {
            if (openedFlag.compareAndSet(false, true)) {
                state.activeConnections.incrementAndGet()
            }
        }

        private fun markDataConnection() {
            if (dataConnFlag.compareAndSet(false, true)) {
                state.activeDataConnections.incrementAndGet()
            }
        }

        private fun ensureNoPendingCommand() {
            if (pendingCommand) {
                throw IllegalStateException("Perintah FTP menggantung")
            }
        }

        override fun isAlive(): Boolean = !closedFlag.get() && alive

        override fun list(path: String): List<FtpEntry> {
            ensureNoPendingCommand()
            if (path !in state.directories) {
                throw FileNotFoundException("Folder tidak ditemukan: $path")
            }
            val prefix = if (path == "/") "/" else "$path/"
            val result = mutableListOf<FtpEntry>()
            for (dir in state.directories) {
                if (dir == "/" || dir == path) continue
                if (dir.startsWith(prefix)) {
                    val rem = dir.removePrefix(prefix)
                    if (!rem.contains('/')) {
                        result.add(FtpEntry(rem, isDirectory = true, isSymlink = false, size = 0L, lastModified = 1_700_000_000_000L))
                    }
                }
            }
            for ((filePath, bytes) in state.files) {
                if (filePath.startsWith(prefix)) {
                    val rem = filePath.removePrefix(prefix)
                    if (!rem.contains('/')) {
                        result.add(FtpEntry(rem, isDirectory = false, isSymlink = false, size = bytes.size.toLong(), lastModified = 1_700_000_000_000L))
                    }
                }
            }
            return result
        }

        override fun exists(path: String): Boolean {
            ensureNoPendingCommand()
            return path == "/" || path in state.directories || path in state.files
        }

        override fun mkdir(path: String) {
            ensureNoPendingCommand()
            if (exists(path)) throw FileAlreadyExistsException(path)
            state.directories.add(path)
        }

        override fun deleteFile(path: String) {
            ensureNoPendingCommand()
            if (state.files.remove(path) != null) return
            throw FileNotFoundException("File tidak ditemukan: $path")
        }

        override fun removeDir(path: String) {
            ensureNoPendingCommand()
            if (path !in state.directories) throw FileNotFoundException("Folder tidak ditemukan: $path")
            val prefix = "$path/"
            val hasChildren = state.directories.any { it.startsWith(prefix) } ||
                state.files.keys.any { it.startsWith(prefix) }
            if (hasChildren) throw IOException("Folder tidak kosong: $path")
            state.directories.remove(path)
        }

        override fun rename(oldPath: String, newPath: String) {
            ensureNoPendingCommand()
            if (exists(newPath)) throw FileAlreadyExistsException(newPath)
            val data = state.files.remove(oldPath) ?: throw FileNotFoundException("Sumber tidak ditemukan: $oldPath")
            state.files[newPath] = data
        }

        override fun retrieveStream(path: String): InputStream {
            ensureNoPendingCommand()
            val data = state.files[path] ?: throw FileNotFoundException("File tidak ditemukan: $path")
            pendingCommand = true
            markDataConnection()
            state.streamsOpenedCount.incrementAndGet()
            return ByteArrayInputStream(data)
        }

        override fun storeStream(path: String, overwrite: Boolean): OutputStream {
            ensureNoPendingCommand()
            if (!overwrite && (path in state.files || path in state.directories)) {
                throw FileAlreadyExistsException(path)
            }
            if (path in state.directories) {
                throw IOException("Target adalah folder: $path")
            }
            pendingCommand = true
            markDataConnection()
            state.streamsOpenedCount.incrementAndGet()
            state.files[path] = ByteArray(0)
            val buffer = ByteArrayOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) {
                    buffer.write(b)
                    state.files[path] = buffer.toByteArray()
                    state.onStoreWriteChunk?.invoke(path)
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    buffer.write(b, off, len)
                    state.files[path] = buffer.toByteArray()
                    state.onStoreWriteChunk?.invoke(path)
                }

                override fun close() {
                    state.files[path] = buffer.toByteArray()
                }
            }
        }

        override fun completePendingCommand(): Boolean {
            pendingCommand = false
            state.completePendingCount.incrementAndGet()
            return true
        }

        override fun close() {
            if (closedFlag.compareAndSet(false, true)) {
                alive = false
                if (dataConnFlag.get()) {
                    state.activeDataConnections.decrementAndGet()
                }
                if (openedFlag.get()) {
                    state.activeConnections.decrementAndGet()
                }
            }
        }
    }
}
