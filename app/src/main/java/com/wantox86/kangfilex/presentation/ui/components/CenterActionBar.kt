package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.FileCopy
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wantox86.kangfilex.presentation.model.PaneId
import com.wantox86.kangfilex.presentation.ui.theme.KangColors

@Composable
fun CenterActionBar(
    activePane: PaneId,
    hasSelection: Boolean,
    isClearActionMode: Boolean,
    hasClipboardItems: Boolean,
    onDirectionClick: () -> Unit,
    onUpDirClick: () -> Unit,
    onSelectAllOrClearClick: () -> Unit,
    onCopyClick: () -> Unit,
    onMoveClick: () -> Unit,
    onClipClick: () -> Unit,
    onPasteClick: () -> Unit,
    onRenameClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onNewFolderClick: () -> Unit,
    twoColumns: Boolean = false,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()

    val primaryButtons = listOf(
        // Phase 1 active: Up Dir
        ActionButtonSpec(
            icon = Icons.Default.KeyboardArrowUp,
            label = "Up Dir",
            enabled = true,
            highlight = false,
            onClick = onUpDirClick
        ),
        // Phase 2 actions
        ActionButtonSpec(
            icon = Icons.Default.FileCopy,
            label = "Copy",
            enabled = true,
            muted = !hasSelection,
            onClick = onCopyClick
        ),
        ActionButtonSpec(
            icon = Icons.AutoMirrored.Filled.DriveFileMove,
            label = "Move",
            enabled = true,
            muted = !hasSelection,
            onClick = onMoveClick
        ),
        ActionButtonSpec(
            icon = Icons.Default.ContentCopy,
            label = "Clip",
            enabled = true,
            muted = !hasSelection,
            onClick = onClipClick
        ),
        ActionButtonSpec(
            icon = Icons.Default.ContentPaste,
            label = "Paste",
            enabled = hasClipboardItems,
            muted = !hasClipboardItems,
            onClick = onPasteClick
        ),
        ActionButtonSpec(
            icon = Icons.Default.DriveFileRenameOutline,
            label = "Rename",
            enabled = true,
            muted = !hasSelection,
            onClick = onRenameClick
        ),
        ActionButtonSpec(
            icon = Icons.Default.Delete,
            label = "Delete",
            enabled = true,
            muted = !hasSelection,
            tintOverride = if (hasSelection) KangColors.ErrorRed else null,
            onClick = onDeleteClick
        ),
        ActionButtonSpec(
            icon = Icons.Default.CreateNewFolder,
            label = "New Dir",
            enabled = true,
            onClick = onNewFolderClick
        )
    )

    // Phase 1 active: Select All / Clear
    val selectAllOrClearButton = ActionButtonSpec(
        icon = if (isClearActionMode) Icons.Default.Deselect else Icons.Default.SelectAll,
        label = if (isClearActionMode) "Clear" else "Sel All",
        enabled = true,
        highlight = isClearActionMode,
        onClick = onSelectAllOrClearClick
    )

    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(KangColors.ActionBarBackground)
            .verticalScroll(scrollState)
            .padding(vertical = if (twoColumns) 4.dp else 6.dp, horizontal = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (twoColumns) 2.dp else 4.dp)
    ) {
        // Direction indicator (shows target pane for Copy/Move; also taps to switch pane)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(KangColors.AccentOrangeSubtle)
                .clickable(onClick = onDirectionClick)
                .padding(vertical = if (twoColumns) 5.dp else 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = if (activePane == PaneId.LEFT) {
                        Icons.AutoMirrored.Filled.ArrowForward
                    } else {
                        Icons.AutoMirrored.Filled.ArrowBack
                    },
                    contentDescription = "Arah Transfer",
                    tint = KangColors.AccentOrange,
                    modifier = Modifier.size(20.dp)
                )
                Text(
                    text = if (activePane == PaneId.LEFT) "Ke R" else "Ke L",
                    style = MaterialTheme.typography.labelSmall,
                    color = KangColors.AccentOrange,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        HorizontalDivider(color = KangColors.Divider, thickness = 1.dp)

        if (twoColumns) {
            val allButtons = primaryButtons + selectAllOrClearButton
            allButtons.chunked(2).forEach { rowButtons ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    ActionBarButton(
                        spec = rowButtons[0],
                        verticalPadding = 4.dp,
                        modifier = Modifier.weight(1f)
                    )
                    if (rowButtons.size > 1) {
                        ActionBarButton(
                            spec = rowButtons[1],
                            verticalPadding = 4.dp,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        } else {
            primaryButtons.forEach { spec ->
                ActionBarButton(spec = spec)
            }

            HorizontalDivider(color = KangColors.Divider, thickness = 1.dp)

            ActionBarButton(spec = selectAllOrClearButton)
        }

        Spacer(modifier = Modifier.height(if (twoColumns) 4.dp else 8.dp))
    }
}

private data class ActionButtonSpec(
    val icon: ImageVector,
    val label: String,
    val enabled: Boolean,
    val highlight: Boolean = false,
    val muted: Boolean = false,
    val tintOverride: Color? = null,
    val onClick: () -> Unit
)

@Composable
private fun ActionBarButton(
    spec: ActionButtonSpec,
    modifier: Modifier = Modifier,
    verticalPadding: Dp = 7.dp
) {
    val contentColor = when {
        !spec.enabled -> KangColors.TextMuted.copy(alpha = 0.45f)
        spec.tintOverride != null -> spec.tintOverride
        spec.highlight -> KangColors.AccentOrange
        spec.muted -> KangColors.TextSecondary
        else -> KangColors.TextPrimary
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(if (spec.highlight) KangColors.AccentOrangeSubtle else Color.Transparent)
            .clickable(enabled = spec.enabled, onClick = spec.onClick)
            .padding(vertical = verticalPadding, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = spec.icon,
            contentDescription = spec.label,
            tint = contentColor,
            modifier = Modifier.size(19.dp)
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = spec.label,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            textAlign = TextAlign.Center
        )
    }
}
