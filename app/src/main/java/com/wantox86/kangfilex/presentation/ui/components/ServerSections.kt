package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lan
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wantox86.kangfilex.domain.model.displayUri
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.model.RootNetworkSection
import com.wantox86.kangfilex.presentation.model.ServerConnectionStatus
import com.wantox86.kangfilex.presentation.model.ServerUiItem
import com.wantox86.kangfilex.presentation.ui.theme.KangColors

internal const val SERVER_IN_USE_WARNING =
    "Server ini sedang dipakai transfer; transfer akan dibatalkan."
internal const val SERVER_DISCONNECT_IN_USE_MESSAGE =
    "Server ini sedang dipakai transfer; transfer akan dibatalkan. Lanjut putuskan?"
internal const val SERVER_EDIT_IN_USE_MESSAGE =
    "Server ini sedang dipakai transfer; menyimpan perubahan akan membatalkan transfer. Lanjut edit?"

data class ServerPaneActions(
    val onAddServer: (RootNetworkSection) -> Unit,
    val onServerClick: (String) -> Unit,
    val onConnect: (String) -> Unit,
    val onDisconnect: (String) -> Unit,
    val onEdit: (String) -> Unit,
    val onDelete: (String) -> Unit,
    val isServerInUse: (String) -> Boolean = { false }
)

class ServerSectionsState(
    private val expandedMap: Map<RootNetworkSection, Boolean>,
    private val onToggleSection: (RootNetworkSection) -> Unit,
    val pendingDelete: ServerUiItem?,
    val onRequestDelete: (ServerUiItem) -> Unit,
    val onDismissDelete: () -> Unit
) {
    fun isExpanded(section: RootNetworkSection): Boolean = expandedMap[section] == true
    fun toggle(section: RootNetworkSection) = onToggleSection(section)
}

@Composable
fun rememberServerSectionsState(
    paneId: PaneId,
    servers: List<ServerUiItem>
): ServerSectionsState {
    val smbHasConnected = servers.any {
        RootNetworkSection.SMB.matches(it.config.protocol) &&
            it.status == ServerConnectionStatus.CONNECTED
    }
    val ftpHasConnected = servers.any {
        RootNetworkSection.FTP.matches(it.config.protocol) &&
            it.status == ServerConnectionStatus.CONNECTED
    }

    var smbExpanded by rememberSaveable(paneId, RootNetworkSection.SMB) {
        mutableStateOf(smbHasConnected)
    }
    var smbUserToggled by rememberSaveable(paneId, RootNetworkSection.SMB, "toggled") {
        mutableStateOf(false)
    }
    LaunchedEffect(smbHasConnected) {
        if (smbHasConnected && !smbUserToggled) {
            smbExpanded = true
        }
    }

    var ftpExpanded by rememberSaveable(paneId, RootNetworkSection.FTP) {
        mutableStateOf(ftpHasConnected)
    }
    var ftpUserToggled by rememberSaveable(paneId, RootNetworkSection.FTP, "toggled") {
        mutableStateOf(false)
    }
    LaunchedEffect(ftpHasConnected) {
        if (ftpHasConnected && !ftpUserToggled) {
            ftpExpanded = true
        }
    }

    var pendingDeleteId by rememberSaveable(paneId, "pending_delete") {
        mutableStateOf<String?>(null)
    }
    val pendingDelete = remember(pendingDeleteId, servers) {
        pendingDeleteId?.let { id -> servers.firstOrNull { it.config.id == id } }
    }

    return ServerSectionsState(
        expandedMap = mapOf(
            RootNetworkSection.SMB to smbExpanded,
            RootNetworkSection.FTP to ftpExpanded
        ),
        onToggleSection = { section ->
            when (section) {
                RootNetworkSection.SMB -> {
                    smbUserToggled = true
                    smbExpanded = !smbExpanded
                }
                RootNetworkSection.FTP -> {
                    ftpUserToggled = true
                    ftpExpanded = !ftpExpanded
                }
                RootNetworkSection.SFTP -> Unit
            }
        },
        pendingDelete = pendingDelete,
        onRequestDelete = { pendingDeleteId = it.config.id },
        onDismissDelete = { pendingDeleteId = null }
    )
}

fun LazyListScope.serverSections(
    paneId: PaneId,
    servers: List<ServerUiItem>,
    state: ServerSectionsState,
    actions: ServerPaneActions
) {
    for (section in RootNetworkSection.entries) {
        if (section == RootNetworkSection.SFTP) {
            item(key = "net_${paneId}_${section}") {
                InactiveNetworkSectionItem(
                    section = section,
                    onClick = { actions.onAddServer(RootNetworkSection.SFTP) }
                )
            }
            continue
        }

        val sectionServers = servers.filter { section.matches(it.config.protocol) }
        val expanded = state.isExpanded(section)

        item(key = "net_${paneId}_${section}") {
            ActiveNetworkSectionHeader(
                section = section,
                serverCount = sectionServers.size,
                isExpanded = expanded,
                onToggle = { state.toggle(section) }
            )
        }

        if (expanded) {
            items(
                items = sectionServers,
                key = { "srv_${paneId}_${it.config.id}" }
            ) { serverItem ->
                ServerRowItem(
                    item = serverItem,
                    onClick = { actions.onServerClick(serverItem.config.id) },
                    onConnect = { actions.onConnect(serverItem.config.id) },
                    onDisconnect = { actions.onDisconnect(serverItem.config.id) },
                    onEdit = { actions.onEdit(serverItem.config.id) },
                    onDeleteRequest = { state.onRequestDelete(serverItem) },
                    isInUse = { actions.isServerInUse(serverItem.config.id) }
                )
            }

            item(key = "add_${paneId}_${section}") {
                AddServerRowItem(
                    onClick = { actions.onAddServer(section) }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerDeleteConfirmDialog(
    server: ServerUiItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    inUse: Boolean = false
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = KangColors.Surface,
        titleContentColor = KangColors.TextPrimary,
        textContentColor = KangColors.TextSecondary,
        title = {
            Text(
                text = "Hapus Server",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = KangColors.TextPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "Hapus server '${server.config.label}'? Password tersimpan juga ikut dihapus.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = KangColors.TextPrimary
                )
                if (inUse) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = SERVER_IN_USE_WARNING,
                        style = MaterialTheme.typography.bodyMedium,
                        color = KangColors.ErrorRed
                    )
                }
            }
        },
        confirmButton = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Batal", color = KangColors.TextSecondary)
                }
                Button(
                    onClick = onConfirm,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = KangColors.ErrorRed,
                        contentColor = KangColors.TextPrimary
                    )
                ) {
                    Text("Hapus", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerInUseConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = KangColors.Surface,
        titleContentColor = KangColors.TextPrimary,
        textContentColor = KangColors.TextSecondary,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = KangColors.TextPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = KangColors.TextPrimary
                )
            }
        },
        confirmButton = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onDismiss) {
                    Text("Batal", color = KangColors.TextSecondary)
                }
                Button(
                    onClick = onConfirm,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = KangColors.ErrorRed,
                        contentColor = KangColors.TextPrimary
                    )
                ) {
                    Text(confirmLabel, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    )
}

@Composable
private fun ActiveNetworkSectionHeader(
    section: RootNetworkSection,
    serverCount: Int,
    isExpanded: Boolean,
    onToggle: () -> Unit
) {
    val icon = when (section) {
        RootNetworkSection.SMB -> Icons.Default.Lan
        RootNetworkSection.FTP -> Icons.Default.CloudQueue
        RootNetworkSection.SFTP -> Icons.Default.Terminal
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(KangColors.Surface.copy(alpha = 0.85f))
            .clickable(onClick = onToggle)
            .heightIn(min = 48.dp)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = section.title,
            tint = KangColors.NetworkGreen,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = section.title,
                style = MaterialTheme.typography.bodyMedium,
                color = KangColors.TextPrimary,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = section.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = KangColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(KangColors.SurfaceElevated)
                .padding(horizontal = 7.dp, vertical = 2.dp)
        ) {
            Text(
                text = serverCount.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = KangColors.TextSecondary,
                fontWeight = FontWeight.SemiBold
            )
        }
        Spacer(modifier = Modifier.width(4.dp))
        Icon(
            imageVector = if (isExpanded) {
                Icons.Default.KeyboardArrowDown
            } else {
                Icons.AutoMirrored.Filled.KeyboardArrowRight
            },
            contentDescription = if (isExpanded) "Tutup" else "Buka",
            tint = if (isExpanded) KangColors.AccentOrange else KangColors.TextSecondary,
            modifier = Modifier.size(20.dp)
        )
    }
}

private enum class PendingInUseAction {
    DISCONNECT,
    EDIT
}

@Composable
private fun ServerRowItem(
    item: ServerUiItem,
    onClick: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onEdit: () -> Unit,
    onDeleteRequest: () -> Unit,
    isInUse: () -> Boolean
) {
    var menuExpanded by remember { mutableStateOf(false) }
    var pendingInUseActionName by rememberSaveable(item.config.id) { mutableStateOf<String?>(null) }

    val (statusLabel, statusTextColor, statusBgColor) = when (item.status) {
        ServerConnectionStatus.CONNECTED -> Triple(
            "Terhubung",
            KangColors.NetworkGreen,
            KangColors.NetworkGreen.copy(alpha = 0.16f)
        )
        ServerConnectionStatus.CONNECTING -> Triple(
            "Menghubungkan…",
            KangColors.AccentOrange,
            KangColors.AccentOrange.copy(alpha = 0.16f)
        )
        ServerConnectionStatus.DISCONNECTED -> Triple(
            "Terputus",
            KangColors.TextMuted,
            KangColors.SurfaceElevated
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(KangColors.Surface.copy(alpha = 0.55f))
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(start = 10.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.config.label,
                style = MaterialTheme.typography.bodyMedium,
                color = KangColors.TextPrimary,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = item.config.displayUri(),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = KangColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(statusBgColor)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusTextColor,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        Box {
            IconButton(
                onClick = { menuExpanded = true },
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "Menu server ${item.config.label}",
                    tint = KangColors.TextSecondary
                )
            }

            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
                containerColor = KangColors.SurfaceElevated
            ) {
                val isConnected = item.status == ServerConnectionStatus.CONNECTED
                val isConnecting = item.status == ServerConnectionStatus.CONNECTING
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (isConnected) "Putuskan" else "Hubungkan",
                            color = if (isConnecting) KangColors.TextMuted else KangColors.TextPrimary
                        )
                    },
                    enabled = !isConnecting,
                    onClick = {
                        menuExpanded = false
                        if (isConnected) {
                            if (isInUse()) {
                                pendingInUseActionName = PendingInUseAction.DISCONNECT.name
                            } else {
                                onDisconnect()
                            }
                        } else {
                            onConnect()
                        }
                    }
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Edit",
                            color = KangColors.TextPrimary
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        if (isInUse()) {
                            pendingInUseActionName = PendingInUseAction.EDIT.name
                        } else {
                            onEdit()
                        }
                    }
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "Hapus",
                            color = KangColors.ErrorRed
                        )
                    },
                    onClick = {
                        menuExpanded = false
                        onDeleteRequest()
                    }
                )
            }
        }
    }

    val activePendingAction = pendingInUseActionName?.let { saved ->
        PendingInUseAction.entries.firstOrNull { it.name == saved }
    }
    if (activePendingAction != null) {
        when (activePendingAction) {
            PendingInUseAction.DISCONNECT -> ServerInUseConfirmDialog(
                title = "Putuskan Server",
                message = SERVER_DISCONNECT_IN_USE_MESSAGE,
                confirmLabel = "Putuskan",
                onConfirm = {
                    pendingInUseActionName = null
                    onDisconnect()
                },
                onDismiss = { pendingInUseActionName = null }
            )
            PendingInUseAction.EDIT -> ServerInUseConfirmDialog(
                title = "Edit Server",
                message = SERVER_EDIT_IN_USE_MESSAGE,
                confirmLabel = "Edit",
                onConfirm = {
                    pendingInUseActionName = null
                    onEdit()
                },
                onDismiss = { pendingInUseActionName = null }
            )
        }
    }
}

@Composable
private fun AddServerRowItem(
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 4.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(KangColors.SurfaceElevated.copy(alpha = 0.6f))
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Add,
            contentDescription = "Tambah Server",
            tint = KangColors.AccentOrange,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "Tambah Server",
            style = MaterialTheme.typography.bodyMedium,
            color = KangColors.AccentOrange,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun InactiveNetworkSectionItem(
    section: RootNetworkSection,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 6.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(KangColors.Surface.copy(alpha = 0.7f))
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.Terminal,
            contentDescription = section.title,
            tint = KangColors.NetworkGreen,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = section.title,
                style = MaterialTheme.typography.bodyMedium,
                color = KangColors.TextPrimary,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = section.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = KangColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(KangColors.SurfaceElevated)
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(
                text = section.targetPhase,
                style = MaterialTheme.typography.labelSmall,
                color = KangColors.TextMuted
            )
        }
    }
}
