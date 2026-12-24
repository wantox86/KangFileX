package com.wantox86.kangfilex.data.transfer

import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.di.AppContainer
import com.wantox86.kangfilex.domain.transfer.ConflictDecision
import com.wantox86.kangfilex.domain.transfer.ConflictInfo
import com.wantox86.kangfilex.domain.transfer.TransferEngine
import com.wantox86.kangfilex.domain.transfer.TransferException
import com.wantox86.kangfilex.domain.transfer.TransferFailureMessages
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferProgress
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.transfer.TransferResult
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class TransferJobUi(
    val jobId: String,
    val operation: TransferOperation,
    val progress: TransferProgress?
)

sealed interface TransferOutcome {
    val jobId: String

    data class Completed(
        override val jobId: String,
        val operation: TransferOperation,
        val result: TransferResult
    ) : TransferOutcome

    data class Failed(
        override val jobId: String,
        val message: String,
        val leftoverPartials: List<String> = emptyList()
    ) : TransferOutcome

    data class Cancelled(
        override val jobId: String,
        val leftoverPartials: List<String> = emptyList()
    ) : TransferOutcome
}

data class TransferUiState(
    val activeJob: TransferJobUi? = null,
    val queuedCount: Int = 0,
    val pendingConflict: ConflictInfo? = null,
    val isProgressDialogVisible: Boolean = false
) {
    val isBusy: Boolean get() = activeJob != null || queuedCount > 0
}

class TransferQueueManager(
    private val vfsProvider: VfsProvider,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val engineBufferSize: Int = TransferEngine.DEFAULT_BUFFER_SIZE,
    /**
     * Resolver provider berdasarkan providerId (mis. dari [com.wantox86.kangfilex.domain.vfs.VfsProviderRegistry]).
     * Bila null, semua job memakai [vfsProvider] (perilaku Phase 2 / satu provider).
     */
    private val providerResolver: ((String) -> VfsProvider?)? = null,
    /** Laporan Detail dipersist di sini sebelum outcome diumumkan ke notifikasi/UI. */
    private val reportStore: TransferReportStore? = null
) {

    private val lock = Any()
    private val queue = ArrayDeque<TransferRequest>()

    private var workerJob: Job? = null
    private var activeExecutionJob: Job? = null
    // ID job yang sedang dijalankan worker (di-set saat poll non-null, di-reset setelah job selesai).
    private var activeJobId: String? = null
    // Request job yang sedang aktif agar dapat memeriksa keterkaitan provider saat disconnect.
    private var activeRequest: TransferRequest? = null
    // Sinyal selesai eksekusi job aktif (termasuk cleanup NonCancellable) untuk ditunggu oleh cancelJobsUsing.
    private var activeJobDone: CompletableDeferred<Unit>? = null
    // ID job yang menjadi target pembatalan, agar batal untuk job lama tidak mengenai job berikutnya.
    private var cancelRequestedJobId: String? = null
    // True pada celah antar-job (setelah satu job selesai hingga worker poll job berikutnya).
    private var betweenJobs: Boolean = false
    private var pendingConflictDeferred: CompletableDeferred<ConflictDecision>? = null

    private val _state = MutableStateFlow(TransferUiState())
    val state: StateFlow<TransferUiState> = _state.asStateFlow()

    private val _providersInUse = MutableStateFlow<Set<String>>(emptySet())
    val providersInUse: StateFlow<Set<String>> = _providersInUse.asStateFlow()

    private val _outcomes = MutableSharedFlow<TransferOutcome>(
        replay = 0,
        extraBufferCapacity = 32
    )
    val outcomes: SharedFlow<TransferOutcome> = _outcomes.asSharedFlow()

    private val _notificationOutcomes = Channel<TransferOutcome>(Channel.UNLIMITED)
    private val outcomeSignal = Channel<Unit>(Channel.CONFLATED)

    /**
     * Aliran outcome khusus untuk SATU konsumen (service notifikasi).
     * Setiap outcome dibuffer di channel sampai diambil sehingga tidak hilang sebelum
     * collector terpasang atau saat service berhenti. Untuk UI tetap gunakan [outcomes].
     */
    val notificationOutcomes: Flow<TransferOutcome>
        get() = _notificationOutcomes.receiveAsFlow()

    /**
     * Sinyal conflated setiap kali outcome baru masuk ke antrean notifikasi.
     * Konsumen cukup memanggil [pollNotificationOutcome] secara sinkron sehingga outcome
     * tidak pernah hilang bila coroutine dibatalkan di antara receive dan pemrosesan.
     */
    val outcomeSignals: Flow<Unit>
        get() = outcomeSignal.receiveAsFlow()

    /**
     * Mengambil satu outcome notifikasi yang dibuffer tanpa menangguhkan coroutine, atau `null`
     * jika kosong. Dikonsumsi oleh SATU konsumen (service); untuk UI tetap gunakan [outcomes].
     */
    fun pollNotificationOutcome(): TransferOutcome? = _notificationOutcomes.tryReceive().getOrNull()

    fun enqueue(request: TransferRequest) {
        synchronized(lock) {
            queue.addLast(request)
            publishProvidersInUseLocked()
            val shouldStartWorker = workerJob == null || workerJob?.isActive != true
            _state.update { current ->
                current.copy(queuedCount = queue.size)
            }
            if (shouldStartWorker) {
                betweenJobs = false
                workerJob = scope.launch {
                    processQueue()
                }
            }
        }
    }

    fun cancelActive() {
        val jobToCancel: Job?
        val conflictToCancel: CompletableDeferred<ConflictDecision>?
        synchronized(lock) {
            // Target pembatalan adalah job aktif saat ini, atau job terdepan di antrean
            // jika worker belum sempat poll (bukan saat idle maupun celah antar-job).
            val target = activeJobId ?: (if (!betweenJobs) queue.firstOrNull()?.jobId else null)
            if (target == null) {
                return
            }
            cancelRequestedJobId = target
            if (activeJobId == target) {
                jobToCancel = activeExecutionJob
                conflictToCancel = pendingConflictDeferred
                pendingConflictDeferred = null
                // Di dalam lock: tidak menimpa konflik job berikutnya.
                _state.update { it.copy(pendingConflict = null) }
            } else {
                jobToCancel = null
                conflictToCancel = null
            }
        }
        conflictToCancel?.cancel()
        jobToCancel?.cancel()
    }

    fun cancelAll() {
        val jobToCancel: Job?
        val conflictToCancel: CompletableDeferred<ConflictDecision>?
        synchronized(lock) {
            queue.clear()
            publishProvidersInUseLocked()
            val currentActiveId = activeJobId
            if (currentActiveId != null) {
                cancelRequestedJobId = currentActiveId
                jobToCancel = activeExecutionJob
                conflictToCancel = pendingConflictDeferred
                pendingConflictDeferred = null
            } else {
                jobToCancel = null
                conflictToCancel = null
            }
            _state.update { current ->
                current.copy(
                    queuedCount = 0,
                    pendingConflict = null
                )
            }
        }
        conflictToCancel?.cancel()
        jobToCancel?.cancel()
    }

    fun resolveConflict(decision: ConflictDecision) {
        val deferred = synchronized(lock) {
            val current = pendingConflictDeferred
            pendingConflictDeferred = null
            if (current != null) {
                _state.update { it.copy(pendingConflict = null) }
            }
            current
        }
        deferred?.complete(decision)
    }

    fun setProgressDialogVisible(visible: Boolean) {
        _state.update { it.copy(isProgressDialogVisible = visible) }
    }

    /**
     * Mengembalikan `true` bila ada job aktif atau job di antrean yang memakai [providerId]
     * sebagai sumber maupun tujuan. Aman dipanggil dari thread mana pun.
     */
    fun isProviderInUse(providerId: String): Boolean = synchronized(lock) {
        val current = activeRequest
        (current != null && requestUsesProvider(current, providerId)) ||
            queue.any { requestUsesProvider(it, providerId) }
    }

    /**
     * Membatalkan seluruh job antre dan job aktif yang memakai [providerId] sebelum provider
     * diputus/ditutup, serta menunggu job aktif benar-benar selesai (termasuk cleanup parsial).
     * Tidak pernah melempar karena timeout; mengembalikan `true` jika selesai tepat waktu.
     */
    suspend fun cancelJobsUsing(providerId: String, timeoutMs: Long = 10_000L): Boolean {
        val removedQueued = mutableListOf<TransferRequest>()
        var jobToCancel: Job? = null
        var conflictToCancel: CompletableDeferred<ConflictDecision>? = null
        var activeDoneToAwait: CompletableDeferred<Unit>? = null

        synchronized(lock) {
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val queued = iterator.next()
                if (requestUsesProvider(queued, providerId)) {
                    iterator.remove()
                    removedQueued.add(queued)
                }
            }
            if (removedQueued.isNotEmpty()) {
                _state.update { current ->
                    current.copy(queuedCount = queue.size)
                }
                publishProvidersInUseLocked()
            }

            val currentActive = activeRequest
            val currentActiveId = activeJobId
            if (currentActive != null &&
                currentActiveId != null &&
                requestUsesProvider(currentActive, providerId)
            ) {
                cancelRequestedJobId = currentActiveId
                jobToCancel = activeExecutionJob
                conflictToCancel = pendingConflictDeferred
                pendingConflictDeferred = null
                activeDoneToAwait = activeJobDone
                _state.update { it.copy(pendingConflict = null) }
            }
        }

        conflictToCancel?.cancel()
        jobToCancel?.cancel()

        for (removed in removedQueued) {
            val failedOutcome = TransferOutcome.Failed(
                jobId = removed.jobId,
                message = "Transfer dibatalkan: server dilepas/diputus sebelum transfer dimulai"
            )
            publishNotificationOutcome(failedOutcome)
            _outcomes.emit(failedOutcome)
        }

        val doneSignal = activeDoneToAwait ?: return true
        val finished = withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            doneSignal.await()
            true
        }
        return finished == true
    }

    /**
     * Laporan ditulis SEBELUM outcome masuk antrean notifikasi, sehingga tap notifikasi selalu
     * menemukannya. Sinkron (tanpa titik suspend) agar service tidak bisa berhenti di antaranya.
     */
    private fun publishNotificationOutcome(outcome: TransferOutcome) {
        TransferOutcomeTexts.report(outcome)?.let { report ->
            runCatching { reportStore?.save(report) }
        }
        _notificationOutcomes.trySend(outcome)
        outcomeSignal.trySend(Unit)
    }

    /** Laporan tersimpan untuk [jobId]; membaca disk, panggil di luar main thread. */
    fun findStoredReport(jobId: String): TransferReport? = reportStore?.find(jobId)

    private fun requestUsesProvider(request: TransferRequest, providerId: String): Boolean {
        if (request.sources.any { it.providerId == providerId }) {
            return true
        }
        val sourceFallbackId = request.sources.firstOrNull()?.providerId ?: vfsProvider.providerId
        val effectiveDestProviderId = request.destProviderId ?: sourceFallbackId
        return effectiveDestProviderId == providerId
    }

    private fun publishProvidersInUseLocked() {
        val current = activeRequest
        if (current == null && queue.isEmpty()) {
            _providersInUse.value = emptySet()
            return
        }
        val inUse = LinkedHashSet<String>()
        if (current != null) {
            addProviderIdsOf(current, inUse)
        }
        for (queued in queue) {
            addProviderIdsOf(queued, inUse)
        }
        _providersInUse.value = inUse
    }

    private fun addProviderIdsOf(request: TransferRequest, target: MutableSet<String>) {
        for (source in request.sources) {
            target.add(source.providerId)
        }
        val sourceFallbackId = request.sources.firstOrNull()?.providerId ?: vfsProvider.providerId
        val effectiveDestProviderId = request.destProviderId ?: sourceFallbackId
        target.add(effectiveDestProviderId)
    }

    private suspend fun processQueue() {
        val me = currentCoroutineContext()[Job]
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val nextEntry: Pair<TransferRequest, CompletableDeferred<Unit>> = synchronized(lock) {
                    val polled = queue.removeFirstOrNull()
                    if (polled == null) {
                        workerJob = null
                        activeExecutionJob = null
                        activeJobId = null
                        activeRequest = null
                        activeJobDone?.complete(Unit)
                        activeJobDone = null
                        cancelRequestedJobId = null
                        betweenJobs = false
                        publishProvidersInUseLocked()
                        _state.update {
                            it.copy(
                                activeJob = null,
                                queuedCount = 0,
                                pendingConflict = null,
                                isProgressDialogVisible = false
                            )
                        }
                        return
                    }
                    // Jangan reset cancelRequestedJobId saat poll: cancelActive() yang masuk
                    // sebelum worker sempat mengambil request harus tetap membatalkan job ini
                    // melalui cancelImmediately di runSingleJob().
                    val doneSignal = CompletableDeferred<Unit>()
                    activeJobId = polled.jobId
                    activeRequest = polled
                    activeJobDone = doneSignal
                    betweenJobs = false
                    publishProvidersInUseLocked()
                    _state.update { current ->
                        current.copy(
                            activeJob = TransferJobUi(
                                jobId = polled.jobId,
                                operation = polled.operation,
                                progress = null
                            ),
                            queuedCount = queue.size,
                            pendingConflict = null,
                            isProgressDialogVisible = true
                        )
                    }
                    polled to doneSignal
                }

                runSingleJob(nextEntry.first, nextEntry.second)
            }
        } finally {
            synchronized(lock) {
                // Bersihkan state hanya bila worker ini masih pemilik workerJob,
                // agar worker lama yang baru keluar tidak menimpa state milik worker baru.
                val owns = workerJob == null || workerJob === me
                if (owns) {
                    if (workerJob === me) {
                        workerJob = null
                    }
                    activeExecutionJob = null
                    activeJobId = null
                    activeRequest = null
                    activeJobDone?.complete(Unit)
                    activeJobDone = null
                    cancelRequestedJobId = null
                    betweenJobs = false
                    pendingConflictDeferred?.cancel()
                    pendingConflictDeferred = null
                    publishProvidersInUseLocked()
                }
            }
        }
    }

    private fun resolveProvider(providerId: String): VfsProvider? {
        val resolver = providerResolver ?: return vfsProvider
        return resolver(providerId) ?: vfsProvider.takeIf { it.providerId == providerId }
    }

    private suspend fun runSingleJob(
        request: TransferRequest,
        doneSignal: CompletableDeferred<Unit>
    ) {
        var outcome: TransferOutcome? = null

        val finalOutcome: TransferOutcome? = try {
            // Resolusi provider sumber & tujuan per job dari VfsFile.providerId / destProviderId.
            val sourceProviderIds = request.sources.map { it.providerId }.distinct()
            val sourceProviderId = sourceProviderIds.firstOrNull() ?: vfsProvider.providerId
            val destProviderId = request.destProviderId ?: sourceProviderId
            val sourceProvider = if (sourceProviderIds.size > 1) null else resolveProvider(sourceProviderId)
            val destProvider = resolveProvider(destProviderId)
            val resolveError: String? = when {
                sourceProviderIds.size > 1 -> "Sumber transfer harus berasal dari satu provider"
                sourceProvider == null -> "Server sumber tidak terhubung"
                destProvider == null -> "Server tujuan tidak terhubung"
                else -> null
            }
            val engine = if (resolveError == null && sourceProvider != null && destProvider != null) {
                TransferEngine(
                    sourceProvider = sourceProvider,
                    destProvider = destProvider,
                    bufferSize = engineBufferSize,
                    ioDispatcher = ioDispatcher
                )
            } else {
                null
            }

            val executionJob = scope.launch {
                try {
                    if (engine == null) {
                        throw TransferException(resolveError ?: "Provider transfer tidak tersedia")
                    }
                    val result = engine.execute(
                        request = request,
                        onProgress = { progress ->
                            _state.update { current ->
                                val active = current.activeJob
                                if (active != null && active.jobId == request.jobId) {
                                    current.copy(activeJob = active.copy(progress = progress))
                                } else {
                                    current
                                }
                            }
                        },
                        onConflict = { info ->
                            awaitConflictDecision(request.jobId, info)
                        }
                    )
                    outcome = TransferOutcome.Completed(
                        jobId = request.jobId,
                        operation = request.operation,
                        result = result
                    )
                } catch (ce: CancellationException) {
                    val userCancelled = synchronized(lock) { cancelRequestedJobId == request.jobId }
                    if (userCancelled && scope.isActive) {
                        outcome = TransferOutcome.Cancelled(request.jobId)
                    } else {
                        throw ce
                    }
                } catch (e: Exception) {
                    val message = TransferFailureMessages.describe(e).ifBlank {
                        "Transfer gagal karena kesalahan tidak diketahui"
                    }
                    outcome = TransferOutcome.Failed(
                        jobId = request.jobId,
                        message = message
                    )
                }
            }

            val cancelImmediately = synchronized(lock) {
                activeExecutionJob = executionJob
                cancelRequestedJobId == request.jobId
            }
            if (cancelImmediately) {
                executionJob.cancel()
            }

            try {
                executionJob.join()
            } finally {
                val conflictToCancel = synchronized(lock) {
                    if (activeExecutionJob === executionJob) {
                        activeExecutionJob = null
                    }
                    val pending = pendingConflictDeferred
                    pendingConflictDeferred = null
                    _state.update { it.copy(pendingConflict = null) }
                    pending
                }
                conflictToCancel?.cancel()
            }

            currentCoroutineContext().ensureActive()

            val partials = engine?.leftoverPartials.orEmpty()

            synchronized(lock) {
                val wasCancelled = cancelRequestedJobId == request.jobId
                if (wasCancelled) {
                    cancelRequestedJobId = null
                }
                if (activeJobId == request.jobId) {
                    activeJobId = null
                    activeRequest = null
                    if (activeJobDone === doneSignal) {
                        activeJobDone = null
                    }
                    publishProvidersInUseLocked()
                }
                betweenJobs = true
                val resolved = outcome ?: if (wasCancelled) {
                    TransferOutcome.Cancelled(request.jobId)
                } else {
                    null
                }
                when (resolved) {
                    is TransferOutcome.Cancelled ->
                        if (partials.isNotEmpty()) resolved.copy(leftoverPartials = partials) else resolved
                    is TransferOutcome.Failed ->
                        if (partials.isNotEmpty()) resolved.copy(leftoverPartials = partials) else resolved
                    else -> resolved
                }
            }
        } finally {
            doneSignal.complete(Unit)
        }

        if (finalOutcome != null) {
            publishNotificationOutcome(finalOutcome)
            _outcomes.emit(finalOutcome)
        }
    }

    private suspend fun awaitConflictDecision(jobId: String, info: ConflictInfo): ConflictDecision {
        val deferred = CompletableDeferred<ConflictDecision>()
        synchronized(lock) {
            if (cancelRequestedJobId == jobId) {
                throw CancellationException("Transfer dibatalkan oleh pengguna")
            }
            pendingConflictDeferred = deferred
            _state.update { it.copy(pendingConflict = info) }
        }
        return try {
            deferred.await()
        } finally {
            synchronized(lock) {
                if (pendingConflictDeferred === deferred) {
                    pendingConflictDeferred = null
                    _state.update { it.copy(pendingConflict = null) }
                }
            }
        }
    }

    companion object {
        @Volatile
        private var instance: TransferQueueManager? = null

        fun getInstance(): TransferQueueManager {
            return instance ?: synchronized(this) {
                instance ?: TransferQueueManager(
                    vfsProvider = LocalVfsProvider(),
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                    providerResolver = { id -> AppContainer.instance?.providerRegistry?.findProvider(id) },
                    reportStore = AppContainer.instance?.transferReportStore
                ).also { instance = it }
            }
        }
    }
}
