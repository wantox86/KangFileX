package com.wantox86.kangfilex.presentation.model

import com.wantox86.kangfilex.domain.model.StorageVolumeInfo

data class PaneUiState(
    val paneId: PaneId,
    val storageVolumes: List<StorageVolumeInfo> = emptyList(),
    val activeVolume: StorageVolumeInfo? = null,
    val focusedPath: String? = null,
    val breadcrumbs: List<BreadcrumbSegment> = emptyList(),
    val nodes: List<TreeNodeUiState> = emptyList(),
    val selectedIds: Set<String> = emptySet(),
    val focusedDirChildCount: Pair<Int, Int>? = null,
    val isAllInFocusedDirSelected: Boolean = false,
    val isClearActionMode: Boolean = false,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val focusedProviderId: String? = null,
    val focusedDisplayUri: String? = null
) {
    val selectedCount: Int get() = selectedIds.size
    val hasSelection: Boolean get() = selectedIds.isNotEmpty()
}

enum class ServerActionKind {
    DELETE,
    DISCONNECT,
    EDIT
}

data class PendingServerAction(
    val serverId: String,
    val kind: ServerActionKind
)

data class MainUiState(
    val leftPane: PaneUiState = PaneUiState(PaneId.LEFT),
    val rightPane: PaneUiState = PaneUiState(PaneId.RIGHT),
    val activePane: PaneId = PaneId.LEFT,
    val hasStoragePermission: Boolean = false,
    val clipboard: ClipboardState? = null,
    val fileOpDialog: FileOpDialogState? = null,
    val servers: List<ServerUiItem> = emptyList(),
    val serverForm: ServerFormState? = null,
    val pendingServerAction: PendingServerAction? = null,
    val knownHostsOpen: Boolean = false,
    val openFile: OpenFileUiState? = null,
    /** File siap dibuka; dikonsumsi layar (saat RESUMED) lalu dilaporkan lewat onOpenLaunchResult. */
    val pendingLaunch: com.wantox86.kangfilex.domain.open.OpenRequest? = null
) {
    val hasClipboardItems: Boolean get() = clipboard?.items?.isNotEmpty() == true

    fun pane(id: PaneId): PaneUiState = when (id) {
        PaneId.LEFT -> leftPane
        PaneId.RIGHT -> rightPane
    }

    val activePaneState: PaneUiState get() = pane(activePane)
}
