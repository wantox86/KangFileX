package com.wantox86.kangfilex.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.transfer.TransferOutcomeTexts
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.data.transfer.TransferReport
import com.wantox86.kangfilex.data.transfer.TransferReportStore
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.transfer.TransferOperation
import com.wantox86.kangfilex.domain.transfer.TransferRequest
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.service.TransferNotificationIntents
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelTransferDetailTest {

    private val rootPath = "/storage/emulated/0"
    private val dstPath = "$rootPath/dst"

    private val volume = StorageVolumeInfo(
        id = "local_internal",
        label = "Internal Storage",
        rootPath = rootPath,
        totalBytes = 100_000L,
        usedBytes = 50_000L,
        availableBytes = 50_000L
    )

    private val okFile = VfsFile(
        name = "ok.txt",
        path = "$rootPath/ok.txt",
        isDirectory = false,
        size = 5L,
        lastModified = 1_000L,
        providerId = "local"
    )

    private val failingFile = VfsFile(
        name = "rusak.txt",
        path = "$rootPath/rusak.txt",
        isDirectory = false,
        size = 5L,
        lastModified = 1_000L,
        providerId = "local"
    )

    private class FakeVfsProvider(
        private val initialDirs: Set<String>
    ) : VfsProvider {
        override val providerId: String = "local"

        private val existingPaths = initialDirs.toMutableSet()
        var openInputHandler: ((path: String) -> InputStream)? = null
        var deleteHandler: ((path: String) -> Result<Unit>)? = null

        override suspend fun connect(): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect() {}
        override suspend fun isConnected(): Boolean = true

        override suspend fun listFiles(path: String): Result<List<VfsFile>> =
            Result.success(emptyList())

        override suspend fun openInputStream(path: String): InputStream {
            openInputHandler?.let { return it(path) }
            return ByteArrayInputStream("hello".toByteArray())
        }

        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            existingPaths.add(path)
            return ByteArrayOutputStream()
        }

        override suspend fun createDirectory(path: String): Result<Unit> {
            existingPaths.add(path)
            return Result.success(Unit)
        }

        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            deleteHandler?.let { return it(path) }
            existingPaths.remove(path)
            return Result.success(Unit)
        }

        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> =
            Result.success(Unit)

        override suspend fun exists(path: String): Boolean = path in existingPaths
    }

    private data class TestEnv(
        val viewModel: DualPaneViewModel,
        val provider: FakeVfsProvider,
        val queueManager: TransferQueueManager,
        val queueScope: CoroutineScope,
        val newViewModel: (CoroutineDispatcher) -> DualPaneViewModel
    ) {
        suspend fun close() {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun createEnv(
        dispatcher: CoroutineDispatcher,
        reportStore: TransferReportStore? = null
    ): TestEnv {
        val provider = FakeVfsProvider(setOf(rootPath, dstPath))
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(volume)
        }
        val queueScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queueManager = TransferQueueManager(
            vfsProvider = provider,
            scope = queueScope,
            ioDispatcher = dispatcher,
            providerResolver = { id -> provider.takeIf { it.providerId == id } },
            reportStore = reportStore
        )
        val newViewModel = { main: CoroutineDispatcher ->
            DualPaneViewModel(
                vfsProvider = provider,
                storageVolumeProvider = volumeProvider,
                transferQueueManager = queueManager,
                mainDispatcher = main,
                ioDispatcher = main
            )
        }
        val viewModel = newViewModel(dispatcher)
        return TestEnv(
            viewModel = viewModel,
            provider = provider,
            queueManager = queueManager,
            queueScope = queueScope,
            newViewModel = newViewModel
        )
    }

    @Test
    fun completedWithErrorsEmitsDetailSnackbarAndSupportsOpenPersistDismiss() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        val events = mutableListOf<UiEvent>()
        var eventsJob: Job? = null

        try {
            env.provider.openInputHandler = { path ->
                if (path == failingFile.path) {
                    throw IOException("Izin ditolak")
                }
                ByteArrayInputStream("hello".toByteArray())
            }

            eventsJob = launch(dispatcher) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            env.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-partial-err",
                    operation = TransferOperation.COPY,
                    sources = listOf(okFile, failingFile),
                    destDirPath = dstPath
                )
            )
            advanceUntilIdle()

            val snackbar = events.filterIsInstance<UiEvent.ShowSnackbar>().lastOrNull()
            assertNotNull(snackbar)
            assertEquals("Detail", snackbar?.actionLabel)
            assertEquals("job-partial-err", snackbar?.detailJobId)
            assertTrue(
                "Pesan snackbar harus memuat 'gagal': ${snackbar?.message}",
                snackbar?.message?.contains("gagal") == true
            )

            assertNull(vm.transferDetail.value)

            vm.onTransferDetailOpen("job-partial-err")
            val opened = vm.transferDetail.value
            assertNotNull(opened)
            assertEquals("job-partial-err", opened?.jobId)
            assertTrue(
                "Item report harus memuat alasan kegagalan: ${opened?.items}",
                opened?.items?.any { it.contains("rusak.txt") && it.contains("Izin ditolak") } == true
            )

            // State bertahan saat dibaca kembali dan oleh collector baru
            assertEquals(opened, vm.transferDetail.value)
            assertEquals(opened, vm.transferDetail.first())

            // Membuka jobId tidak dikenal tidak diam: tampil pesan tidak tersedia
            vm.onTransferDetailOpen("tidak-ada")
            advanceUntilIdle()
            assertUnavailable(vm, "tidak-ada")

            vm.onTransferDetailDismiss()
            assertNull(vm.transferDetail.value)
        } finally {
            eventsJob?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun completedWithoutErrorsEmitsPlainSnackbarWithoutDetailAction() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        val events = mutableListOf<UiEvent>()
        var eventsJob: Job? = null

        try {
            eventsJob = launch(dispatcher) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            env.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-ok",
                    operation = TransferOperation.COPY,
                    sources = listOf(okFile),
                    destDirPath = dstPath
                )
            )
            advanceUntilIdle()

            val snackbar = events.filterIsInstance<UiEvent.ShowSnackbar>().lastOrNull()
            assertNotNull(snackbar)
            assertNull(snackbar?.actionLabel)
            assertNull(snackbar?.detailJobId)
            assertEquals("1 file selesai", snackbar?.message)

            // Tap notifikasi sukses: tanpa dialog, ringkasan yatim tetap dibereskan.
            assertTapOpensNothing(env, "job-ok")
        } finally {
            eventsJob?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun storedReportsEvictsOldestBeyondMaxLimit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            advanceUntilIdle()

            for (index in 1..25) {
                env.queueManager.enqueue(
                    TransferRequest(
                        jobId = "job-$index",
                        operation = TransferOperation.COPY,
                        sources = listOf(okFile),
                        destDirPath = dstPath,
                        destProviderId = "server-hilang"
                    )
                )
            }
            advanceUntilIdle()

            assertEquals(DualPaneViewModel.MAX_STORED_REPORTS, vm.transferReports.value.size)

            vm.onTransferDetailOpen("job-1")
            advanceUntilIdle()
            assertUnavailable(vm, "job-1")

            vm.onTransferDetailOpen("job-5")
            advanceUntilIdle()
            assertUnavailable(vm, "job-5")

            vm.onTransferDetailOpen("job-6")
            assertEquals("job-6", vm.transferDetail.value?.jobId)

            vm.onTransferDetailDismiss()
            assertNull(vm.transferDetail.value)

            vm.onTransferDetailOpen("job-25")
            assertEquals("job-25", vm.transferDetail.value?.jobId)
        } finally {
            env.close()
        }
    }

    @Test
    fun failedOutcomeEmitsDetailSnackbarAndStoresReport() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        val events = mutableListOf<UiEvent>()
        var eventsJob: Job? = null

        try {
            eventsJob = launch(dispatcher) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            env.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-failed",
                    operation = TransferOperation.COPY,
                    sources = listOf(okFile),
                    destDirPath = dstPath,
                    destProviderId = "server-tidak-ada"
                )
            )
            advanceUntilIdle()

            val snackbar = events.filterIsInstance<UiEvent.ShowSnackbar>().lastOrNull()
            assertNotNull(snackbar)
            assertEquals("Detail", snackbar?.actionLabel)
            assertEquals("job-failed", snackbar?.detailJobId)
            assertTrue(snackbar?.message?.contains("Server tujuan tidak terhubung") == true)

            vm.onTransferDetailOpen("job-failed")
            val detail = vm.transferDetail.value
            assertNotNull(detail)
            assertEquals("job-failed", detail?.jobId)
            assertTrue(
                detail?.items?.any { it.contains("Server tujuan tidak terhubung") } == true
            )
        } finally {
            eventsJob?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun cancelledWithLeftoverPartialsEmitsDetailWhileCleanCancelDoesNot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel
        val events = mutableListOf<UiEvent>()
        var eventsJob: Job? = null

        try {
            eventsJob = launch(dispatcher) {
                vm.events.collect { events.add(it) }
            }
            advanceUntilIdle()

            // 1. Cancelled dengan leftover partial (delete cleanup gagal) -> ada aksi Detail
            env.provider.openInputHandler = {
                object : InputStream() {
                    private var cancelled = false
                    override fun read(): Int = -1
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (!cancelled) {
                            cancelled = true
                            env.queueManager.cancelActive()
                            b[off] = 1
                            return 1
                        }
                        return -1
                    }
                }
            }
            env.provider.deleteHandler = {
                Result.failure(IOException("Gagal hapus file parsial"))
            }

            env.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-cancel-partial",
                    operation = TransferOperation.COPY,
                    sources = listOf(okFile),
                    destDirPath = dstPath
                )
            )
            advanceUntilIdle()

            val partialSnackbar = events.filterIsInstance<UiEvent.ShowSnackbar>().lastOrNull()
            assertNotNull(partialSnackbar)
            assertEquals("Detail", partialSnackbar?.actionLabel)
            assertEquals("job-cancel-partial", partialSnackbar?.detailJobId)
            assertTrue(
                partialSnackbar?.message?.contains(TransferOutcomeTexts.PARTIAL_PREFIX) == true
            )

            vm.onTransferDetailOpen("job-cancel-partial")
            val partialReport = vm.transferDetail.value
            assertNotNull(partialReport)
            assertEquals("job-cancel-partial", partialReport?.jobId)
            assertTrue(
                partialReport?.items?.any { it.contains("ok.txt") } == true
            )
            vm.onTransferDetailDismiss()

            // 2. Cancelled tanpa leftover partial (delete cleanup berhasil) -> tanpa aksi Detail
            val cleanFile = okFile.copy(name = "clean.txt", path = "$rootPath/clean.txt")
            env.provider.deleteHandler = { Result.success(Unit) }

            env.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-cancel-clean",
                    operation = TransferOperation.COPY,
                    sources = listOf(cleanFile),
                    destDirPath = dstPath
                )
            )
            advanceUntilIdle()

            val cleanSnackbar = events.filterIsInstance<UiEvent.ShowSnackbar>().lastOrNull()
            assertNotNull(cleanSnackbar)
            assertNull(cleanSnackbar?.actionLabel)
            assertNull(cleanSnackbar?.detailJobId)
            assertEquals("Transfer dibatalkan", cleanSnackbar?.message)

            assertTapOpensNothing(env, "job-cancel-clean")
        } finally {
            eventsJob?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun onTransferDetailOpenReopensSameJobAfterDismissAndDismissClears() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher)
        val vm = env.viewModel

        try {
            advanceUntilIdle()

            env.queueManager.enqueue(
                TransferRequest(
                    jobId = "job-reopen",
                    operation = TransferOperation.COPY,
                    sources = listOf(okFile),
                    destDirPath = dstPath,
                    destProviderId = "server-tidak-ada"
                )
            )
            advanceUntilIdle()

            vm.onTransferDetailOpen("job-reopen")
            val firstOpened = vm.transferDetail.value
            assertNotNull(firstOpened)
            assertEquals("job-reopen", firstOpened?.jobId)

            vm.onTransferDetailDismiss()
            assertNull(vm.transferDetail.value)

            vm.onTransferDetailOpen("job-reopen")
            assertEquals(firstOpened, vm.transferDetail.value)

            vm.onTransferDetailDismiss()
            assertNull(vm.transferDetail.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun newViewModelReadsPersistedReportAfterOldOneIsGone() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = InMemoryReportStore()
        val env = createEnv(dispatcher, store)

        try {
            advanceUntilIdle()
            // ViewModel pertama mati sebelum job selesai (task dibuang saat transfer jalan).
            env.viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            env.queueManager.enqueue(failingRequest("job-yatim"))
            advanceUntilIdle()

            val vm = env.newViewModel(dispatcher)
            advanceUntilIdle()
            assertTrue(vm.transferReports.value.isEmpty())

            vm.onTransferDetailOpen("job-yatim")
            advanceUntilIdle()
            assertEquals("job-yatim", vm.transferDetail.value?.jobId)
            assertEquals("Transfer gagal", vm.transferDetail.value?.title)
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
        } finally {
            env.close()
        }
    }

    @Test
    fun dismissBeforeStoredReportLoadedDoesNotReopenDialog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createEnv(dispatcher, InMemoryReportStore())

        try {
            advanceUntilIdle()
            env.viewModel.onTransferDetailOpen("belum-dimuat")
            env.viewModel.onTransferDetailDismiss()
            advanceUntilIdle()
            assertNull(env.viewModel.transferDetail.value)
        } finally {
            env.close()
        }
    }

    @Test
    fun reportIsSavedBeforeOutcomeReachesNotificationQueue() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var manager: TransferQueueManager? = null
        val outcomeAlreadyQueued = mutableListOf<Boolean>()
        val store = object : TransferReportStore {
            override fun save(report: TransferReport) {
                outcomeAlreadyQueued.add(manager?.pollNotificationOutcome() != null)
            }

            override fun find(jobId: String): TransferReport? = null
        }
        val env = createEnv(dispatcher, store)
        manager = env.queueManager

        try {
            env.queueManager.enqueue(failingRequest("job-urut"))
            advanceUntilIdle()

            assertEquals(listOf(false), outcomeAlreadyQueued)
            assertEquals("job-urut", env.queueManager.pollNotificationOutcome()?.jobId)
        } finally {
            env.close()
        }
    }

    @Test
    fun queuedJobDroppedByDisconnectIsPersistedToo() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = InMemoryReportStore()
        val env = createEnv(dispatcher, store)

        try {
            env.queueManager.enqueue(failingRequest("job-antre"))
            env.queueManager.cancelJobsUsing("server-tidak-ada")
            advanceUntilIdle()

            assertNotNull(store.find("job-antre"))
        } finally {
            env.close()
        }
    }

    /** Meniru tap notifikasi: outcome diambil dari antrean yang dikonsumsi service. */
    private fun TestScope.assertTapOpensNothing(env: TestEnv, jobId: String) {
        val outcome = generateSequence { env.queueManager.pollNotificationOutcome() }
            .first { it.jobId == jobId }
        val dismissed = mutableListOf<String>()
        TransferNotificationIntents.handleResultTap(
            jobId = jobId,
            hasReport = TransferNotificationIntents.hasReport(outcome),
            openDetail = env.viewModel::onTransferDetailOpen,
            dismissOrphanSummary = { dismissed.add(it) }
        )
        advanceUntilIdle()
        assertNull(env.viewModel.transferDetail.value)
        assertEquals(listOf(jobId), dismissed)
    }

    private fun failingRequest(jobId: String) = TransferRequest(
        jobId = jobId,
        operation = TransferOperation.COPY,
        sources = listOf(okFile),
        destDirPath = dstPath,
        destProviderId = "server-tidak-ada"
    )

    private fun assertUnavailable(vm: DualPaneViewModel, jobId: String) {
        val report = vm.transferDetail.value
        assertEquals(jobId, report?.jobId)
        assertEquals("Detail sudah tidak tersedia", report?.title)
        assertEquals(emptyList<String>(), report?.items)
    }

    private class InMemoryReportStore : TransferReportStore {
        private val reports = mutableMapOf<String, TransferReport>()

        override fun save(report: TransferReport) {
            reports[report.jobId] = report
        }

        override fun find(jobId: String): TransferReport? = reports[jobId]
    }
}
