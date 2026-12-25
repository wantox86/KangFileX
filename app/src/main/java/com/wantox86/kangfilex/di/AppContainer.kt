package com.wantox86.kangfilex.di

import android.app.ActivityManager
import android.content.Context
import com.wantox86.kangfilex.data.DefaultVfsProviderFactory
import com.wantox86.kangfilex.data.db.AppDatabase
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.repository.ServerRepository
import com.wantox86.kangfilex.data.security.AeadCredentialVault
import com.wantox86.kangfilex.data.security.CredentialVault
import com.wantox86.kangfilex.data.security.LazyCredentialVault
import com.wantox86.kangfilex.data.security.SharedPrefsSecretBlobStore
import com.wantox86.kangfilex.data.security.TinkAeadProvider
import com.wantox86.kangfilex.data.sftp.JschSftpConnector
import com.wantox86.kangfilex.data.ssh.HostKeyPromptCoordinator
import com.wantox86.kangfilex.data.ssh.KnownHostStore
import com.wantox86.kangfilex.data.ssh.RoomKnownHostStore
import com.wantox86.kangfilex.data.thumbnail.AndroidThumbnailDecoder
import com.wantox86.kangfilex.data.thumbnail.Thumbnail
import com.wantox86.kangfilex.data.transfer.FileTransferReportStore
import com.wantox86.kangfilex.data.transfer.TransferReportStore
import com.wantox86.kangfilex.domain.thumbnail.ImageDecodeLimits
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRepository
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import java.io.File

class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

    val database: AppDatabase by lazy { AppDatabase.create(appContext) }

    val credentialVault: CredentialVault by lazy {
        LazyCredentialVault {
            AeadCredentialVault(
                aead = TinkAeadProvider.create(appContext),
                store = SharedPrefsSecretBlobStore(appContext)
            )
        }
    }

    /** noBackupFilesDir: laporan memuat nama berkas, tidak ikut backup/device transfer. */
    val transferReportStore: TransferReportStore =
        FileTransferReportStore({ File(appContext.noBackupFilesDir, FileTransferReportStore.FILE_NAME) })

    val thumbnailRepository: ThumbnailRepository<Thumbnail> by lazy {
        val density = appContext.resources.displayMetrics.density
        // Sama dengan kotak THUMBNAIL_WIDTH x THUMBNAIL_HEIGHT (56 x 44 dp) di baris daftar.
        val activityManager = appContext.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val decoder = AndroidThumbnailDecoder(
            maxWidthPx = (56 * density).toInt(),
            maxHeightPx = (44 * density).toInt(),
            bufferBudgetBytes = ImageDecodeLimits.bufferBudget(memory.totalMem, activityManager.isLowRamDevice)
        )
        ThumbnailRepository(
            maxBytes = minOf(Runtime.getRuntime().maxMemory() / 8, THUMBNAIL_CACHE_MAX_BYTES),
            sizeOf = { it.bitmap?.allocationByteCount?.toLong() ?: 64L },
            prepare = decoder::prepare
        )
    }

    val serverRepository: ServerRepository by lazy {
        ServerRepository(database.serverDao(), credentialVault)
    }

    val providerRegistry: VfsProviderRegistry = VfsProviderRegistry(LocalVfsProvider())

    val knownHostStore: KnownHostStore by lazy { RoomKnownHostStore(database.knownHostDao()) }

    /** Jembatan konfirmasi TOFU host key ke UI (fail-closed bila UI tidak terpasang). */
    val hostKeyPromptCoordinator: HostKeyPromptCoordinator = HostKeyPromptCoordinator()

    var providerFactory: VfsProviderFactory = DefaultVfsProviderFactory(
        sftpConnector = JschSftpConnector(LazyKnownHostStore { knownHostStore }, hostKeyPromptCoordinator)
    )

    companion object {
        private const val THUMBNAIL_CACHE_MAX_BYTES = 24L * 1024 * 1024

        @Volatile
        var instance: AppContainer? = null

        fun requireInstance(): AppContainer =
            instance ?: error("AppContainer belum diinisialisasi")
    }
}

private class LazyKnownHostStore(private val factory: () -> KnownHostStore) : KnownHostStore {
    private val delegate: KnownHostStore by lazy(factory)
    override fun findByHostPort(host: String, port: Int) = delegate.findByHostPort(host, port)
    override fun replaceAll(entry: com.wantox86.kangfilex.data.ssh.KnownHost) = delegate.replaceAll(entry)
    override fun remove(host: String, port: Int, keyType: String) = delegate.remove(host, port, keyType)
    override fun observeAll() = delegate.observeAll()
}
