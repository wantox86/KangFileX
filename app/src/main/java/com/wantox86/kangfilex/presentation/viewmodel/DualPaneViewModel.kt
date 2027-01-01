package com.wantox86.kangfilex.presentation.viewmodel

import com.wantox86.kangfilex.presentation.model.DisplayNames
import com.wantox86.kangfilex.domain.open.StreamTarget
import com.wantox86.kangfilex.domain.stream.StreamGateway
import com.wantox86.kangfilex.presentation.model.ServerTestState
import com.wantox86.kangfilex.data.net.DiscoveredSmbServer
import com.wantox86.kangfilex.data.net.SmbDiscovery
import com.wantox86.kangfilex.data.net.SmbScanEvent
import com.wantox86.kangfilex.data.net.SmbScanBindException
import com.wantox86.kangfilex.presentation.model.SMB_SCAN_BIND_MESSAGE
import com.wantox86.kangfilex.presentation.model.SMB_SCAN_NO_HOSTS_MESSAGE
import com.wantox86.kangfilex.presentation.model.secretRetypeMessage
import com.wantox86.kangfilex.data.smb.SmbShareLister
import com.wantox86.kangfilex.presentation.model.SmbScanState
import com.wantox86.kangfilex.presentation.model.SmbShareListState
import com.wantox86.kangfilex.presentation.model.sortByAddress
import com.wantox86.kangfilex.presentation.model.SMB_SCAN_EMPTY_MESSAGE
import com.wantox86.kangfilex.presentation.model.SMB_SCAN_FAILED_MESSAGE
import com.wantox86.kangfilex.presentation.model.SMB_SCAN_NO_LAN_MESSAGE
import com.wantox86.kangfilex.presentation.model.SMB_SHARES_EMPTY_MESSAGE
import com.wantox86.kangfilex.presentation.model.SMB_SHARES_MANUAL_SUFFIX
import com.wantox86.kangfilex.presentation.model.SMB_SHARES_RETYPE_PASSWORD_MESSAGE
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.repository.ServerRepository
import com.wantox86.kangfilex.data.security.CredentialUnavailableException
import com.wantox86.kangfilex.data.transfer.TransferOutcome
import com.wantox86.kangfilex.data.transfer.TransferOutcomeTexts
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.data.transfer.TransferReport
import com.wantox86.kangfilex.data.transfer.TransferUiState
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.open.MimeResolver
import com.wantox86.kangfilex.domain.open.OpenCache
import com.wantox86.kangfilex.domain.open.OpenLaunchResult
import com.wantox86.kangfilex.domain.open.OpenPlan
import com.wantox86.kangfilex.domain.open.OpenPlanner
import com.wantox86.kangfilex.domain.open.OpenRequest
import com.wantox86.kangfilex.presentation.model.OpenFileUiState
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.ConnectionErrorKind
import com.wantox86.kangfilex.data.ssh.HostKeyPromptCoordinator
import com.wantox86.kangfilex.data.net.HostNames
import com.wantox86.kangfilex.data.ssh.KnownHost
import com.wantox86.kangfilex.data.ssh.KnownHostStore
import com.wantox86.kangfilex.data.ssh.PendingHostKeyPrompt
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.ServerConnectionTester
import com.wantox86.kangfilex.domain.vfs.ServerTestResult
import com.wantox86.kangfilex.domain.vfs.VfsConnectionException
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.domain.vfs.VfsProviderFactory
import com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry
import com.wantox86.kangfilex.presentation.model.BreadcrumbSegment
import com.wantox86.kangfilex.presentation.model.ClipboardOperation
import com.wantox86.kangfilex.presentation.model.ClipboardState
import com.wantox86.kangfilex.presentation.model.FileNameValidator
import com.wantox86.kangfilex.presentation.model.FileOpDialogState
import com.wantox86.kangfilex.presentation.model.MainUiState
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.model.PaneUiState
import com.wantox86.kangfilex.presentation.model.PendingServerAction
import com.wantox86.kangfilex.presentation.model.RootNetworkSection
import com.wantox86.kangfilex.presentation.model.ServerActionKind
import com.wantox86.kangfilex.presentation.model.ServerConnectionStatus
import com.wantox86.kangfilex.presentation.model.ServerFormState
import com.wantox86.kangfilex.presentation.model.ServerUiItem
import com.wantox86.kangfilex.presentation.model.TreeNodeUiState
import com.wantox86.kangfilex.presentation.tree.ServerRootInfo
import com.wantox86.kangfilex.presentation.tree.TreeStateManager
import com.wantox86.kangfilex.util.Formatters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

sealed interface UiEvent {
    data class ShowSnackbar(
        val message: String,
        val actionLabel: String? = null,
        val detailJobId: String? = null
    ) : UiEvent
    data class ScrollToNode(val paneId: PaneId, val index: Int) : UiEvent
}

class DualPaneViewModel(
    private val vfsProvider: VfsProvider,
    private val storageVolumeProvider: StorageVolumeProvider,
    private val transferQueueManager: TransferQueueManager = TransferQueueManager.getInstance(),
    private val startTransferService: () -> Unit = {},
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val providerRegistry: VfsProviderRegistry? = null,
    private val serverRepository: ServerRepository? = null,
    private val providerFactory: VfsProviderFactory? = null,
    private val hostKeyCoordinator: HostKeyPromptCoordinator? = null,
    private val knownHostStore: KnownHostStore? = null,
    private val openCache: OpenCache? = null,
    /** Root penyimpanan utama yang dicakup FileProvider; file lokal di bawahnya dibuka langsung. */
    private val primaryStorageRoot: String? = null,
    /** Pencari MIME dari ekstensi (default Android MimeTypeMap disuntikkan dari Activity). */
    private val mimeLookup: (String) -> String? = { null },
    /** Ambang konfirmasi unduh file besar (default 100MB); bisa disuntikkan untuk tes. */
    private val largeFileThreshold: Long = OpenPlanner.LARGE_FILE_BYTES,
    private val smbDiscovery: SmbDiscovery? = null,
    private val smbShareLister: SmbShareLister? = null,
    /** `null` = tidak ada streaming; video server selalu diunduh dulu. */
    private val streamGateway: StreamGateway? = null,
    /** Dipanggil saat pengguna mulai memutar langsung (mis. minta izin notifikasi). */
    private val onStreamStarting: () -> Unit = {}
) : ViewModel() {

    /** `null` = streaming tidak tersedia (menu disembunyikan). */
    val alwaysStream: StateFlow<Boolean>? = streamGateway?.alwaysStream

    fun setAlwaysStream(value: Boolean) {
        streamGateway?.setAlwaysStream(value)
    }

    private val leftTree = TreeStateManager(vfsProvider.providerId)
    private val rightTree = TreeStateManager(vfsProvider.providerId)

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    val transferState: StateFlow<TransferUiState> = transferQueueManager.state

    val serversInUse: StateFlow<Set<String>> = transferQueueManager.providersInUse

    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private val storedReports = MutableStateFlow<List<TransferReport>>(emptyList())
    val transferReports: StateFlow<List<TransferReport>> = storedReports.asStateFlow()

    private val _transferDetail = MutableStateFlow<TransferReport?>(null)
    val transferDetail: StateFlow<TransferReport?> = _transferDetail.asStateFlow()

    private var transferDetailJob: Job? = null

    private val connectingIds = MutableStateFlow<Set<String>>(emptySet())

    private val _serverTest = MutableStateFlow(ServerTestState())
    val serverTest: StateFlow<ServerTestState> = _serverTest.asStateFlow()
    private var serverTestJob: Job? = null

    private val _smbScan = MutableStateFlow(SmbScanState())
    val smbScan: StateFlow<SmbScanState> = _smbScan.asStateFlow()
    private var smbScanJob: Job? = null

    private val _smbShares = MutableStateFlow(SmbShareListState())
    val smbShares: StateFlow<SmbShareListState> = _smbShares.asStateFlow()
    private var smbSharesJob: Job? = null

    /** Prompt TOFU host key yang sedang menunggu jawaban pengguna (null = tidak ada). */
    val hostKeyPrompt: StateFlow<PendingHostKeyPrompt?> =
        hostKeyCoordinator?.pending ?: MutableStateFlow<PendingHostKeyPrompt?>(null).asStateFlow()

    /** Daftar host SSH tepercaya (untuk dialog Kelola Known Hosts); dikoleksi UI hanya saat dialog terbuka. */
    val knownHosts: kotlinx.coroutines.flow.Flow<List<KnownHost>> =
        (knownHostStore?.observeAll() ?: kotlinx.coroutines.flow.flowOf(emptyList()))
            .catch { error ->
                if (error is CancellationException) throw error
                emit(emptyList())
            }

    // Serialisasi rebuildServerState: tanpa ini dua rebuild bisa interleave dan snapshot lama menimpa yang baru.
    private val rebuildMutex = Mutex()

    private var initializedAfterGrant = false

    init {
        openCache?.let { cache ->
            viewModelScope.launch(ioDispatcher) {
                try {
                    cache.purgeStale()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Pembersihan cache best-effort
                }
            }
        }
        viewModelScope.launch(mainDispatcher) {
            transferQueueManager.outcomes.collect { outcome ->
                handleTransferOutcome(outcome)
            }
        }
        if (serverRepository != null && providerRegistry != null) {
            viewModelScope.launch(mainDispatcher) {
                combine(
                    serverRepository.observeServers(),
                    providerRegistry.connectedServerIds,
                    connectingIds
                ) { _, _, _ -> Unit }
                    .catch { error ->
                        if (error is CancellationException) throw error
                        _events.tryEmit(UiEvent.ShowSnackbar("Gagal memuat daftar server"))
                    }
                    .collect {
                        try {
                            rebuildServerState()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            _events.tryEmit(UiEvent.ShowSnackbar("Gagal memuat daftar server"))
                        }
                    }
            }
        }
    }

    fun onPermissionChanged(granted: Boolean) {
        val previouslyGranted = _uiState.value.hasStoragePermission
        _uiState.update { it.copy(hasStoragePermission = granted) }

        if (granted && (!previouslyGranted || !initializedAfterGrant)) {
            initializedAfterGrant = true
            loadInitialStorage()
        } else if (!granted) {
            viewModelScope.launch(mainDispatcher) {
                val volumes = withContext(ioDispatcher) { storageVolumeProvider.getVolumes() }
                leftTree.setVolumes(volumes)
                rightTree.setVolumes(volumes)
                syncBothPanes()
            }
        }
    }

    fun setActivePane(paneId: PaneId) {
        if (_uiState.value.activePane != paneId) {
            _uiState.update { it.copy(activePane = paneId) }
        }
    }

    fun toggleActivePane() {
        _uiState.update { it.copy(activePane = it.activePane.opposite()) }
    }

    fun onNodeClick(paneId: PaneId, node: TreeNodeUiState) {
        setActivePane(paneId)
        val tree = treeFor(paneId)

        if (!node.file.isDirectory) {
            val parent = parentPathOf(node.file.path)
            if (parent.isNotEmpty()) {
                tree.setFocusedTarget(parent, node.file.providerId)
                syncPane(paneId)
            }
            if (_uiState.value.pane(paneId).hasSelection) {
                // Mode seleksi: perilaku lama (info saja), file tidak dibuka.
                val sizeText = Formatters.formatEntrySize(node.file)
                _events.tryEmit(UiEvent.ShowSnackbar("${node.file.name} ($sizeText)"))
            } else {
                requestOpen(node.file)
            }
            return
        }

        tree.setFocusedTarget(node.file.path, node.file.providerId)
        if (tree.isExpanded(node.id)) {
            tree.collapse(node.id)
            syncPane(paneId)
        } else {
            tree.setExpanded(node.id, true)
            if (tree.hasLoadedChildren(node.id)) {
                syncPane(paneId)
                // Hitungan yang belum selesai saat folder di-collapse (job berhenti) dilanjutkan dari cache.
                resumeChildCounts(paneId, node.file.providerId, node.id)
            } else {
                loadChildren(paneId, node.file.providerId, node.file.path)
            }
        }
    }

    // ---- KF-37: buka file lewat aplikasi lain ----

    private var openJob: Job? = null

    private fun requestOpen(file: VfsFile) {
        if (_uiState.value.openFile != null || _uiState.value.pendingLaunch != null) return
        val gateway = streamGateway
        if (gateway != null && gateway.canStream(file)) {
            if (gateway.alwaysStream.value) startStream(file)
            else _uiState.update { it.copy(openFile = OpenFileUiState.ChooseStream(file)) }
            return
        }
        requestOpenByCopy(file)
    }

    private fun requestOpenByCopy(file: VfsFile) {
        val plan = OpenPlanner.plan(file, vfsProvider.providerId, primaryStorageRoot, largeFileThreshold)
        when (plan) {
            OpenPlan.DirectLocal -> _uiState.update {
                it.copy(pendingLaunch = OpenRequest(file.path, file.name, MimeResolver.resolve(file.name, mimeLookup)))
            }
            is OpenPlan.CopyToCache ->
                if (plan.needsConfirm) {
                    _uiState.update { it.copy(openFile = OpenFileUiState.ConfirmLarge(file)) }
                } else {
                    startOpenDownload(file)
                }
        }
    }

    fun onOpenStream(always: Boolean = false) {
        val pending = _uiState.value.openFile as? OpenFileUiState.ChooseStream ?: return
        if (always) setAlwaysStream(true)
        startStream(pending.file)
    }

    fun onOpenStreamDownload() {
        val pending = _uiState.value.openFile as? OpenFileUiState.ChooseStream ?: return
        _uiState.update { it.copy(openFile = null) }
        startOpenDownload(pending.file)
    }

    private fun startStream(file: VfsFile) {
        val gateway = streamGateway ?: return
        val mime = MimeResolver.resolve(file.name, mimeLookup)
        _uiState.update { it.copy(openFile = OpenFileUiState.PreparingStream(file.name)) }
        onStreamStarting()
        openJob = viewModelScope.launch(mainDispatcher) {
            var issued: String? = null
            try {
                withContext(ioDispatcher) { issued = gateway.prepare(file, mime) }
                val uri = issued ?: return@launch
                _uiState.update {
                    it.copy(
                        openFile = null,
                        pendingLaunch = OpenRequest("", file.name, mime, StreamTarget(uri, file))
                    )
                }
            } catch (ce: CancellationException) {
                issued?.let(gateway::discard)
                throw ce
            } catch (e: Exception) {
                if (!isActive) throw CancellationException("Streaming dibatalkan")
                _uiState.update { it.copy(openFile = null) }
                // Hanya pesan milik app; pesan pustaka bisa memuat host/path.
                val reason = (e as? VfsConnectionException)?.message ?: "file tidak bisa dibaca dari server"
                _events.tryEmit(UiEvent.ShowSnackbar("Gagal memutar ${file.name}: $reason"))
            }
        }
    }

    fun onOpenLargeConfirm() {
        val pending = _uiState.value.openFile as? OpenFileUiState.ConfirmLarge ?: return
        _uiState.update { it.copy(openFile = null) }
        startOpenDownload(pending.file)
    }

    /** Dipakai untuk menutup dialog konfirmasi besar maupun dialog "tidak ada aplikasi". */
    fun onOpenDialogDismiss() {
        val current = _uiState.value.openFile
        if (current is OpenFileUiState.Downloading || current is OpenFileUiState.PreparingStream) return
        _uiState.update { it.copy(openFile = null) }
    }

    fun onOpenDownloadCancel() {
        val current = _uiState.value.openFile
        if (current !is OpenFileUiState.Downloading && current !is OpenFileUiState.PreparingStream) return
        _uiState.update { it.copy(openFile = null) }
        openJob?.cancel()
    }

    fun onOpenLaunchResult(request: OpenRequest, result: OpenLaunchResult) {
        val stream = request.stream
        if (stream != null && result != OpenLaunchResult.LAUNCHED) {
            if (_uiState.value.pendingLaunch != request) return
            // Tidak ada player yang menerima stream: kembali ke jalur unduh.
            streamGateway?.discard(stream.uri)
            _uiState.update { it.copy(pendingLaunch = null) }
            _events.tryEmit(UiEvent.ShowSnackbar("Tidak bisa memutar langsung, file diunduh dulu"))
            requestOpenByCopy(stream.file)
            return
        }
        _uiState.update {
            if (it.pendingLaunch != request) it
            else it.copy(
                pendingLaunch = null,
                openFile = if (result == OpenLaunchResult.NO_APP) OpenFileUiState.NoApp(request) else it.openFile
            )
        }
        if (result == OpenLaunchResult.FAILED) {
            _events.tryEmit(UiEvent.ShowSnackbar("Gagal membuka ${request.displayName}"))
        }
    }

    fun onOpenShareFailed(request: OpenRequest) {
        _events.tryEmit(UiEvent.ShowSnackbar("Gagal membagikan ${request.displayName}"))
    }

    private fun startOpenDownload(file: VfsFile) {
        val cache = openCache
        val provider = if (file.providerId == vfsProvider.providerId) vfsProvider
        else providerRegistry?.findProvider(file.providerId)
        if (cache == null || provider == null) {
            _events.tryEmit(UiEvent.ShowSnackbar("Tidak bisa membuka ${file.name}: sumber file tidak tersedia"))
            return
        }
        _uiState.update { it.copy(openFile = OpenFileUiState.Downloading(file.name, 0L, file.size)) }
        openJob = viewModelScope.launch(mainDispatcher) {
            var target: java.io.File? = null
            try {
                // Diisi di dalam blok: bila Cancel datang tepat setelah folder dibuat, withContext membuang
                // hasilnya, tetapi folder tetap bisa dibersihkan lewat `target`.
                val t = withContext(ioDispatcher) { cache.newTarget(file.name).also { target = it } }
                withContext(ioDispatcher) { downloadToCache(provider, file, t) }
                _uiState.update {
                    if (it.openFile is OpenFileUiState.Downloading) {
                        it.copy(
                            openFile = null,
                            pendingLaunch = OpenRequest(t.path, file.name, MimeResolver.resolve(file.name, mimeLookup))
                        )
                    } else it
                }
            } catch (ce: CancellationException) {
                target?.let { t -> withContext(kotlinx.coroutines.NonCancellable) { cache.discard(t) } }
                throw ce
            } catch (e: Exception) {
                target?.let { t -> withContext(kotlinx.coroutines.NonCancellable) { cache.discard(t) } }
                // Job yang sudah dibatalkan (mis. socket ditutup) tidak boleh menimpa dialog unduhan yang baru.
                if (!isActive) throw CancellationException("Unduhan dibatalkan")
                _uiState.update { it.copy(openFile = null) }
                _events.tryEmit(UiEvent.ShowSnackbar("Gagal mengunduh ${file.name}"))
            }
        }
    }

    private suspend fun downloadToCache(provider: VfsProvider, file: VfsFile, target: java.io.File) {
        val part = java.io.File(target.parentFile, target.name + ".part")
        val buffer = ByteArray(64 * 1024)
        var done = 0L
        var lastEmit = 0L
        provider.openInputStream(file.path).use { input ->
            java.io.FileOutputStream(part).use { out ->
                while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read == -1) break
                    kotlin.coroutines.coroutineContext.ensureActive()
                    out.write(buffer, 0, read)
                    done += read
                    val now = System.nanoTime()
                    if (now - lastEmit > OPEN_PROGRESS_INTERVAL_NANOS) {
                        lastEmit = now
                        val snapshot = done
                        _uiState.update {
                            val cur = it.openFile
                            if (cur is OpenFileUiState.Downloading) it.copy(openFile = cur.copy(bytesDone = snapshot)) else it
                        }
                    }
                }
                out.flush()
            }
        }
        // Ukuran dari listing bisa -1 (tak diketahui) -> diterima; selain itu harus persis sama (cegah file terpotong).
        if (file.size >= 0L && done != file.size) {
            throw java.io.IOException("Ukuran unduhan ($done) tidak sama dengan ukuran file (${file.size})")
        }
        if (!part.renameTo(target)) throw java.io.IOException("Gagal menyelesaikan file cache")
    }

    fun onNodeCheckboxToggle(paneId: PaneId, nodeId: String) {
        setActivePane(paneId)
        val tree = treeFor(paneId)
        tree.toggleSelection(nodeId)
        syncPane(paneId)
    }

    fun onBreadcrumbClick(paneId: PaneId, segment: BreadcrumbSegment) {
        setActivePane(paneId)
        val tree = treeFor(paneId)
        val targetProviderId = segment.providerId ?: vfsProvider.providerId
        tree.setFocusedTarget(segment.path, targetProviderId)
        val nodeId = tree.nodeId(targetProviderId, segment.path)
        if (!tree.isExpanded(nodeId)) {
            tree.setExpanded(nodeId, true)
            if (!tree.hasLoadedChildren(nodeId)) {
                loadChildren(paneId, targetProviderId, segment.path)
            }
        }
        syncPane(paneId)
        val index = tree.findNodeIndexByPath(segment.path, targetProviderId)
        if (index >= 0) {
            _events.tryEmit(UiEvent.ScrollToNode(paneId, index))
        }
    }

    fun onUpDir(paneId: PaneId = _uiState.value.activePane) {
        val tree = treeFor(paneId)
        val newTarget = tree.navigateUp()
        syncPane(paneId)
        if (newTarget != null) {
            val index = tree.findNodeIndexByPath(newTarget, tree.getFocusedProviderId())
            if (index >= 0) {
                _events.tryEmit(UiEvent.ScrollToNode(paneId, index))
            }
        }
    }

    fun onSelectAllOrClear(paneId: PaneId = _uiState.value.activePane) {
        val tree = treeFor(paneId)
        tree.toggleSelectAllOrClear()
        syncPane(paneId)
    }

    fun onCollapseAll(paneId: PaneId = _uiState.value.activePane) {
        treeFor(paneId).collapseAll()
        syncPane(paneId)
    }

    fun onRefresh(paneId: PaneId = _uiState.value.activePane) {
        if (!_uiState.value.hasStoragePermission && treeFor(paneId).getServerRoots().isEmpty()) {
            _events.tryEmit(UiEvent.ShowSnackbar("Izin akses penyimpanan belum diberikan"))
            return
        }
        viewModelScope.launch(mainDispatcher) {
            refreshPaneInternal(paneId)
        }
    }

    fun onRefreshBoth() {
        if (!_uiState.value.hasStoragePermission &&
            leftTree.getServerRoots().isEmpty() &&
            rightTree.getServerRoots().isEmpty()
        ) {
            _events.tryEmit(UiEvent.ShowSnackbar("Izin akses penyimpanan belum diberikan"))
            return
        }
        viewModelScope.launch(mainDispatcher) {
            refreshPaneInternal(PaneId.LEFT)
            refreshPaneInternal(PaneId.RIGHT)
        }
    }

    fun onAboutClick() {
        _events.tryEmit(
            UiEvent.ShowSnackbar("KangFileX Phase 2: copy, move, rename, delete aktif")
        )
    }

    fun onCopyClick() {
        enqueuePaneTransfer(TransferOperation.COPY)
    }

    fun onMoveClick() {
        enqueuePaneTransfer(TransferOperation.MOVE)
    }

    fun onPasteClick() {
        val clipboard = _uiState.value.clipboard
        if (clipboard == null || clipboard.items.isEmpty()) {
            _events.tryEmit(UiEvent.ShowSnackbar("Clipboard kosong"))
            return
        }
        val destTree = treeFor(_uiState.value.activePane)
        val destDirPath = destTree.getFocusedPath()
        if (destDirPath.isNullOrBlank()) {
            _events.tryEmit(UiEvent.ShowSnackbar("Pilih folder tujuan dulu"))
            return
        }
        val destProviderId = destTree.getFocusedProviderId()
        val operation = when (clipboard.operation) {
            ClipboardOperation.COPY -> TransferOperation.COPY
            ClipboardOperation.CUT -> TransferOperation.MOVE
        }
        val groupedBySource = clipboard.items.groupBy { it.providerId }
        for ((_, items) in groupedBySource) {
            val request = TransferRequest(
                jobId = UUID.randomUUID().toString(),
                operation = operation,
                sources = items,
                destDirPath = destDirPath,
                destProviderId = destProviderId
            )
            transferQueueManager.enqueue(request)
        }
        if (clipboard.operation == ClipboardOperation.CUT) {
            _uiState.update { it.copy(clipboard = null) }
        }
        startTransferService()
        _events.tryEmit(UiEvent.ShowSnackbar("Transfer dimulai"))
    }

    fun onTransferMinimize() {
        transferQueueManager.setProgressDialogVisible(false)
    }

    fun onTransferShowProgress() {
        transferQueueManager.setProgressDialogVisible(true)
    }

    fun onTransferDetailOpen(jobId: String) {
        transferDetailJob?.cancel()
        val inMemory = storedReports.value.firstOrNull { it.jobId == jobId }
        if (inMemory != null) {
            _transferDetail.value = inMemory
            return
        }
        // ViewModel baru (Activity/proses mati): baca laporan yang dipersist queue manager.
        transferDetailJob = viewModelScope.launch(mainDispatcher) {
            val stored = withContext(ioDispatcher) { transferQueueManager.findStoredReport(jobId) }
            // State, bukan event: saat cold start belum ada collector snackbar.
            _transferDetail.value = stored ?: TransferReport(
                jobId = jobId,
                title = DETAIL_UNAVAILABLE_MESSAGE,
                summary = DETAIL_UNAVAILABLE_MESSAGE,
                items = emptyList()
            )
        }
    }

    fun onTransferDetailDismiss() {
        transferDetailJob?.cancel()
        _transferDetail.value = null
    }

    fun onTransferCancel() {
        transferQueueManager.cancelActive()
    }

    fun onResolveConflict(decision: ConflictDecision) {
        transferQueueManager.resolveConflict(decision)
    }

    fun onNewFolderClick() {
        val tree = treeFor(_uiState.value.activePane)
        val focusedPath = tree.getFocusedPath()
        if (focusedPath == null) {
            _events.tryEmit(UiEvent.ShowSnackbar("Pilih folder tujuan dulu"))
            return
        }
        _uiState.update {
            it.copy(
                fileOpDialog = FileOpDialogState.NewFolder(
                    parentPath = focusedPath,
                    providerId = tree.getFocusedProviderId()
                )
            )
        }
    }

    fun onNewFolderConfirm(name: String) {
        val dialog = _uiState.value.fileOpDialog as? FileOpDialogState.NewFolder ?: return
        val validationError = FileNameValidator.validate(name)
        if (validationError != null) {
            _uiState.update { it.copy(fileOpDialog = dialog.copy(error = validationError)) }
            return
        }

        val targetProviderId = dialog.providerId ?: vfsProvider.providerId
        val provider = providerFor(targetProviderId)
        if (provider == null) {
            _uiState.update { it.copy(fileOpDialog = dialog.copy(error = "Server tidak terhubung")) }
            return
        }

        val trimmedName = name.trim()
        val targetPath = joinPath(dialog.parentPath, trimmedName)

        viewModelScope.launch(mainDispatcher) {
            val alreadyExists = withContext(ioDispatcher) { provider.exists(targetPath) }
            if (alreadyExists) {
                _uiState.update {
                    it.copy(fileOpDialog = dialog.copy(error = "Folder '$trimmedName' sudah ada"))
                }
                return@launch
            }

            val result = withContext(ioDispatcher) { provider.createDirectory(targetPath) }
            result.fold(
                onSuccess = {
                    _uiState.update { it.copy(fileOpDialog = null) }
                    _events.tryEmit(UiEvent.ShowSnackbar("Folder '$trimmedName' berhasil dibuat"))
                    refreshBothPanesInternal()
                },
                onFailure = { error ->
                    val message = error.message ?: "Gagal membuat folder"
                    _uiState.update { it.copy(fileOpDialog = dialog.copy(error = message)) }
                }
            )
        }
    }

    fun onRenameClick() {
        val selectedFiles = treeFor(_uiState.value.activePane).getSelectedFiles()
        if (selectedFiles.size != 1) {
            _events.tryEmit(UiEvent.ShowSnackbar("Pilih tepat 1 item untuk rename"))
            return
        }
        _uiState.update {
            it.copy(fileOpDialog = FileOpDialogState.Rename(file = selectedFiles.first()))
        }
    }

    fun onRenameConfirm(newName: String) {
        val dialog = _uiState.value.fileOpDialog as? FileOpDialogState.Rename ?: return
        // Tidak diedit = tidak diubah, termasuk nama berspasi di awal/akhir yang akan kena trim.
        if (newName == dialog.file.name) {
            _uiState.update { it.copy(fileOpDialog = null) }
            return
        }
        val validationError = FileNameValidator.validate(newName)
        if (validationError != null) {
            _uiState.update { it.copy(fileOpDialog = dialog.copy(error = validationError)) }
            return
        }

        val trimmedName = newName.trim()
        if (trimmedName == dialog.file.name) {
            _uiState.update { it.copy(fileOpDialog = null) }
            return
        }

        val provider = providerFor(dialog.file.providerId)
        if (provider == null) {
            _uiState.update { it.copy(fileOpDialog = dialog.copy(error = "Server tidak terhubung")) }
            return
        }

        val parentPath = parentPathOf(dialog.file.path)
        val targetPath = joinPath(parentPath, trimmedName)
        val activePane = _uiState.value.activePane
        val isCaseOnlyRename = trimmedName.equals(dialog.file.name, ignoreCase = true)

        viewModelScope.launch(mainDispatcher) {
            if (!isCaseOnlyRename) {
                val alreadyExists = withContext(ioDispatcher) { provider.exists(targetPath) }
                if (alreadyExists) {
                    _uiState.update {
                        it.copy(fileOpDialog = dialog.copy(error = "'$trimmedName' sudah ada"))
                    }
                    return@launch
                }
            }

            val result = withContext(ioDispatcher) {
                provider.rename(dialog.file.path, targetPath)
            }
            result.fold(
                onSuccess = {
                    _uiState.update { it.copy(fileOpDialog = null) }
                    treeFor(activePane).clearSelection()
                    refreshBothPanesInternal()
                    _events.tryEmit(UiEvent.ShowSnackbar("Berhasil diubah menjadi '${DisplayNames.safe(trimmedName)}'"))
                },
                onFailure = { error ->
                    val message = error.message ?: "Gagal mengubah nama"
                    _uiState.update { it.copy(fileOpDialog = dialog.copy(error = message)) }
                }
            )
        }
    }

    fun onDeleteClick() {
        val selectedFiles = treeFor(_uiState.value.activePane).getSelectedFiles()
        if (selectedFiles.isEmpty()) {
            _events.tryEmit(UiEvent.ShowSnackbar("Pilih minimal 1 item untuk dihapus"))
            return
        }
        _uiState.update {
            it.copy(
                fileOpDialog = FileOpDialogState.DeleteConfirm(
                    items = selectedFiles,
                    hasDirectories = selectedFiles.any { file -> file.isDirectory },
                    smbRecursiveWarning = selectedFiles.any { file ->
                        file.isDirectory &&
                            providerRegistry?.findProvider(file.providerId) is com.wantox86.kangfilex.data.smb.SmbVfsProvider
                    }
                )
            )
        }
    }

    fun onDeleteConfirm() {
        val dialog = _uiState.value.fileOpDialog as? FileOpDialogState.DeleteConfirm ?: return
        val activePane = _uiState.value.activePane

        viewModelScope.launch(mainDispatcher) {
            var deletedCount = 0
            var failedCount = 0
            var firstFailureReason: String? = null
            for (item in dialog.items) {
                val provider = providerFor(item.providerId)
                if (provider == null) {
                    failedCount++
                    continue
                }
                val result = withContext(ioDispatcher) {
                    provider.delete(item.path, recursive = item.isDirectory)
                }
                if (result.isSuccess) {
                    deletedCount++
                } else {
                    failedCount++
                    if (firstFailureReason == null) {
                        // Alasan singkat dari galat provider/planner (mis. alias folder SMB ditolak), tersanitasi.
                        firstFailureReason = result.exceptionOrNull()?.message
                            ?.let { com.wantox86.kangfilex.domain.transfer.TransferFailureMessages.sanitize(it) }
                            ?.let { com.wantox86.kangfilex.domain.transfer.TransferFailureMessages.truncate(it, MAX_DELETE_REASON_CHARS) }
                            ?.takeIf { it.isNotBlank() }
                    }
                }
            }
            _uiState.update { it.copy(fileOpDialog = null) }
            treeFor(activePane).clearSelection()
            refreshBothPanesInternal()
            val message = if (failedCount == 0) {
                "$deletedCount item dihapus"
            } else {
                "$deletedCount dihapus, $failedCount gagal" + (firstFailureReason?.let { ": $it" } ?: "")
            }
            _events.tryEmit(UiEvent.ShowSnackbar(message))
        }
    }

    fun onFileOpDialogDismiss() {
        _uiState.update { it.copy(fileOpDialog = null) }
    }

    fun onClipClick() {
        val selectedFiles = treeFor(_uiState.value.activePane).getSelectedFiles()
        if (selectedFiles.isEmpty()) {
            _events.tryEmit(UiEvent.ShowSnackbar("Pilih minimal 1 item untuk disalin ke clipboard"))
            return
        }
        _uiState.update {
            it.copy(
                clipboard = ClipboardState(
                    items = selectedFiles,
                    sourceProviderId = selectedFiles.first().providerId,
                    operation = ClipboardOperation.COPY
                )
            )
        }
        _events.tryEmit(UiEvent.ShowSnackbar("${selectedFiles.size} item disalin ke clipboard"))
    }

    fun onClearClipboard() {
        _uiState.update { it.copy(clipboard = null) }
    }

    fun onNetworkSectionClick(section: RootNetworkSection) {
        _events.tryEmit(
            UiEvent.ShowSnackbar("${section.title} akan diaktifkan di ${section.targetPhase}")
        )
    }

    /** UI memberi tahu apakah ia sedang tampil (bisa bertanya TOFU). Tanpa UI, host key baru ditolak (fail-closed). */
    fun setHostKeyUiAttached(attached: Boolean, recreating: Boolean = false) {
        hostKeyCoordinator?.setUiAttached(attached, recreating)
    }

    fun onHostKeyDecision(id: Long, decision: HostKeyDecision) {
        hostKeyCoordinator?.resolve(id, decision)
    }

    fun onKnownHostsClick() {
        _uiState.update { it.copy(knownHostsOpen = true) }
    }

    fun onKnownHostsDismiss() {
        _uiState.update { it.copy(knownHostsOpen = false) }
    }

    fun onKnownHostDelete(host: KnownHost) {
        val store = knownHostStore ?: return
        viewModelScope.launch(mainDispatcher) {
            try {
                withContext(ioDispatcher) { store.remove(host.host, host.port, host.keyType) }
                // Kepercayaan dicabut: putuskan sesi SFTP hidup ke host:port itu agar tak terus dipakai.
                _uiState.value.servers
                    .filter { item ->
                        item.status == ServerConnectionStatus.CONNECTED &&
                            item.config.protocol == ProtocolType.SFTP &&
                            item.config.port == host.port &&
                            HostNames.toAscii(item.config.host)?.lowercase() == host.host
                    }
                    .forEach { dropServerSession(it.config.id) }
                _events.tryEmit(UiEvent.ShowSnackbar("Host ${host.host}:${host.port} dihapus dari known hosts"))
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _events.tryEmit(UiEvent.ShowSnackbar("Gagal menghapus known host"))
            }
        }
    }

    fun onAddServerClick(section: RootNetworkSection) {
        onServerTestClear()
        resetSmbDiscovery()
        _uiState.update { it.copy(serverForm = ServerFormState(section)) }
    }

    fun onEditServerClick(serverId: String) {
        val config = _uiState.value.servers.firstOrNull { it.config.id == serverId }?.config
        if (config == null) {
            _events.tryEmit(UiEvent.ShowSnackbar("Server tidak ditemukan"))
            return
        }
        val section = RootNetworkSection.entries.first { it.matches(config.protocol) }
        onServerTestClear()
        resetSmbDiscovery()
        _uiState.update { it.copy(serverForm = ServerFormState(section, config)) }
    }

    fun onServerFormDismiss() {
        onServerTestClear()
        resetSmbDiscovery()
        _uiState.update { it.copy(serverForm = null) }
    }

    fun onServerDeleteRequested(serverId: String) {
        _uiState.update { state ->
            if (state.servers.none { it.config.id == serverId }) {
                state
            } else {
                state.copy(pendingServerAction = PendingServerAction(serverId, ServerActionKind.DELETE))
            }
        }
    }

    fun onServerDisconnectRequested(serverId: String) {
        if (isServerInUseByTransfer(serverId)) {
            _uiState.update {
                it.copy(pendingServerAction = PendingServerAction(serverId, ServerActionKind.DISCONNECT))
            }
        } else {
            onServerDisconnect(serverId)
        }
    }

    fun onServerEditRequested(serverId: String) {
        if (isServerInUseByTransfer(serverId)) {
            _uiState.update {
                it.copy(pendingServerAction = PendingServerAction(serverId, ServerActionKind.EDIT))
            }
        } else {
            onEditServerClick(serverId)
        }
    }

    fun onServerActionConfirm() {
        val pending = _uiState.value.pendingServerAction ?: return
        _uiState.update { it.copy(pendingServerAction = null) }
        when (pending.kind) {
            ServerActionKind.DELETE -> deleteServer(pending.serverId)
            ServerActionKind.DISCONNECT -> onServerDisconnect(pending.serverId)
            ServerActionKind.EDIT -> onEditServerClick(pending.serverId)
        }
    }

    fun onServerActionDismiss() {
        _uiState.update { it.copy(pendingServerAction = null) }
    }

    /**
     * Menjalankan Test Connection di scope ViewModel: rotasi/recreate activity tidak membatalkannya dan hasilnya
     * tetap tersedia lewat [serverTest]. Dibatalkan bila form ditutup, diganti, atau disimpan.
     */
    fun onServerTestRequested(config: ServerConfig, password: String?) {
        serverTestJob?.cancel()
        _serverTest.value = ServerTestState(running = true)
        serverTestJob = viewModelScope.launch(mainDispatcher) {
            val result = try {
                testServerConnection(config, password)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Pesan generik: jangan bocorkan detail exception (bisa memuat host/secret).
                ServerTestResult.Failure(ConnectionErrorKind.UNKNOWN, "Gagal terhubung ke server")
            }
            ensureActive()
            _serverTest.value = ServerTestState(result = result)
        }
    }

    /**
     * Membuang hasil tes dan membatalkan tes yang masih jalan (field form berubah, form ditutup/diganti), supaya
     * hasil konfigurasi lama tidak pernah muncul.
     */
    fun onServerTestClear() {
        serverTestJob?.cancel()
        serverTestJob = null
        _serverTest.value = ServerTestState()
    }

    // ---- KF-39: scan jaringan dan daftar share SMB ----

    fun onSmbScanRequested() {
        val discovery = smbDiscovery ?: return
        smbScanJob?.cancel()
        _smbScan.value = SmbScanState(running = true)
        smbScanJob = viewModelScope.launch(mainDispatcher) {
            // Nama bisa datang lebih dulu daripada hasil probe (mDNS), jadi ditampung terpisah.
            val names = HashMap<String, String>()
            var message: String? = null
            try {
                discovery.scan().collect { event ->
                    ensureActive()
                    when (event) {
                        is SmbScanEvent.Progress ->
                            _smbScan.update { it.copy(scanned = event.scanned, total = event.total) }
                        is SmbScanEvent.Found -> _smbScan.update { state ->
                            val server = DiscoveredSmbServer(event.address, names[event.address])
                            state.copy(
                                servers = sortByAddress(
                                    state.servers.filterNot { it.address == event.address } + server
                                )
                            )
                        }
                        is SmbScanEvent.Named -> {
                            // Nama pertama yang menang supaya daftar tidak berkedip antar sumber.
                            val name = names.getOrPut(event.address) { event.name }
                            _smbScan.update { state ->
                                state.copy(
                                    servers = state.servers.map {
                                        if (it.address == event.address) it.copy(name = name) else it
                                    }
                                )
                            }
                        }
                        SmbScanEvent.NoLan -> message = SMB_SCAN_NO_LAN_MESSAGE
                        SmbScanEvent.NoHosts -> message = SMB_SCAN_NO_HOSTS_MESSAGE
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SmbScanBindException) {
                message = SMB_SCAN_BIND_MESSAGE
            } catch (_: Exception) {
                message = SMB_SCAN_FAILED_MESSAGE
            }
            ensureActive()
            _smbScan.update {
                it.copy(
                    running = false,
                    message = message ?: SMB_SCAN_EMPTY_MESSAGE.takeIf { _ -> it.servers.isEmpty() }
                )
            }
        }
    }

    /** Menghentikan scan; server yang sudah ditemukan tetap ditampilkan. */
    fun onSmbScanCancel() {
        smbScanJob?.cancel()
        smbScanJob = null
        _smbScan.update { it.copy(running = false) }
    }

    /**
     * Mengambil daftar share untuk [config]. Secret hanya diteruskan ke [SmbShareLister] dan tidak disimpan di
     * state. Password tersimpan hanya dipakai bila endpoint masih sama ([ServerRepository.requiresSecretRetype]).
     */
    fun onSmbSharesRequested(config: ServerConfig, password: String?) {
        val lister = smbShareLister ?: return
        smbSharesJob?.cancel()
        _smbShares.value = SmbShareListState(running = true)
        smbSharesJob = viewModelScope.launch(mainDispatcher) {
            val state = try {
                val retype = withContext(ioDispatcher) {
                    serverRepository?.requiresSecretRetype(config, password) == true
                }
                // Username kosong = guest: tidak ada secret yang dikirim, jadi boleh lanjut tanpa secret.
                if (retype && !config.username.isNullOrBlank()) {
                    SmbShareListState(message = SMB_SHARES_RETYPE_PASSWORD_MESSAGE)
                } else {
                    val secret = when {
                        config.anonymous || retype -> null
                        !password.isNullOrBlank() -> password
                        else -> withContext(ioDispatcher) { serverRepository?.getPassword(config.id) }
                    }
                    val shares = lister.listShares(config, secret)
                    SmbShareListState(
                        shares = shares.take(MAX_LISTED_SHARES),
                        message = when {
                            shares.isEmpty() -> SMB_SHARES_EMPTY_MESSAGE
                            shares.size > MAX_LISTED_SHARES ->
                                "Menampilkan $MAX_LISTED_SHARES dari ${shares.size} share. $SMB_SHARES_MANUAL_SUFFIX"
                            else -> null
                        }
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: VfsConnectionException) {
                SmbShareListState(message = "${e.message}. $SMB_SHARES_MANUAL_SUFFIX")
            } catch (_: CredentialUnavailableException) {
                SmbShareListState(message = "Kunci enkripsi tidak bisa dibuka, masukkan ulang password")
            } catch (_: Throwable) {
                SmbShareListState(message = "Gagal mengambil daftar share. $SMB_SHARES_MANUAL_SUFFIX")
            }
            ensureActive()
            _smbShares.value = state
        }
    }

    /** Membuang daftar share (kredensial/host berubah atau dibatalkan). */
    fun onSmbSharesClear() {
        smbSharesJob?.cancel()
        smbSharesJob = null
        _smbShares.value = SmbShareListState()
    }

    private fun resetSmbDiscovery() {
        onSmbScanCancel()
        _smbScan.value = SmbScanState()
        onSmbSharesClear()
    }

    suspend fun testServerConnection(config: ServerConfig, password: String?): ServerTestResult {
        val factory = providerFactory
            ?: return ServerTestResult.Failure(
                kind = ConnectionErrorKind.UNKNOWN,
                message = "Fitur koneksi belum tersedia"
            )
        val secret = when {
            config.anonymous -> null
            !password.isNullOrBlank() -> password
            else -> serverRepository?.let { repo ->
                try {
                    if (withContext(ioDispatcher) { repo.requiresSecretRetype(config, password) }) {
                        return ServerTestResult.Failure(
                            kind = ConnectionErrorKind.CONFIG_INVALID,
                            message = secretRetypeMessage(config),
                            canStillSave = false
                        )
                    }
                    withContext(ioDispatcher) { repo.getPassword(config.id) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: CredentialUnavailableException) {
                    return ServerTestResult.Failure(
                        kind = ConnectionErrorKind.CONFIG_INVALID,
                        message = "Kunci enkripsi tidak bisa dibuka, masukkan ulang password"
                    )
                }
            }
        }
        // SFTP: waktu menunggu konfirmasi TOFU pengguna tidak boleh ikut memicu timeout tes koneksi.
        val timeout = if (config.protocol == ProtocolType.SFTP) SFTP_TEST_TIMEOUT_MILLIS else DEFAULT_TEST_TIMEOUT_MILLIS
        return ServerConnectionTester(factory, ioDispatcher, timeout).test(config, secret)
    }

    fun onServerClick(serverId: String) {
        val registry = providerRegistry ?: return
        if (serverRepository == null) return
        if (registry.isServerConnected(serverId)) {
            focusServerRoot(_uiState.value.activePane, serverId)
        } else {
            onServerConnect(serverId)
        }
    }

    fun onServerConnect(serverId: String) {
        val repo = serverRepository ?: return
        val registry = providerRegistry ?: return
        if (serverId in connectingIds.value) return

        connectingIds.update { it + serverId }
        viewModelScope.launch(mainDispatcher) {
            try {
                val config = withContext(ioDispatcher) { repo.getServer(serverId) }
                if (config == null) {
                    _events.tryEmit(UiEvent.ShowSnackbar("Server tidak ditemukan"))
                    return@launch
                }
                val secret = if (config.anonymous) {
                    null
                } else {
                    try {
                        withContext(ioDispatcher) { repo.getPassword(serverId) }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: CredentialUnavailableException) {
                        _events.tryEmit(
                            UiEvent.ShowSnackbar("Kunci enkripsi tidak bisa dibuka, masukkan ulang password")
                        )
                        return@launch
                    }
                }
                val factory = providerFactory
                val result = if (factory == null) {
                    Result.failure(IllegalStateException("Factory provider tidak tersedia"))
                } else {
                    withContext(ioDispatcher) {
                        registry.connectServer(config, secret, factory)
                    }
                }
                result.fold(
                    onSuccess = {
                        connectingIds.update { it - serverId }
                        rebuildServerState()
                        focusServerRoot(_uiState.value.activePane, serverId)
                        _events.tryEmit(UiEvent.ShowSnackbar("Terhubung ke ${config.label}"))
                    },
                    onFailure = { error ->
                        val rawMessage = error.message?.takeIf { it.isNotBlank() } ?: "Gagal terhubung"
                        val safeMessage = if (!secret.isNullOrEmpty() && rawMessage.contains(secret)) {
                            rawMessage.replace(secret, "***")
                        } else {
                            rawMessage
                        }
                        _events.tryEmit(UiEvent.ShowSnackbar(safeMessage))
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _events.tryEmit(UiEvent.ShowSnackbar("Gagal terhubung"))
            } finally {
                connectingIds.update { it - serverId }
            }
        }
    }

    fun isServerInUseByTransfer(serverId: String): Boolean =
        transferQueueManager.isProviderInUse(serverId)

    fun onServerDisconnect(serverId: String) {
        val repo = serverRepository ?: return
        val registry = providerRegistry ?: return
        viewModelScope.launch(mainDispatcher) {
            try {
                val label = withContext(ioDispatcher) { repo.getServer(serverId)?.label }
                    ?: _uiState.value.servers.firstOrNull { it.config.id == serverId }?.config?.label
                    ?: serverId
                withContext(ioDispatcher) {
                    transferQueueManager.cancelJobsUsing(serverId)
                    registry.disconnectServer(serverId)
                }
                rebuildServerState()
                _events.tryEmit(UiEvent.ShowSnackbar("Terputus dari $label"))
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Pesan generik: jangan bocorkan detail exception (bisa memuat host/secret).
                try {
                    syncServerStatusFromRegistry()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Biarkan state terakhir; snackbar tetap ditampilkan.
                }
                _events.tryEmit(UiEvent.ShowSnackbar("Gagal memutus koneksi server"))
            }
        }
    }

    /** Selaraskan status `connected` + root server dengan registry tanpa menyentuh DB (jalur gagal). */
    private suspend fun syncServerStatusFromRegistry() {
        val registry = providerRegistry ?: return
        rebuildMutex.withLock {
            val connecting = connectingIds.value
            val items = _uiState.value.servers.map { item ->
                val status = when {
                    item.config.id in connecting -> ServerConnectionStatus.CONNECTING
                    registry.isServerConnected(item.config.id) -> ServerConnectionStatus.CONNECTED
                    else -> ServerConnectionStatus.DISCONNECTED
                }
                item.copy(status = status)
            }
            val connectedRoots = items
                .filter { registry.isServerConnected(it.config.id) }
                .map { ServerRootInfo(it.config) }
            _uiState.update { state ->
                val pending = state.pendingServerAction?.takeIf { action ->
                    items.any { it.config.id == action.serverId }
                }
                state.copy(servers = items, pendingServerAction = pending)
            }
            leftTree.setServerRoots(connectedRoots)
            rightTree.setServerRoots(connectedRoots)
            syncBothPanes()
        }
    }

    fun saveServer(config: ServerConfig, password: String?, onSaved: () -> Unit = {}) {
        val repo = serverRepository ?: return
        val registry = providerRegistry ?: return
        viewModelScope.launch(mainDispatcher) {
            try {
                // Diperiksa sebelum memutus koneksi: Simpan yang ditolak tidak boleh berdampak apa pun.
                if (withContext(ioDispatcher) { repo.requiresSecretRetype(config, password) }) {
                    onServerTestClear()
                    _serverTest.value = ServerTestState(saveError = secretRetypeMessage(config))
                    return@launch
                }
                if (registry.isServerConnected(config.id)) {
                    withContext(ioDispatcher) {
                        transferQueueManager.cancelJobsUsing(config.id)
                        registry.disconnectServer(config.id)
                    }
                }
                withContext(ioDispatcher) { repo.save(config, password) }
                rebuildServerState()
                onServerTestClear()
                resetSmbDiscovery()
                _uiState.update { it.copy(serverForm = null) }
                _events.tryEmit(UiEvent.ShowSnackbar("Server '${config.label}' disimpan"))
                onSaved()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: CredentialUnavailableException) {
                _events.tryEmit(
                    UiEvent.ShowSnackbar("Kunci enkripsi tidak bisa dibuka, password tidak bisa disimpan")
                )
            } catch (_: Throwable) {
                _events.tryEmit(UiEvent.ShowSnackbar("Gagal menyimpan server"))
            }
        }
    }

    fun deleteServer(serverId: String) {
        val repo = serverRepository ?: return
        val registry = providerRegistry ?: return
        viewModelScope.launch(mainDispatcher) {
            try {
                val label = withContext(ioDispatcher) { repo.getServer(serverId)?.label }
                    ?: _uiState.value.servers.firstOrNull { it.config.id == serverId }?.config?.label
                if (registry.isServerConnected(serverId)) {
                    withContext(ioDispatcher) {
                        transferQueueManager.cancelJobsUsing(serverId)
                        registry.disconnectServer(serverId)
                    }
                }
                withContext(ioDispatcher) { repo.delete(serverId) }
                rebuildServerState()
                val message = if (label != null) "Server '$label' dihapus" else "Server dihapus"
                _events.tryEmit(UiEvent.ShowSnackbar(message))
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _events.tryEmit(UiEvent.ShowSnackbar("Gagal menghapus server"))
            }
        }
    }

    private fun providerFor(providerId: String): VfsProvider? =
        if (providerId == vfsProvider.providerId) {
            vfsProvider
        } else {
            providerRegistry?.findProvider(providerId)
        }

    private suspend fun rebuildServerState() {
        val repo = serverRepository ?: return
        val registry = providerRegistry ?: return
        rebuildMutex.withLock { rebuildServerStateLocked(repo, registry) }
    }

    private suspend fun rebuildServerStateLocked(repo: ServerRepository, registry: VfsProviderRegistry) {
        val configs = withContext(ioDispatcher) { repo.getServers() }
        val connecting = connectingIds.value
        val items = configs.map { config ->
            val status = when {
                config.id in connecting -> ServerConnectionStatus.CONNECTING
                registry.isServerConnected(config.id) -> ServerConnectionStatus.CONNECTED
                else -> ServerConnectionStatus.DISCONNECTED
            }
            ServerUiItem(config = config, status = status)
        }
        val connectedRoots = configs
            .filter { registry.isServerConnected(it.id) }
            .map(::ServerRootInfo)
        _uiState.update { state ->
            val pending = state.pendingServerAction?.takeIf { action ->
                items.any { it.config.id == action.serverId }
            }
            state.copy(servers = items, pendingServerAction = pending)
        }
        leftTree.setServerRoots(connectedRoots)
        rightTree.setServerRoots(connectedRoots)
        syncBothPanes()
    }

    private fun focusServerRoot(paneId: PaneId, serverId: String) {
        val tree = treeFor(paneId)
        val info = tree.getServerRoots().firstOrNull { it.providerId == serverId } ?: return
        tree.setFocusedTarget(info.rootPath, serverId)
        val rootNodeId = tree.nodeId(serverId, info.rootPath)
        tree.setExpanded(rootNodeId, true)
        if (!tree.hasLoadedChildren(rootNodeId)) {
            loadChildren(paneId, serverId, info.rootPath)
        }
        syncPane(paneId)
        val index = tree.findNodeIndexByPath(info.rootPath, serverId)
        if (index >= 0) {
            _events.tryEmit(UiEvent.ScrollToNode(paneId, index))
        }
    }

    private fun loadInitialStorage() {
        viewModelScope.launch(mainDispatcher) {
            withContext(ioDispatcher) { vfsProvider.connect() }
            val volumes = withContext(ioDispatcher) { storageVolumeProvider.getVolumes() }
            leftTree.setVolumes(volumes)
            rightTree.setVolumes(volumes)

            val primaryRoot = volumes.firstOrNull()?.rootPath
            if (primaryRoot != null) {
                val leftRootId = leftTree.nodeId(vfsProvider.providerId, primaryRoot)
                val rightRootId = rightTree.nodeId(vfsProvider.providerId, primaryRoot)
                leftTree.setFocusedTarget(primaryRoot, vfsProvider.providerId)
                rightTree.setFocusedTarget(primaryRoot, vfsProvider.providerId)
                leftTree.setExpanded(leftRootId, true)
                rightTree.setExpanded(rightRootId, true)
                syncBothPanes()

                loadChildrenInternal(PaneId.LEFT, vfsProvider.providerId, primaryRoot)
                loadChildrenInternal(PaneId.RIGHT, vfsProvider.providerId, primaryRoot)
            } else {
                syncBothPanes()
            }
        }
    }

    private fun enqueuePaneTransfer(operation: TransferOperation) {
        val activePane = _uiState.value.activePane
        val selectedFiles = treeFor(activePane).getSelectedFiles()
        if (selectedFiles.isEmpty()) {
            _events.tryEmit(UiEvent.ShowSnackbar("Pilih item dulu"))
            return
        }
        val destTree = treeFor(activePane.opposite())
        val destDirPath = destTree.getFocusedPath()
        if (destDirPath.isNullOrBlank()) {
            _events.tryEmit(UiEvent.ShowSnackbar("Pilih folder tujuan di pane sebelah"))
            return
        }
        val destProviderId = destTree.getFocusedProviderId()
        val groupedBySource = selectedFiles.groupBy { it.providerId }
        for ((_, items) in groupedBySource) {
            val request = TransferRequest(
                jobId = UUID.randomUUID().toString(),
                operation = operation,
                sources = items,
                destDirPath = destDirPath,
                destProviderId = destProviderId
            )
            transferQueueManager.enqueue(request)
        }
        treeFor(activePane).clearSelection()
        syncPane(activePane)
        startTransferService()
        _events.tryEmit(UiEvent.ShowSnackbar("Transfer dimulai"))
    }

    private suspend fun handleTransferOutcome(outcome: TransferOutcome) {
        leftTree.clearSelection()
        rightTree.clearSelection()
        if (_uiState.value.hasStoragePermission ||
            leftTree.getServerRoots().isNotEmpty() ||
            rightTree.getServerRoots().isNotEmpty()
        ) {
            refreshBothPanesInternal()
        } else {
            syncBothPanes()
        }
        val message = TransferOutcomeTexts.snackbar(outcome)
        val report = TransferOutcomeTexts.report(outcome)
        if (report != null) {
            storeTransferReport(report)
            _events.tryEmit(
                UiEvent.ShowSnackbar(
                    message = message,
                    actionLabel = DETAIL_ACTION_LABEL,
                    detailJobId = report.jobId
                )
            )
        } else {
            _events.tryEmit(UiEvent.ShowSnackbar(message))
        }
    }

    private fun storeTransferReport(report: TransferReport) {
        storedReports.update { current ->
            val withoutDuplicate = current.filterNot { it.jobId == report.jobId }
            val appended = withoutDuplicate + report
            if (appended.size > MAX_STORED_REPORTS) {
                appended.drop(appended.size - MAX_STORED_REPORTS)
            } else {
                appended
            }
        }
    }

    private suspend fun refreshBothPanesInternal() {
        refreshPaneInternal(PaneId.LEFT)
        refreshPaneInternal(PaneId.RIGHT)
    }

    private fun joinPath(parent: String, childName: String): String {
        val normalizedParent = if (parent == "/") "" else parent.trimEnd('/')
        return "$normalizedParent/$childName"
    }

    private fun parentPathOf(path: String): String {
        val normalized = if (path == "/") "/" else path.trimEnd('/')
        val lastSlash = normalized.lastIndexOf('/')
        return when {
            lastSlash < 0 -> ""
            lastSlash == 0 -> "/"
            else -> normalized.substring(0, lastSlash)
        }
    }

    private suspend fun refreshPaneInternal(paneId: PaneId) {
        val tree = treeFor(paneId)
        val hasPermission = _uiState.value.hasStoragePermission
        val volumes = withContext(ioDispatcher) { storageVolumeProvider.getVolumes() }
        tree.setVolumes(volumes)
        tree.invalidateCollapsedChildren()
        updatePane(paneId) { it.copy(isLoading = true, errorMessage = null) }

        val expandedNodes = tree.getExpandedNodes()
        if (expandedNodes.isEmpty()) {
            if (hasPermission) {
                val rootPath = volumes.firstOrNull()?.rootPath
                if (rootPath != null) {
                    val rootId = tree.nodeId(vfsProvider.providerId, rootPath)
                    tree.setExpanded(rootId, true)
                    loadChildrenInternal(paneId, vfsProvider.providerId, rootPath)
                }
            }
        } else {
            for ((nodeProviderId, path) in expandedNodes) {
                if (nodeProviderId == vfsProvider.providerId && !hasPermission) {
                    continue
                }
                if (providerFor(nodeProviderId) == null) {
                    tree.collapse(tree.nodeId(nodeProviderId, path))
                    continue
                }
                loadChildrenInternal(paneId, nodeProviderId, path)
            }
        }

        val focusedPath = tree.getFocusedPath()
        val focusedProviderId = tree.getFocusedProviderId()
        if (focusedPath != null) {
            val focusedId = tree.nodeId(focusedProviderId, focusedPath)
            if (!tree.isExpanded(focusedId) && tree.hasLoadedChildren(focusedId)) {
                if (providerFor(focusedProviderId) != null &&
                    (focusedProviderId != vfsProvider.providerId || hasPermission)
                ) {
                    loadChildrenInternal(paneId, focusedProviderId, focusedPath)
                }
            }
        }

        updatePane(paneId) { it.copy(isLoading = false) }
        syncPane(paneId)
    }

    private fun loadChildren(paneId: PaneId, providerId: String, path: String) {
        viewModelScope.launch(mainDispatcher) {
            loadChildrenInternal(paneId, providerId, path)
        }
    }

    private suspend fun loadChildrenInternal(paneId: PaneId, providerId: String, path: String) {
        val tree = treeFor(paneId)
        val nodeId = tree.nodeId(providerId, path)
        val provider = providerFor(providerId)
        if (provider == null) {
            tree.setLoading(nodeId, false)
            tree.collapse(nodeId)
            val message = "Server tidak terhubung"
            updatePane(paneId) { it.copy(errorMessage = message) }
            syncPane(paneId)
            _events.tryEmit(UiEvent.ShowSnackbar(message))
            return
        }

        tree.setLoading(nodeId, true)
        syncPane(paneId)

        val result = withContext(ioDispatcher) { provider.listFiles(path) }
        result.fold(
            onSuccess = { files ->
                tree.setChildren(nodeId, files)
                updatePane(paneId) { it.copy(errorMessage = null) }
                syncPane(paneId)
                startChildCounts(paneId, nodeId, provider, files)
            },
            onFailure = { error ->
                tree.setLoading(nodeId, false)
                tree.collapse(nodeId)
                val message = error.message ?: "Gagal membaca folder"
                updatePane(paneId) { it.copy(errorMessage = message) }
                syncPane(paneId)
                _events.tryEmit(UiEvent.ShowSnackbar(message))
                // Host key ditolak/berubah/tak terverifikasi atau auth gagal saat reconnect: sesi tak lagi tepercaya,
                // jangan biarkan badge 'Terhubung' + isi cache terlihat seolah masih valid.
                if (error is VfsConnectionException && error.kind in SESSION_INVALIDATING_KINDS) {
                    dropServerSession(providerId)
                }
            }
        )
    }

    private val childCountJobs = HashMap<String, Job>()

    /** Sumber waktu monotonik (ms) untuk throttle sinkronisasi hitungan anak; bisa diganti pada tes. */
    internal var childCountClockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    private fun resumeChildCounts(paneId: PaneId, providerId: String, nodeId: String) {
        if (childCountJobs["$paneId|$nodeId"]?.isActive == true) return
        val provider = providerFor(providerId) ?: return
        val cached = treeFor(paneId).cachedChildren(nodeId) ?: return
        startChildCounts(paneId, nodeId, provider, cached)
    }

    /**
     * Hitungan anak subfolder dimuat menyusul (lazy) setelah listing tampil: batch kecil, konkurensi terbatas,
     * dibatalkan saat folder dimuat ulang/ditutup/berganti (cache anak dibuang). Provider tanpa dukungan
     * ([VfsProvider.countChildren] == null) tak mengubah apa pun; UI menampilkan placeholder "Folder".
     */
    private fun startChildCounts(paneId: PaneId, nodeId: String, provider: VfsProvider, files: List<VfsFile>) {
        val key = "$paneId|$nodeId"
        childCountJobs.remove(key)?.cancel()
        // Provider tanpa dukungan hitungan (SFTP/FTP/SMB): jangan jalankan job sia-sia (N listing/permintaan jaringan).
        if (!provider.supportsChildCounts) return
        val targets = files
            .filter { it.isDirectory && !it.isSymlink && it.childDirCount == null }
            .map { it.path }
        if (targets.isEmpty()) return
        val tree = treeFor(paneId)
        childCountJobs[key] = viewModelScope.launch(mainDispatcher) {
            val gate = Semaphore(CHILD_COUNT_CONCURRENCY)
            // syncPane = flatten penuh pohon; pada ribuan subfolder jangan dijalankan tiap batch (32).
            // Disinkronkan paling cepat tiap CHILD_COUNT_SYNC_MIN_INTERVAL_MS, dan SELALU di-flush di akhir.
            var dirty = false
            var lastSyncMs = Long.MIN_VALUE
            try {
                for (chunk in targets.chunked(CHILD_COUNT_BATCH)) {
                    val results = coroutineScope {
                        chunk.map { path ->
                            async {
                                gate.withPermit {
                                    val counts = try {
                                        withContext(ioDispatcher) { provider.countChildren(path) }
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Throwable) {
                                        null
                                    }
                                    if (counts != null) path to counts else null
                                }
                            }
                        }.awaitAll()
                    }
                    val found = results.filterNotNull().toMap()
                    if (!tree.applyChildCounts(nodeId, found)) return@launch
                    if (found.isNotEmpty()) dirty = true
                    val now = childCountClockMs()
                    if (dirty && (lastSyncMs == Long.MIN_VALUE || now - lastSyncMs >= CHILD_COUNT_SYNC_MIN_INTERVAL_MS)) {
                        syncPane(paneId)
                        lastSyncMs = now
                        dirty = false
                    }
                }
                if (dirty) syncPane(paneId)
            } finally {
                if (childCountJobs[key] === coroutineContext[Job]) childCountJobs.remove(key)
            }
        }
    }

    private suspend fun dropServerSession(serverId: String) {
        val registry = providerRegistry ?: return
        if (serverId == vfsProvider.providerId) return
        try {
            withContext(ioDispatcher) {
                transferQueueManager.cancelJobsUsing(serverId)
                registry.disconnectServer(serverId)
            }
            rebuildServerState()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best effort; status disinkronkan lagi pada rebuild berikutnya.
        }
    }

    private fun treeFor(paneId: PaneId): TreeStateManager = when (paneId) {
        PaneId.LEFT -> leftTree
        PaneId.RIGHT -> rightTree
    }

    private fun syncBothPanes() {
        syncPane(PaneId.LEFT)
        syncPane(PaneId.RIGHT)
    }

    private fun syncPane(paneId: PaneId) {
        val tree = treeFor(paneId)
        val focusedPath = tree.getFocusedPath()
        val focusedProviderId = tree.getFocusedProviderId()
        val focusedDisplayUri = tree.getFocusedDisplayUri()
        val activeVolume = tree.activeVolumeForFocus()
        val flattened = tree.flatten()
        val breadcrumbs = tree.buildBreadcrumbs()
        val selected = tree.getSelectedIds()
        val childCount = tree.getFocusedDirChildCount()
        val allSelected = tree.isAllSelectedInFocusedDir()
        val clearActionMode = tree.isClearActionMode()

        updatePane(paneId) { current ->
            current.copy(
                storageVolumes = tree.getVolumes(),
                activeVolume = activeVolume,
                focusedPath = focusedPath,
                focusedProviderId = focusedProviderId,
                focusedDisplayUri = focusedDisplayUri,
                breadcrumbs = breadcrumbs,
                nodes = flattened,
                selectedIds = selected,
                focusedDirChildCount = childCount,
                isAllInFocusedDirSelected = allSelected,
                isClearActionMode = clearActionMode
            )
        }
    }

    private fun updatePane(paneId: PaneId, transform: (PaneUiState) -> PaneUiState) {
        _uiState.update { state ->
            when (paneId) {
                PaneId.LEFT -> state.copy(leftPane = transform(state.leftPane))
                PaneId.RIGHT -> state.copy(rightPane = transform(state.rightPane))
            }
        }
    }

    class Factory(
        private val storageVolumeProvider: StorageVolumeProvider,
        private val vfsProvider: VfsProvider = LocalVfsProvider(),
        private val transferQueueManager: TransferQueueManager = TransferQueueManager.getInstance(),
        private val startTransferService: () -> Unit = {},
        private val providerRegistry: VfsProviderRegistry? = null,
        private val serverRepository: ServerRepository? = null,
        private val providerFactory: VfsProviderFactory? = null,
        private val hostKeyCoordinator: HostKeyPromptCoordinator? = null,
        private val knownHostStore: KnownHostStore? = null,
        private val openCache: OpenCache? = null,
        private val primaryStorageRoot: String? = null,
        private val mimeLookup: (String) -> String? = { null },
        private val smbDiscovery: SmbDiscovery? = null,
        private val smbShareLister: SmbShareLister? = null,
        private val streamGateway: StreamGateway? = null,
        private val onStreamStarting: () -> Unit = {}
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DualPaneViewModel(
                vfsProvider = vfsProvider,
                storageVolumeProvider = storageVolumeProvider,
                transferQueueManager = transferQueueManager,
                startTransferService = startTransferService,
                providerRegistry = providerRegistry,
                serverRepository = serverRepository,
                providerFactory = providerFactory,
                hostKeyCoordinator = hostKeyCoordinator,
                knownHostStore = knownHostStore,
                openCache = openCache,
                primaryStorageRoot = primaryStorageRoot,
                mimeLookup = mimeLookup,
                smbDiscovery = smbDiscovery,
                smbShareLister = smbShareLister,
                streamGateway = streamGateway,
                onStreamStarting = onStreamStarting
            ) as T
        }
    }

    companion object {
        const val MAX_STORED_REPORTS = 20
        internal const val DETAIL_UNAVAILABLE_MESSAGE = "Detail sudah tidak tersedia"
        private const val OPEN_PROGRESS_INTERVAL_NANOS = 150_000_000L
        internal const val MAX_DELETE_REASON_CHARS = 150
        internal const val MAX_LISTED_SHARES = 200
        private const val CHILD_COUNT_CONCURRENCY = 4
        private const val CHILD_COUNT_BATCH = 32
        internal const val CHILD_COUNT_SYNC_MIN_INTERVAL_MS = 200L
        private const val DEFAULT_TEST_TIMEOUT_MILLIS = 25_000L
        // 90 s jendela konfirmasi TOFU + 30 s koneksi/auth + margin.
        // Harus > TofuHostKeyRepository.PROMPT_TIMEOUT_MILLIS (90 s) + connect + listing.
        private const val SFTP_TEST_TIMEOUT_MILLIS = 150_000L
        private val SESSION_INVALIDATING_KINDS = setOf(
            ConnectionErrorKind.HOST_KEY_CHANGED,
            ConnectionErrorKind.HOST_KEY_REJECTED,
            ConnectionErrorKind.HOST_KEY_UNVERIFIED,
            ConnectionErrorKind.AUTH_FAILED
        )
        private const val DETAIL_ACTION_LABEL = "Detail"
    }
}
