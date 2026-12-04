package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wantox86.kangfilex.presentation.model.BreadcrumbSegment
import com.wantox86.kangfilex.presentation.model.PaneUiState
import com.wantox86.kangfilex.presentation.model.ServerUiItem
import com.wantox86.kangfilex.presentation.model.TreeNodeUiState
import com.wantox86.kangfilex.presentation.ui.theme.KangColors

@Composable
fun FilePane(
    paneState: PaneUiState,
    isActivePane: Boolean,
    hasStoragePermission: Boolean,
    listState: LazyListState,
    onPaneFocused: () -> Unit,
    onRequestPermission: () -> Unit,
    onBreadcrumbClick: (BreadcrumbSegment) -> Unit,
    onNodeClick: (TreeNodeUiState) -> Unit,
    onNodeCheckboxToggle: (String) -> Unit,
    servers: List<ServerUiItem>,
    serverActions: ServerPaneActions,
    modifier: Modifier = Modifier
) {
    val serverSectionsState = rememberServerSectionsState(
        paneId = paneState.paneId,
        servers = servers
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(KangColors.Background)
            .clickable(
                interactionSource = null,
                indication = null,
                onClick = onPaneFocused
            )
    ) {
        // Active pane top accent bar
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .background(if (isActivePane) KangColors.AccentOrange else KangColors.Divider)
        )

        BreadcrumbBar(
            segments = paneState.breadcrumbs,
            isActivePane = isActivePane,
            onSegmentClick = onBreadcrumbClick
        )

        HorizontalDivider(color = KangColors.Divider, thickness = 1.dp)

        StorageHeader(
            focusedPath = paneState.focusedDisplayUri ?: paneState.focusedPath,
            volume = paneState.activeVolume,
            childCount = paneState.focusedDirChildCount
        )

        if (paneState.isLoading) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = KangColors.AccentOrange,
                trackColor = KangColors.Divider
            )
        } else {
            HorizontalDivider(color = KangColors.Divider, thickness = 1.dp)
        }

        if (!hasStoragePermission) {
            PermissionBanner(onRequestPermissionClick = onRequestPermission)
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            items(
                items = paneState.nodes,
                key = { it.id }
            ) { node ->
                TreeNodeItem(
                    node = node,
                    isActivePane = isActivePane,
                    onNodeClick = { onNodeClick(node) },
                    onCheckboxToggle = { onNodeCheckboxToggle(node.id) }
                )
            }

            // Network Protocol Root Sections (SMB, FTP/FTPS, SFTP)
            item(key = "network_header_${paneState.paneId}") {
                Column(modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)) {
                    HorizontalDivider(color = KangColors.Divider, thickness = 1.dp)
                    Text(
                        text = "JARINGAN & SERVER",
                        style = MaterialTheme.typography.labelSmall,
                        color = KangColors.TextMuted,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            serverSections(
                paneId = paneState.paneId,
                servers = servers,
                state = serverSectionsState,
                actions = serverActions
            )

            item(key = "bottom_spacer_${paneState.paneId}") {
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    serverSectionsState.pendingDelete?.let { target ->
        // Dihitung ulang tiap recomposition (tidak di-cache) agar status transfer tidak basi.
        val inUse = serverActions.isServerInUse(target.config.id)
        ServerDeleteConfirmDialog(
            server = target,
            inUse = inUse,
            onConfirm = {
                serverSectionsState.onDismissDelete()
                serverActions.onDelete(target.config.id)
            },
            onDismiss = serverSectionsState.onDismissDelete
        )
    }
}
