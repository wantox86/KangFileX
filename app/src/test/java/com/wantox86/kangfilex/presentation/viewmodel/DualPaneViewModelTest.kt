package com.wantox86.kangfilex.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.local.StorageVolumeProvider
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.domain.model.StorageVolumeInfo
import com.wantox86.kangfilex.domain.model.VfsFile
import com.wantox86.kangfilex.domain.vfs.VfsProvider
import com.wantox86.kangfilex.presentation.model.ClipboardOperation
import com.wantox86.kangfilex.presentation.model.FileOpDialogState
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.model.RootNetworkSection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

@OptIn(ExperimentalCoroutinesApi::class)
class DualPaneViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val volume = StorageVolumeInfo(
        id = "local_internal",
        label = "Internal Storage",
        rootPath = "/storage/emulated/0",
        totalBytes = 100_000L,
        usedBytes = 50_000L,
        availableBytes = 50_000L
    )

    private class FakeVfsProvider(
        initialTree: Map<String, List<VfsFile>>
    ) : VfsProvider {
        private val tree: MutableMap<String, List<VfsFile>> = initialTree.toMutableMap()
        val listFilesCalls = mutableListOf<String>()
        val createdDirectories = mutableListOf<String>()
        val renamedPaths = mutableListOf<Pair<String, String>>()
        val deletedPaths = mutableListOf<Pair<String, Boolean>>()
        var deleteError: Throwable? = null
        val openedOutputs = mutableListOf<String>()
        val existingPaths = mutableSetOf<String>().apply {
            addAll(tree.keys)
            tree.values.forEach { list -> list.forEach { add(it.path) } }
        }

        fun setChildren(path: String, files: List<VfsFile>) {
            tree[path] = files
            existingPaths.add(path)
            files.forEach { existingPaths.add(it.path) }
        }

        override val providerId: String = "local"
        override suspend fun connect(): Result<Unit> = Result.success(Unit)
        override suspend fun disconnect() {}
        override suspend fun isConnected(): Boolean = true
        override suspend fun listFiles(path: String): Result<List<VfsFile>> {
            listFilesCalls.add(path)
            return Result.success(tree[path].orEmpty())
        }
        override suspend fun openInputStream(path: String): InputStream = ByteArrayInputStream(ByteArray(0))
        override suspend fun openOutputStream(path: String, overwrite: Boolean): OutputStream {
            openedOutputs.add(path)
            existingPaths.add(path)
            return ByteArrayOutputStream()
        }
        override suspend fun createDirectory(path: String): Result<Unit> {
            createdDirectories.add(path)
            existingPaths.add(path)
            return Result.success(Unit)
        }
        override suspend fun delete(path: String, recursive: Boolean): Result<Unit> {
            deletedPaths.add(path to recursive)
            deleteError?.let { return Result.failure(it) }
            existingPaths.remove(path)
            return Result.success(Unit)
        }
        override suspend fun rename(oldPath: String, newPath: String): Result<Unit> {
            renamedPaths.add(oldPath to newPath)
            existingPaths.remove(oldPath)
            existingPaths.add(newPath)
            return Result.success(Unit)
        }
        override suspend fun exists(path: String): Boolean = existingPaths.contains(path)
    }

    private data class TestEnv(
        val viewModel: DualPaneViewModel,
        val provider: FakeVfsProvider,
        val transferQueueManager: TransferQueueManager,
        val queueScope: CoroutineScope,
        val serviceStartCount: () -> Int
    ) {
        suspend fun close() {
            viewModel.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun createTestEnv(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher,
        rootExtra: List<VfsFile> = emptyList()
    ): TestEnv {
        val root = volume.rootPath
        val download = "$root/Download"
        val provider = FakeVfsProvider(
            mapOf(
                root to listOf(
                    VfsFile("Download", download, true, 0L, 0L, "local", childDirCount = 0, childFileCount = 1),
                    VfsFile("notes.txt", "$root/notes.txt", false, 512L, 1000L, "local")
                ) + rootExtra,
                download to listOf(
                    VfsFile("app.apk", "$download/app.apk", false, 2048L, 2000L, "local")
                )
            )
        )
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(volume)
        }
        var startCount = 0
        val queueScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queueManager = TransferQueueManager(
            vfsProvider = provider,
            scope = queueScope,
            ioDispatcher = dispatcher
        )
        val vm = DualPaneViewModel(
            vfsProvider = provider,
            storageVolumeProvider = volumeProvider,
            transferQueueManager = queueManager,
            startTransferService = { startCount++ },
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher
        )
        return TestEnv(
            viewModel = vm,
            provider = provider,
            transferQueueManager = queueManager,
            queueScope = queueScope,
            serviceStartCount = { startCount }
        )
    }

    @Test
    fun renameConfirmWithoutEditKeepsNameThatTrimWouldChange() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val name = " foto\u202Egpj.txt "
        val env = createTestEnv(
            backgroundScope,
            dispatcher,
            listOf(VfsFile(name, "${volume.rootPath}/$name", false, 1L, 1L, "local"))
        )
        val vm = env.viewModel
        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            val node = vm.uiState.value.leftPane.nodes.first { it.file.name == name }
            vm.onNodeCheckboxToggle(PaneId.LEFT, node.id)
            vm.onRenameClick()

            vm.onRenameConfirm(name)
            advanceUntilIdle()

            assertNull(vm.uiState.value.fileOpDialog)
            assertTrue(env.provider.renamedPaths.isEmpty())
        } finally {
            env.close()
        }
    }

    @Test
    fun permissionGrantLoadsBothPanesAndSupportsExpandSelectAndUpDir() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            val initialState = vm.uiState.value
            assertTrue(initialState.hasStoragePermission)
            assertEquals(PaneId.LEFT, initialState.activePane)
            assertEquals(
                listOf("Internal Storage", "Download", "notes.txt"),
                initialState.leftPane.nodes.map { it.file.name }
            )

            // Expand Download inline on Left Pane
            val downloadNode = initialState.leftPane.nodes.first { it.file.name == "Download" }
            vm.onNodeClick(PaneId.LEFT, downloadNode)
            advanceUntilIdle()

            val expandedState = vm.uiState.value.leftPane
            assertEquals(
                listOf("Internal Storage", "Download", "app.apk", "notes.txt"),
                expandedState.nodes.map { it.file.name }
            )
            assertEquals("/storage/emulated/0/Download", expandedState.focusedPath)
            assertEquals(listOf("Internal Storage", "Download"), expandedState.breadcrumbs.map { it.label })

            // Select All in focused dir (Download -> app.apk)
            assertFalse(vm.uiState.value.leftPane.isClearActionMode)
            vm.onSelectAllOrClear(PaneId.LEFT)
            assertEquals(1, vm.uiState.value.leftPane.selectedCount)
            assertTrue(vm.uiState.value.leftPane.isAllInFocusedDirSelected)
            assertTrue(vm.uiState.value.leftPane.isClearActionMode)

            // Clear selection
            vm.onSelectAllOrClear(PaneId.LEFT)
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
            assertFalse(vm.uiState.value.leftPane.isClearActionMode)

            // Up Dir collapses Download and returns focus to Internal Storage
            vm.onUpDir(PaneId.LEFT)
            assertEquals("/storage/emulated/0", vm.uiState.value.leftPane.focusedPath)
            assertFalse(vm.uiState.value.leftPane.nodes.any { it.file.name == "app.apk" })
        } finally {
            env.close()
        }
    }

    @Test
    fun switchActivePaneAndEmitPhaseEvents() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        var job: Job? = null
        var netJob: Job? = null

        try {
            assertEquals(PaneId.LEFT, vm.uiState.value.activePane)
            vm.toggleActivePane()
            assertEquals(PaneId.RIGHT, vm.uiState.value.activePane)
            vm.setActivePane(PaneId.LEFT)
            assertEquals(PaneId.LEFT, vm.uiState.value.activePane)

            var received: UiEvent? = null
            job = launch(dispatcher) {
                received = vm.events.first()
            }
            advanceUntilIdle()
            vm.onAboutClick()
            advanceUntilIdle()
            job.join()

            assertTrue(received is UiEvent.ShowSnackbar)
            assertTrue((received as UiEvent.ShowSnackbar).message.contains("Phase 2"))

            var netEvent: UiEvent? = null
            netJob = launch(dispatcher) {
                netEvent = vm.events.first()
            }
            advanceUntilIdle()
            vm.onNetworkSectionClick(RootNetworkSection.SMB)
            advanceUntilIdle()
            netJob.join()

            assertTrue(netEvent is UiEvent.ShowSnackbar)
            assertTrue((netEvent as UiEvent.ShowSnackbar).message.contains("Phase 3"))
        } finally {
            job?.cancelAndJoin()
            netJob?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun newFolderValidatesNamesAndCreatesDirectory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        val provider = env.provider

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            vm.onNewFolderClick()
            val initialDialog = vm.uiState.value.fileOpDialog
            assertTrue(initialDialog is FileOpDialogState.NewFolder)
            assertEquals("/storage/emulated/0", (initialDialog as FileOpDialogState.NewFolder).parentPath)
            assertNull(initialDialog.error)

            // Invalid names rejected without calling provider
            for (invalid in listOf("", "   ", "a/b", ".", "..")) {
                vm.onNewFolderConfirm(invalid)
                advanceUntilIdle()
                val dialog = vm.uiState.value.fileOpDialog as? FileOpDialogState.NewFolder
                assertNotNull("Dialog should stay open for invalid name '$invalid'", dialog)
                assertNotNull("Dialog should show error for invalid name '$invalid'", dialog?.error)
            }
            assertTrue(provider.createdDirectories.isEmpty())

            // Existing target name rejected inline
            vm.onNewFolderConfirm("Download")
            advanceUntilIdle()
            val existsDialog = vm.uiState.value.fileOpDialog as? FileOpDialogState.NewFolder
            assertNotNull(existsDialog)
            assertNotNull(existsDialog?.error)
            assertTrue(provider.createdDirectories.isEmpty())

            // Valid name creates directory and closes dialog
            vm.onNewFolderConfirm("sub_test")
            advanceUntilIdle()
            assertEquals(listOf("/storage/emulated/0/sub_test"), provider.createdDirectories)
            assertNull(vm.uiState.value.fileOpDialog)
        } finally {
            env.close()
        }
    }

    @Test
    fun renameRequiresSingleSelectionValidatesAndRenames() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        val provider = env.provider
        var zeroJob: Job? = null
        var multiJob: Job? = null

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // 0 items selected -> snackbar, no dialog
            var zeroEvent: UiEvent? = null
            zeroJob = launch(dispatcher) { zeroEvent = vm.events.first() }
            advanceUntilIdle()
            vm.onRenameClick()
            advanceUntilIdle()
            zeroJob.join()
            assertTrue(zeroEvent is UiEvent.ShowSnackbar)
            assertNull(vm.uiState.value.fileOpDialog)

            // >1 items selected -> snackbar, no dialog
            val downloadNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "Download" }
            val notesNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "notes.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, downloadNode.id)
            vm.onNodeCheckboxToggle(PaneId.LEFT, notesNode.id)

            var multiEvent: UiEvent? = null
            multiJob = launch(dispatcher) { multiEvent = vm.events.first() }
            advanceUntilIdle()
            vm.onRenameClick()
            advanceUntilIdle()
            multiJob.join()
            assertTrue(multiEvent is UiEvent.ShowSnackbar)
            assertNull(vm.uiState.value.fileOpDialog)

            // Exactly 1 item selected -> opens Rename dialog
            vm.onNodeCheckboxToggle(PaneId.LEFT, downloadNode.id) // unselect Download, keep notes.txt
            vm.onRenameClick()
            val renameDialog = vm.uiState.value.fileOpDialog as? FileOpDialogState.Rename
            assertNotNull(renameDialog)
            assertEquals("notes.txt", renameDialog?.file?.name)

            // Invalid names rejected
            for (invalid in listOf("", "a/b", "..")) {
                vm.onRenameConfirm(invalid)
                advanceUntilIdle()
                val dialog = vm.uiState.value.fileOpDialog as? FileOpDialogState.Rename
                assertNotNull(dialog)
                assertNotNull(dialog?.error)
            }
            assertTrue(provider.renamedPaths.isEmpty())

            // Same name closes dialog without provider call
            vm.onRenameConfirm("notes.txt")
            advanceUntilIdle()
            assertNull(vm.uiState.value.fileOpDialog)
            assertTrue(provider.renamedPaths.isEmpty())

            // Reopen and rename to valid new name
            vm.onRenameClick()
            vm.onRenameConfirm("notes_renamed.txt")
            advanceUntilIdle()
            assertEquals(
                listOf("/storage/emulated/0/notes.txt" to "/storage/emulated/0/notes_renamed.txt"),
                provider.renamedPaths
            )
            assertNull(vm.uiState.value.fileOpDialog)
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
        } finally {
            zeroJob?.cancelAndJoin()
            multiJob?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun deleteShowsConfirmDialogAndDeletesRecursivelyForDirectories() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        val provider = env.provider

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // No selection -> no dialog
            vm.onDeleteClick()
            assertNull(vm.uiState.value.fileOpDialog)

            // Select 1 file + 1 directory
            val downloadNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "Download" }
            val notesNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "notes.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, downloadNode.id)
            vm.onNodeCheckboxToggle(PaneId.LEFT, notesNode.id)

            vm.onDeleteClick()
            val confirmDialog = vm.uiState.value.fileOpDialog as? FileOpDialogState.DeleteConfirm
            assertNotNull(confirmDialog)
            assertEquals(2, confirmDialog?.items?.size)
            assertTrue(confirmDialog?.hasDirectories == true)

            vm.onDeleteConfirm()
            advanceUntilIdle()

            assertEquals(
                listOf(
                    "/storage/emulated/0/Download" to true,
                    "/storage/emulated/0/notes.txt" to false
                ),
                provider.deletedPaths
            )
            assertNull(vm.uiState.value.fileOpDialog)
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
        } finally {
            env.close()
        }
    }

    /** m-6: snackbar alasan galat hapus (sanitasi, pemotongan, jalur tanpa pesan). */
    private suspend fun kotlinx.coroutines.test.TestScope.deleteNotesAndCaptureSnackbar(
        error: Throwable
    ): String {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        try {
            env.provider.deleteError = error
            vm.onPermissionChanged(true)
            advanceUntilIdle()
            val notes = vm.uiState.value.leftPane.nodes.first { it.file.name == "notes.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, notes.id)
            vm.onDeleteClick()
            var event: UiEvent? = null
            val job = launch(dispatcher) { event = vm.events.first() }
            advanceUntilIdle()
            vm.onDeleteConfirm()
            advanceUntilIdle()
            job.join()
            return (event as UiEvent.ShowSnackbar).message
        } finally {
            env.close()
        }
    }

    @Test
    fun deleteFailureSnackbarShowsSanitizedReason() = runTest {
        val msg = deleteNotesAndCaptureSnackbar(
            java.io.IOException("Ditolak:\r\n\u0007 server password=hunter2 menolak")
        )
        assertTrue(msg, msg.startsWith("0 dihapus, 1 gagal: Ditolak:"))
        assertFalse(msg, msg.contains("hunter2"))
        assertFalse(msg, msg.any { it.isISOControl() })
    }

    @Test
    fun deleteFailureSnackbarReasonIsTruncated() = runTest {
        val msg = deleteNotesAndCaptureSnackbar(java.io.IOException("x".repeat(600)))
        val reason = msg.removePrefix("0 dihapus, 1 gagal: ")
        assertTrue(msg, reason.length <= DualPaneViewModel.MAX_DELETE_REASON_CHARS)
        assertTrue(msg, reason.endsWith("\u2026"))
    }

    @Test
    fun deleteFailureSnackbarWithoutMessageHasNoReasonSuffix() = runTest {
        val msg = deleteNotesAndCaptureSnackbar(java.io.IOException())
        assertEquals("0 dihapus, 1 gagal", msg)
    }

    @Test
    fun clipboardClipRequiresSelectionAndClearResetsState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // Without selection -> clipboard stays empty
            vm.onClipClick()
            assertFalse(vm.uiState.value.hasClipboardItems)
            assertNull(vm.uiState.value.clipboard)

            // With selection -> clipboard populated with COPY operation
            val notesNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "notes.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, notesNode.id)
            vm.onClipClick()

            assertTrue(vm.uiState.value.hasClipboardItems)
            val clipboard = vm.uiState.value.clipboard
            assertNotNull(clipboard)
            assertEquals(listOf(notesNode.file), clipboard?.items)
            assertEquals("local", clipboard?.sourceProviderId)
            assertEquals(ClipboardOperation.COPY, clipboard?.operation)

            // Clear clipboard
            vm.onClearClipboard()
            assertFalse(vm.uiState.value.hasClipboardItems)
            assertNull(vm.uiState.value.clipboard)
        } finally {
            env.close()
        }
    }

    @Test
    fun copyWithoutSelectionEmitsSnackbarAndDoesNotEnqueue() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        var job: Job? = null

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            var event: UiEvent? = null
            job = launch(dispatcher) {
                event = vm.events.first()
            }
            advanceUntilIdle()
            vm.onCopyClick()
            advanceUntilIdle()
            job.join()

            assertTrue(event is UiEvent.ShowSnackbar)
            assertTrue((event as UiEvent.ShowSnackbar).message.contains("Pilih item"))
            assertEquals(0, env.serviceStartCount())
            assertTrue(env.provider.openedOutputs.isEmpty())
        } finally {
            job?.cancelAndJoin()
            env.close()
        }
    }

    @Test
    fun copyWithSelectionEnqueuesTransferAndStartsService() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // Focus RIGHT pane on /storage/emulated/0/Download
            val rightDownload = vm.uiState.value.rightPane.nodes.first { it.file.name == "Download" }
            vm.onNodeClick(PaneId.RIGHT, rightDownload)
            advanceUntilIdle()
            assertEquals("/storage/emulated/0/Download", vm.uiState.value.rightPane.focusedPath)

            // Select notes.txt on LEFT pane (also switches active pane back to LEFT)
            val leftNotes = vm.uiState.value.leftPane.nodes.first { it.file.name == "notes.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, leftNotes.id)
            assertEquals(PaneId.LEFT, vm.uiState.value.activePane)

            vm.onCopyClick()
            advanceUntilIdle()

            assertEquals(1, env.serviceStartCount())
            assertTrue(env.provider.openedOutputs.contains("/storage/emulated/0/Download/notes.txt"))
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
        } finally {
            env.close()
        }
    }

    @Test
    fun clipAndPasteEndToEndCopiesFileToDestination() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val rootDir = tempFolder.newFolder("clip_root")
        val srcDir = File(rootDir, "src").apply { mkdirs() }
        val dstDir = File(rootDir, "dst").apply { mkdirs() }
        val sourceFile = File(srcDir, "sample.txt").apply { writeText("hello kangfilex") }

        val localProvider = LocalVfsProvider(ioDispatcher = dispatcher)
        val localVolume = StorageVolumeInfo(
            id = "test_local",
            label = "Test Storage",
            rootPath = rootDir.absolutePath,
            totalBytes = 1_000_000L,
            usedBytes = 100_000L,
            availableBytes = 900_000L
        )
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        var serviceStarts = 0
        val queueScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queueManager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = queueScope,
            ioDispatcher = dispatcher
        )
        val vm = DualPaneViewModel(
            vfsProvider = localProvider,
            storageVolumeProvider = volumeProvider,
            transferQueueManager = queueManager,
            startTransferService = { serviceStarts++ },
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher
        )

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // Expand src on LEFT pane, select sample.txt, and clip
            val leftSrc = vm.uiState.value.leftPane.nodes.first { it.file.name == "src" }
            vm.onNodeClick(PaneId.LEFT, leftSrc)
            advanceUntilIdle()
            val sampleNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "sample.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, sampleNode.id)
            vm.onClipClick()
            assertTrue(vm.uiState.value.hasClipboardItems)

            // Switch to RIGHT pane, focus dst, and paste
            val rightDst = vm.uiState.value.rightPane.nodes.first { it.file.name == "dst" }
            vm.onNodeClick(PaneId.RIGHT, rightDst)
            advanceUntilIdle()
            assertEquals(PaneId.RIGHT, vm.uiState.value.activePane)
            assertEquals(dstDir.absolutePath, vm.uiState.value.rightPane.focusedPath)

            vm.onPasteClick()
            advanceUntilIdle()

            val copiedFile = File(dstDir, "sample.txt")
            assertEquals(1, serviceStarts)
            assertTrue(copiedFile.exists())
            assertEquals("hello kangfilex", copiedFile.readText())
            assertTrue(sourceFile.exists())
        } finally {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun moveTransfersFileAndRemovesSource() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val rootDir = tempFolder.newFolder("move_root")
        val srcDir = File(rootDir, "src").apply { mkdirs() }
        val dstDir = File(rootDir, "dst").apply { mkdirs() }
        val sourceFile = File(srcDir, "report.txt").apply { writeText("move me") }

        val localProvider = LocalVfsProvider(ioDispatcher = dispatcher)
        val localVolume = StorageVolumeInfo(
            id = "test_local",
            label = "Test Storage",
            rootPath = rootDir.absolutePath,
            totalBytes = 1_000_000L,
            usedBytes = 100_000L,
            availableBytes = 900_000L
        )
        val volumeProvider = object : StorageVolumeProvider {
            override fun getVolumes(): List<StorageVolumeInfo> = listOf(localVolume)
        }
        var serviceStarts = 0
        val queueScope = CoroutineScope(SupervisorJob() + dispatcher)
        val queueManager = TransferQueueManager(
            vfsProvider = localProvider,
            scope = queueScope,
            ioDispatcher = dispatcher
        )
        val vm = DualPaneViewModel(
            vfsProvider = localProvider,
            storageVolumeProvider = volumeProvider,
            transferQueueManager = queueManager,
            startTransferService = { serviceStarts++ },
            mainDispatcher = dispatcher,
            ioDispatcher = dispatcher
        )

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // Focus RIGHT pane on dst
            val rightDst = vm.uiState.value.rightPane.nodes.first { it.file.name == "dst" }
            vm.onNodeClick(PaneId.RIGHT, rightDst)
            advanceUntilIdle()

            // Expand src on LEFT pane and select report.txt
            val leftSrc = vm.uiState.value.leftPane.nodes.first { it.file.name == "src" }
            vm.onNodeClick(PaneId.LEFT, leftSrc)
            advanceUntilIdle()
            val reportNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "report.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, reportNode.id)
            assertEquals(PaneId.LEFT, vm.uiState.value.activePane)

            vm.onMoveClick()
            advanceUntilIdle()

            val movedFile = File(dstDir, "report.txt")
            assertEquals(1, serviceStarts)
            assertTrue(movedFile.exists())
            assertEquals("move me", movedFile.readText())
            assertFalse(sourceFile.exists())
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
        } finally {
            vm.viewModelScope.coroutineContext[Job]?.cancelAndJoin()
            queueScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun copyClearsSelectionImmediatelyOnEnqueueEvenWhenAnotherJobIsActive() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // Focus RIGHT pane on /storage/emulated/0/Download
            val rightDownload = vm.uiState.value.rightPane.nodes.first { it.file.name == "Download" }
            vm.onNodeClick(PaneId.RIGHT, rightDownload)
            advanceUntilIdle()

            // 1. Select notes.txt on LEFT pane and click Copy -> selection cleared immediately before outcome
            val leftNotes = vm.uiState.value.leftPane.nodes.first { it.file.name == "notes.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, leftNotes.id)
            assertEquals(1, vm.uiState.value.leftPane.selectedCount)

            vm.onCopyClick()
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
            assertTrue(vm.uiState.value.leftPane.selectedIds.isEmpty())
            assertFalse(vm.uiState.value.leftPane.isClearActionMode)

            // Let first copy finish so /storage/emulated/0/Download/notes.txt exists for conflict
            advanceUntilIdle()

            // 2. Start a second copy that pauses on conflict (keeps activeJob busy)
            vm.onNodeCheckboxToggle(PaneId.LEFT, leftNotes.id)
            vm.onCopyClick()
            advanceUntilIdle()
            assertNotNull(vm.transferState.value.activeJob)
            assertNotNull(vm.transferState.value.pendingConflict)

            // 3. While job is active, select item and enqueue another copy -> selection still cleared immediately
            vm.onNodeCheckboxToggle(PaneId.LEFT, leftNotes.id)
            assertEquals(1, vm.uiState.value.leftPane.selectedCount)

            vm.onCopyClick()
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
            assertTrue(vm.uiState.value.leftPane.selectedIds.isEmpty())
            assertFalse(vm.uiState.value.leftPane.isClearActionMode)
            assertEquals(1, vm.transferState.value.queuedCount)

            env.transferQueueManager.cancelAll()
            advanceUntilIdle()
        } finally {
            env.close()
        }
    }

    @Test
    fun renameCaseOnlyDelegatesToProviderWhenTargetExistsWhileOtherExistingNameFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        val provider = env.provider

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // Simulate case-insensitive FS where exists("/storage/emulated/0/NOTES.TXT") is true
            provider.existingPaths.add("/storage/emulated/0/NOTES.TXT")

            val notesNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "notes.txt" }
            vm.onNodeCheckboxToggle(PaneId.LEFT, notesNode.id)
            vm.onRenameClick()

            // Renaming to a different existing name still fails with "sudah ada"
            vm.onRenameConfirm("Download")
            advanceUntilIdle()
            val conflictDialog = vm.uiState.value.fileOpDialog as? FileOpDialogState.Rename
            assertNotNull(conflictDialog)
            assertTrue(conflictDialog?.error?.contains("sudah ada") == true)
            assertTrue(provider.renamedPaths.isEmpty())

            // Case-only rename bypasses ViewModel exists check and delegates to provider
            vm.onRenameConfirm("NOTES.TXT")
            advanceUntilIdle()
            assertEquals(
                listOf("/storage/emulated/0/notes.txt" to "/storage/emulated/0/NOTES.TXT"),
                provider.renamedPaths
            )
            assertNull(vm.uiState.value.fileOpDialog)
            assertEquals(0, vm.uiState.value.leftPane.selectedCount)
        } finally {
            env.close()
        }
    }

    @Test
    fun refreshInvalidatesCollapsedFolderCacheSoReExpandLoadsFreshChildren() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        val provider = env.provider
        val downloadPath = "/storage/emulated/0/Download"

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // 1. Expand Download -> anak dimuat dari provider
            val downloadNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "Download" }
            vm.onNodeClick(PaneId.LEFT, downloadNode)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.leftPane.nodes.any { it.file.name == "app.apk" })
            val callsAfterFirstExpand = provider.listFilesCalls.count { it == downloadPath }
            assertEquals(1, callsAfterFirstExpand)

            // 2. Collapse Download dan pindahkan fokus ke root
            vm.onUpDir(PaneId.LEFT)
            assertEquals("/storage/emulated/0", vm.uiState.value.leftPane.focusedPath)
            assertFalse(vm.uiState.value.leftPane.nodes.any { it.file.name == "app.apk" })

            // 3. Ubah isi Download di fake provider lalu refresh
            provider.setChildren(
                downloadPath,
                listOf(
                    VfsFile("app.apk", "$downloadPath/app.apk", false, 2048L, 2000L, "local"),
                    VfsFile("FolderBaru", "$downloadPath/FolderBaru", true, 0L, 3000L, "local")
                )
            )
            vm.onRefresh(PaneId.LEFT)
            advanceUntilIdle()
            assertEquals(callsAfterFirstExpand, provider.listFilesCalls.count { it == downloadPath })

            // 4. Expand Download lagi -> provider dipanggil ulang dan anak terbaru tampil
            val collapsedDownload = vm.uiState.value.leftPane.nodes.first { it.file.name == "Download" }
            vm.onNodeClick(PaneId.LEFT, collapsedDownload)
            advanceUntilIdle()

            assertEquals(callsAfterFirstExpand + 1, provider.listFilesCalls.count { it == downloadPath })
            val childNames = vm.uiState.value.leftPane.nodes.map { it.file.name }
            assertTrue(childNames.contains("FolderBaru"))
            assertTrue(childNames.contains("app.apk"))
        } finally {
            env.close()
        }
    }

    @Test
    fun refreshReloadsCollapsedFocusedFolderWithoutExpandingIt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val env = createTestEnv(backgroundScope, dispatcher)
        val vm = env.viewModel
        val provider = env.provider
        val downloadPath = "/storage/emulated/0/Download"

        try {
            vm.onPermissionChanged(true)
            advanceUntilIdle()

            // Expand Download lalu klik lagi agar collapse tetapi fokus tetap di Download
            val downloadNode = vm.uiState.value.leftPane.nodes.first { it.file.name == "Download" }
            vm.onNodeClick(PaneId.LEFT, downloadNode)
            advanceUntilIdle()
            val expandedDownload = vm.uiState.value.leftPane.nodes.first { it.file.name == "Download" }
            vm.onNodeClick(PaneId.LEFT, expandedDownload)
            assertEquals(downloadPath, vm.uiState.value.leftPane.focusedPath)
            assertFalse(vm.uiState.value.leftPane.nodes.first { it.file.name == "Download" }.isExpanded)
            assertEquals(0 to 1, vm.uiState.value.leftPane.focusedDirChildCount)

            // Ubah isi Download di provider lalu refresh
            provider.setChildren(
                downloadPath,
                listOf(
                    VfsFile("app.apk", "$downloadPath/app.apk", false, 2048L, 2000L, "local"),
                    VfsFile("Baru", "$downloadPath/Baru", true, 0L, 3000L, "local")
                )
            )
            vm.onRefresh(PaneId.LEFT)
            advanceUntilIdle()

            // Tetap collapse, hitungan header fokus terbarui, dan expand langsung menampilkan data baru
            val afterRefresh = vm.uiState.value.leftPane
            assertFalse(afterRefresh.nodes.first { it.file.name == "Download" }.isExpanded)
            assertEquals(1 to 1, afterRefresh.focusedDirChildCount)

            vm.onNodeClick(PaneId.LEFT, afterRefresh.nodes.first { it.file.name == "Download" })
            advanceUntilIdle()
            assertTrue(vm.uiState.value.leftPane.nodes.any { it.file.name == "Baru" })
        } finally {
            env.close()
        }
    }
}
