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
import com.wantox86.kangfilex.data.thumbnail.RemoteThumbnailDecoder
import com.wantox86.kangfilex.data.thumbnail.RemoteVideoDecoder
import com.wantox86.kangfilex.data.thumbnail.Thumbnail
import com.wantox86.kangfilex.data.transfer.FileTransferReportStore
import com.wantox86.kangfilex.data.transfer.TransferReportStore
import com.wantox86.kangfilex.domain.stream.ReadAheadReader
import com.wantox86.kangfilex.domain.stream.StreamHub
import com.wantox86.kangfilex.domain.stream.StreamPreference
import com.wantox86.kangfilex.domain.thumbnail.ImageDecodeLimits
import com.wantox86.kangfilex.domain.thumbnail.MediaKind
import com.wantox86.kangfilex.domain.thumbnail.RemoteThumbnailSource
import com.wantox86.kangfilex.domain.thumbnail.ThumbnailRepository
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

    /** Cache dan antrean terpisah dari lokal: server macet tidak menahan thumbnail lokal. */
    val networkThumbnailRepository: ThumbnailRepository<Thumbnail> by lazy {
        val density = appContext.resources.displayMetrics.density
        val activityManager = appContext.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        val decoder = RemoteThumbnailDecoder(
            maxWidthPx = (56 * density).toInt(),
            maxHeightPx = (44 * density).toInt(),
            bufferBudgetBytes = ImageDecodeLimits.bufferBudget(memory.totalMem, activityManager.isLowRamDevice),
            sourceFor = { providerRegistry.findProvider(it) as? RemoteThumbnailSource }
        )
        val videoDecoder = RemoteVideoDecoder(
            maxWidthPx = (56 * density).toInt(),
            maxHeightPx = (44 * density).toInt(),
            sourceFor = { providerRegistry.findProvider(it) as? RemoteThumbnailSource }
        )
        ThumbnailRepository(
            maxBytes = minOf(Runtime.getRuntime().maxMemory() / 16, THUMBNAIL_CACHE_MAX_BYTES / 2),
            sizeOf = { it.bitmap?.allocationByteCount?.toLong() ?: 64L },
            prepare = { request ->
                if (request.kind == MediaKind.VIDEO) videoDecoder.prepare(request) else decoder.prepare(request)
            },
            maxConcurrent = 2,
            serialVideo = true,
            // Utas sendiri agar baca yang macet tidak menghabiskan Dispatchers.IO milik transfer.
            dispatcher = Dispatchers.IO.limitedParallelism(3)
        )
    }

    private val preferences by lazy { appContext.getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private val _networkThumbnailsEnabled by lazy {
        MutableStateFlow(preferences.getBoolean(KEY_NETWORK_THUMBNAILS, true))
    }
    val networkThumbnailsEnabled: StateFlow<Boolean> get() = _networkThumbnailsEnabled

    fun setNetworkThumbnailsEnabled(enabled: Boolean) {
        preferences.edit().putBoolean(KEY_NETWORK_THUMBNAILS, enabled).apply()
        _networkThumbnailsEnabled.value = enabled
    }

    val streamPreference: StreamPreference = object : StreamPreference {
        private val state by lazy { MutableStateFlow(preferences.getBoolean(KEY_ALWAYS_STREAM, false)) }
        override val alwaysStream: StateFlow<Boolean> get() = state

        override fun setAlwaysStream(value: Boolean) {
            preferences.edit().putBoolean(KEY_ALWAYS_STREAM, value).apply()
            state.value = value
        }
    }

    val streamHub: StreamHub by lazy {
        // Cache semua stream dibatasi seperempat heap, maksimal 48 MiB.
        val budget = minOf(Runtime.getRuntime().maxMemory() / 4, STREAM_CACHE_MAX_BYTES)
        StreamHub(budgetBlocks = (budget / ReadAheadReader.DEFAULT_BLOCK_SIZE).toInt())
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
        private const val KEY_NETWORK_THUMBNAILS = "network_thumbnails"
        private const val KEY_ALWAYS_STREAM = "always_stream_video"
        private const val STREAM_CACHE_MAX_BYTES = 48L * 1024 * 1024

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
