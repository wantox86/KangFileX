package com.wantox86.kangfilex.presentation.ui

import androidx.compose.ui.platform.LocalContext
import android.app.Activity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.wantox86.kangfilex.presentation.model.MainUiState
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.ui.components.CenterActionBar
import com.wantox86.kangfilex.presentation.ui.components.FileOpDialogHost
import com.wantox86.kangfilex.presentation.ui.components.OpenFileDialogHost
import com.wantox86.kangfilex.util.ExternalFileOpener
import com.wantox86.kangfilex.presentation.ui.components.FilePane
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.presentation.ui.components.KangTopBar
import com.wantox86.kangfilex.presentation.ui.components.KnownHostsDialog
import com.wantox86.kangfilex.presentation.ui.components.TofuHostKeyDialog
import com.wantox86.kangfilex.presentation.ui.components.ServerActionDialogHost
import com.wantox86.kangfilex.presentation.ui.components.ServerFormDialog
import com.wantox86.kangfilex.presentation.ui.components.ServerPaneActions
import com.wantox86.kangfilex.presentation.ui.components.TransferDetailDialog
import com.wantox86.kangfilex.presentation.ui.components.TransferDialogsHost
import com.wantox86.kangfilex.presentation.ui.theme.KangColors
import com.wantox86.kangfilex.presentation.viewmodel.DualPaneViewModel
import com.wantox86.kangfilex.presentation.viewmodel.UiEvent
import kotlinx.coroutines.launch
import androidx.lifecycle.withResumed
import kotlin.math.roundToInt

/**
 * Layar utama dua panel.
 *
 * Perilaku snackbar hasil transfer: hanya satu snackbar tampil pada satu waktu. Snackbar baru
 * menutup snackbar sebelumnya, termasuk snackbar beraksi "Detail", sehingga tombol Detail milik
 * job lama hilang dari UI. Laporan job lama tetap tersimpan di ViewModel (maks 20 laporan) tetapi
 * saat ini belum ada jalur UI untuk membukanya kembali (mis. riwayat transfer); itu sengaja
 * tidak ditambahkan di KF-24 agar lingkup tidak melebar.
 */
@Composable
fun DualPaneScreen(
    viewModel: DualPaneViewModel,
    onRequestStoragePermission: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val transferState by viewModel.transferState.collectAsStateWithLifecycle()
    val transferDetail by viewModel.transferDetail.collectAsStateWithLifecycle()
    val serversInUse by viewModel.serversInUse.collectAsStateWithLifecycle()
    val hostKeyPrompt by viewModel.hostKeyPrompt.collectAsStateWithLifecycle()

    // TOFU fail-closed: UI hanya dianggap bisa bertanya saat layar benar-benar tampil (>= STARTED).
    val lifecycleOwner = LocalLifecycleOwner.current
    val hostActivity = LocalContext.current as? Activity
    DisposableEffect(lifecycleOwner, viewModel) {
        // Recreate karena rotasi/perubahan konfigurasi mendapat masa tenggang lebih panjang (prompt tidak hilang).
        fun detach() = viewModel.setHostKeyUiAttached(false, hostActivity?.isChangingConfigurations == true)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            viewModel.setHostKeyUiAttached(true)
        } else {
            detach()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setHostKeyUiAttached(true)
                Lifecycle.Event.ON_STOP -> detach()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            detach()
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val leftListState = rememberLazyListState()
    val rightListState = rememberLazyListState()
    val serverActions = remember(viewModel) {
        ServerPaneActions(
            onAddServer = viewModel::onAddServerClick,
            onServerClick = viewModel::onServerClick,
            onConnect = viewModel::onServerConnect,
            onDisconnect = viewModel::onServerDisconnectRequested,
            onEdit = viewModel::onServerEditRequested,
            onDeleteRequest = viewModel::onServerDeleteRequested
        )
    }

    // KF-37: luncurkan aplikasi lain hanya saat layar RESUMED (Android memblokir startActivity dari background).
    val context = androidx.compose.ui.platform.LocalContext.current
    val pendingLaunch = uiState.pendingLaunch
    if (pendingLaunch != null) {
        LaunchedEffect(pendingLaunch) {
            lifecycleOwner.lifecycle.withResumed {
                viewModel.onOpenLaunchResult(pendingLaunch, ExternalFileOpener.open(context, pendingLaunch))
            }
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is UiEvent.ShowSnackbar -> {
                    launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        if (event.actionLabel != null) {
                            val result = snackbarHostState.showSnackbar(
                                message = event.message,
                                actionLabel = event.actionLabel,
                                duration = SnackbarDuration.Long
                            )
                            if (result == SnackbarResult.ActionPerformed && event.detailJobId != null) {
                                viewModel.onTransferDetailOpen(event.detailJobId)
                            }
                        } else {
                            snackbarHostState.showSnackbar(
                                message = event.message,
                                duration = SnackbarDuration.Short
                            )
                        }
                    }
                }
                is UiEvent.ScrollToNode -> {
                    val targetList = if (event.paneId == PaneId.LEFT) leftListState else rightListState
                    launch {
                        targetList.animateScrollToItem(event.index.coerceAtLeast(0))
                    }
                }
            }
        }
    }

    val alwaysStream = viewModel.alwaysStream?.collectAsStateWithLifecycle()?.value

    Scaffold(
        containerColor = KangColors.Background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            KangTopBar(
                activePane = uiState.activePane,
                selectedCount = uiState.activePaneState.selectedCount,
                onBackUpClick = { viewModel.onUpDir() },
                onRefreshClick = { viewModel.onRefresh() },
                onTogglePaneClick = { viewModel.toggleActivePane() },
                onRefreshBothClick = { viewModel.onRefreshBoth() },
                onCollapseAllClick = { viewModel.onCollapseAll() },
                onAboutClick = { viewModel.onAboutClick() },
                onKnownHostsClick = { viewModel.onKnownHostsClick() },
                alwaysStream = alwaysStream,
                onAlwaysStreamChange = viewModel::setAlwaysStream
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            if (transferState.activeJob != null && !transferState.isProgressDialogVisible) {
                Text(
                    text = "Transfer berjalan — ketuk untuk lihat progres",
                    style = MaterialTheme.typography.labelMedium,
                    color = KangColors.AccentOrange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(KangColors.AccentOrangeSubtle)
                        .clickable { viewModel.onTransferShowProgress() }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                val isWideLayout = maxWidth >= 600.dp

                if (isWideLayout) {
                    LandscapeDualPaneContent(
                        uiState = uiState,
                        leftListState = leftListState,
                        rightListState = rightListState,
                        viewModel = viewModel,
                        serverActions = serverActions,
                        onRequestStoragePermission = onRequestStoragePermission
                    )
                } else {
                    PortraitSwipeDualPaneContent(
                        maxWidthDp = maxWidth,
                        screenWidthPx = constraints.maxWidth,
                        uiState = uiState,
                        leftListState = leftListState,
                        rightListState = rightListState,
                        viewModel = viewModel,
                        serverActions = serverActions,
                        onRequestStoragePermission = onRequestStoragePermission
                    )
                }
            }
        }
    }

    TransferDialogsHost(
        state = transferState,
        onMinimize = { viewModel.onTransferMinimize() },
        onCancel = { viewModel.onTransferCancel() },
        onResolveConflict = { viewModel.onResolveConflict(it) }
    )

    transferDetail?.let { report ->
        TransferDetailDialog(
            report = report,
            onDismiss = viewModel::onTransferDetailDismiss
        )
    }

    FileOpDialogHost(
        state = uiState.fileOpDialog,
        onNewFolderConfirm = { viewModel.onNewFolderConfirm(it) },
        onRenameConfirm = { viewModel.onRenameConfirm(it) },
        onDeleteConfirm = { viewModel.onDeleteConfirm() },
        onDismiss = { viewModel.onFileOpDialogDismiss() }
    )

    OpenFileDialogHost(
        state = uiState.openFile,
        onConfirmLarge = viewModel::onOpenLargeConfirm,
        onCancelDownload = viewModel::onOpenDownloadCancel,
        onShare = { noApp ->
            if (ExternalFileOpener.share(context, noApp.request) == com.wantox86.kangfilex.domain.open.OpenLaunchResult.FAILED) {
                viewModel.onOpenShareFailed(noApp.request)
            }
        },
        onDismiss = viewModel::onOpenDialogDismiss,
        onStream = viewModel::onOpenStream,
        onStreamDownload = viewModel::onOpenStreamDownload
    )

    uiState.serverForm?.let { formState ->
        val serverTest by viewModel.serverTest.collectAsStateWithLifecycle()
        val smbScan by viewModel.smbScan.collectAsStateWithLifecycle()
        val smbShares by viewModel.smbShares.collectAsStateWithLifecycle()
        ServerFormDialog(
            smbScan = smbScan,
            onSmbScan = viewModel::onSmbScanRequested,
            onSmbScanCancel = viewModel::onSmbScanCancel,
            smbShares = smbShares,
            onSmbListShares = viewModel::onSmbSharesRequested,
            onSmbSharesClear = viewModel::onSmbSharesClear,
            state = formState,
            onDismiss = viewModel::onServerFormDismiss,
            onSave = { config, password -> viewModel.saveServer(config, password) },
            testState = serverTest,
            onTest = viewModel::onServerTestRequested,
            onClearTest = { viewModel.onServerTestClear() }
        )
    }

    hostKeyPrompt?.let { pending ->
        TofuHostKeyDialog(
            prompt = pending.prompt,
            onDecision = { decision: HostKeyDecision -> viewModel.onHostKeyDecision(pending.id, decision) }
        )
    }

    if (uiState.knownHostsOpen) {
        val knownHosts by viewModel.knownHosts.collectAsStateWithLifecycle(initialValue = emptyList())
        KnownHostsDialog(
            hosts = knownHosts,
            onDelete = viewModel::onKnownHostDelete,
            onDismiss = viewModel::onKnownHostsDismiss
        )
    }

    ServerActionDialogHost(
        pending = uiState.pendingServerAction,
        servers = uiState.servers,
        serversInUse = serversInUse,
        onConfirm = viewModel::onServerActionConfirm,
        onDismiss = viewModel::onServerActionDismiss
    )
}

@Composable
private fun LandscapeDualPaneContent(
    uiState: MainUiState,
    leftListState: androidx.compose.foundation.lazy.LazyListState,
    rightListState: androidx.compose.foundation.lazy.LazyListState,
    viewModel: DualPaneViewModel,
    serverActions: ServerPaneActions,
    onRequestStoragePermission: () -> Unit
) {
    Row(modifier = Modifier.fillMaxSize()) {
        FilePane(
            paneState = uiState.leftPane,
            isActivePane = uiState.activePane == PaneId.LEFT,
            hasStoragePermission = uiState.hasStoragePermission,
            listState = leftListState,
            onPaneFocused = { viewModel.setActivePane(PaneId.LEFT) },
            onRequestPermission = onRequestStoragePermission,
            onBreadcrumbClick = { viewModel.onBreadcrumbClick(PaneId.LEFT, it) },
            onNodeClick = { viewModel.onNodeClick(PaneId.LEFT, it) },
            onNodeCheckboxToggle = { viewModel.onNodeCheckboxToggle(PaneId.LEFT, it) },
            servers = uiState.servers,
            serverActions = serverActions,
            modifier = Modifier.weight(0.42f)
        )

        VerticalDivider(color = KangColors.Divider, thickness = 1.dp)

        CenterActionBar(
            activePane = uiState.activePane,
            hasSelection = uiState.activePaneState.hasSelection,
            isClearActionMode = uiState.activePaneState.isClearActionMode,
            hasClipboardItems = uiState.hasClipboardItems,
            onDirectionClick = { viewModel.toggleActivePane() },
            onUpDirClick = { viewModel.onUpDir() },
            onSelectAllOrClearClick = { viewModel.onSelectAllOrClear() },
            onCopyClick = { viewModel.onCopyClick() },
            onMoveClick = { viewModel.onMoveClick() },
            onClipClick = { viewModel.onClipClick() },
            onPasteClick = { viewModel.onPasteClick() },
            onRenameClick = { viewModel.onRenameClick() },
            onDeleteClick = { viewModel.onDeleteClick() },
            onNewFolderClick = { viewModel.onNewFolderClick() },
            twoColumns = true,
            modifier = Modifier.weight(0.16f)
        )

        VerticalDivider(color = KangColors.Divider, thickness = 1.dp)

        FilePane(
            paneState = uiState.rightPane,
            isActivePane = uiState.activePane == PaneId.RIGHT,
            hasStoragePermission = uiState.hasStoragePermission,
            listState = rightListState,
            onPaneFocused = { viewModel.setActivePane(PaneId.RIGHT) },
            onRequestPermission = onRequestStoragePermission,
            onBreadcrumbClick = { viewModel.onBreadcrumbClick(PaneId.RIGHT, it) },
            onNodeClick = { viewModel.onNodeClick(PaneId.RIGHT, it) },
            onNodeCheckboxToggle = { viewModel.onNodeCheckboxToggle(PaneId.RIGHT, it) },
            servers = uiState.servers,
            serverActions = serverActions,
            modifier = Modifier.weight(0.42f)
        )
    }
}

@Composable
private fun PortraitSwipeDualPaneContent(
    maxWidthDp: androidx.compose.ui.unit.Dp,
    screenWidthPx: Int,
    uiState: MainUiState,
    leftListState: androidx.compose.foundation.lazy.LazyListState,
    rightListState: androidx.compose.foundation.lazy.LazyListState,
    viewModel: DualPaneViewModel,
    serverActions: ServerPaneActions,
    onRequestStoragePermission: () -> Unit
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val barWidthDp = (maxWidthDp * 0.16f).coerceIn(58.dp, 72.dp)
    val barWidthPx = with(density) { barWidthDp.roundToPx() }.coerceIn(0, screenWidthPx)
    val paneWidthPx = (screenWidthPx - barWidthPx).coerceAtLeast(1)
    val paneWidthPxFloat = paneWidthPx.toFloat()

    // offset = 0f -> Left Pane [0, W - A] + Center Action Bar [W - A, W]
    // offset = -(W - A) -> Center Action Bar [0, A] + Right Pane [A, W]
    val offsetX = remember {
        Animatable(if (uiState.activePane == PaneId.LEFT) 0f else -paneWidthPxFloat)
    }

    LaunchedEffect(uiState.activePane, paneWidthPxFloat) {
        val target = if (uiState.activePane == PaneId.LEFT) 0f else -paneWidthPxFloat
        if (offsetX.value != target) {
            offsetX.animateTo(
                targetValue = target,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            )
        }
    }

    val dragState = rememberDraggableState { delta ->
        scope.launch {
            val clamped = (offsetX.value + delta).coerceIn(-paneWidthPxFloat, 0f)
            offsetX.snapTo(clamped)
        }
    }

    Layout(
        content = {
            FilePane(
                paneState = uiState.leftPane,
                isActivePane = uiState.activePane == PaneId.LEFT,
                hasStoragePermission = uiState.hasStoragePermission,
                listState = leftListState,
                onPaneFocused = { viewModel.setActivePane(PaneId.LEFT) },
                onRequestPermission = onRequestStoragePermission,
                onBreadcrumbClick = { viewModel.onBreadcrumbClick(PaneId.LEFT, it) },
                onNodeClick = { viewModel.onNodeClick(PaneId.LEFT, it) },
                onNodeCheckboxToggle = { viewModel.onNodeCheckboxToggle(PaneId.LEFT, it) },
                servers = uiState.servers,
                serverActions = serverActions
            )

            CenterActionBar(
                activePane = uiState.activePane,
                hasSelection = uiState.activePaneState.hasSelection,
                isClearActionMode = uiState.activePaneState.isClearActionMode,
                hasClipboardItems = uiState.hasClipboardItems,
                onDirectionClick = { viewModel.toggleActivePane() },
                onUpDirClick = { viewModel.onUpDir() },
                onSelectAllOrClearClick = { viewModel.onSelectAllOrClear() },
                onCopyClick = { viewModel.onCopyClick() },
                onMoveClick = { viewModel.onMoveClick() },
                onClipClick = { viewModel.onClipClick() },
                onPasteClick = { viewModel.onPasteClick() },
                onRenameClick = { viewModel.onRenameClick() },
                onDeleteClick = { viewModel.onDeleteClick() },
                onNewFolderClick = { viewModel.onNewFolderClick() }
            )

            FilePane(
                paneState = uiState.rightPane,
                isActivePane = uiState.activePane == PaneId.RIGHT,
                hasStoragePermission = uiState.hasStoragePermission,
                listState = rightListState,
                onPaneFocused = { viewModel.setActivePane(PaneId.RIGHT) },
                onRequestPermission = onRequestStoragePermission,
                onBreadcrumbClick = { viewModel.onBreadcrumbClick(PaneId.RIGHT, it) },
                onNodeClick = { viewModel.onNodeClick(PaneId.RIGHT, it) },
                onNodeCheckboxToggle = { viewModel.onNodeCheckboxToggle(PaneId.RIGHT, it) },
                servers = uiState.servers,
                serverActions = serverActions
            )
        },
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .draggable(
                state = dragState,
                orientation = Orientation.Horizontal,
                onDragStopped = { velocity ->
                    val targetPane = when {
                        velocity < -500f -> PaneId.RIGHT
                        velocity > 500f -> PaneId.LEFT
                        offsetX.value < -paneWidthPxFloat / 2f -> PaneId.RIGHT
                        else -> PaneId.LEFT
                    }
                    viewModel.setActivePane(targetPane)
                    val targetOffset = if (targetPane == PaneId.LEFT) 0f else -paneWidthPxFloat
                    scope.launch {
                        offsetX.animateTo(
                            targetValue = targetOffset,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMedium
                            )
                        )
                    }
                }
            )
    ) { measurables, constraints ->
        val screenWidth = constraints.maxWidth
        val screenHeight = constraints.maxHeight
        val actualBarWidth = barWidthPx.coerceIn(0, screenWidth)
        val actualPaneWidth = (screenWidth - actualBarWidth).coerceAtLeast(0)

        val leftPlaceable = measurables[0].measure(
            Constraints.fixed(width = actualPaneWidth, height = screenHeight)
        )
        val barPlaceable = measurables[1].measure(
            Constraints.fixed(width = actualBarWidth, height = screenHeight)
        )
        val rightPlaceable = measurables[2].measure(
            Constraints.fixed(width = actualPaneWidth, height = screenHeight)
        )

        layout(screenWidth, screenHeight) {
            val x = offsetX.value.roundToInt().coerceIn(-actualPaneWidth, 0)
            leftPlaceable.place(x = x, y = 0)
            barPlaceable.place(x = x + actualPaneWidth, y = 0)
            rightPlaceable.place(x = x + actualPaneWidth + actualBarWidth, y = 0)
        }
    }
}
