package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wantox86.kangfilex.data.net.DiscoveredSmbServer
import com.wantox86.kangfilex.presentation.model.DisplayNames
import com.wantox86.kangfilex.presentation.model.SmbScanState
import com.wantox86.kangfilex.presentation.model.SmbShareListState
import com.wantox86.kangfilex.presentation.ui.theme.KangColors

/** Tombol scan jaringan beserta hasilnya; tap hasil memanggil [onPick]. */
@Composable
internal fun SmbScanSection(
    state: SmbScanState,
    onScan: () -> Unit,
    onCancel: () -> Unit,
    onPick: (DiscoveredSmbServer) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DiscoveryButton(
            running = state.running,
            idleText = "Scan jaringan",
            runningText = "Batalkan scan (${state.scanned}/${state.total})",
            onClick = if (state.running) onCancel else onScan
        )
        state.message?.let { DiscoveryMessage(it) }
        for (server in state.servers) {
            DiscoveryItem(
                title = server.address,
                subtitle = server.name?.let(DisplayNames::safe),
                onClick = { onPick(server) }
            )
        }
    }
}

/** Tombol ambil daftar share beserta hasilnya; tap nama memanggil [onPick]. */
@Composable
internal fun SmbShareSection(
    state: SmbShareListState,
    onLoad: () -> Unit,
    onCancel: () -> Unit,
    onPick: (String) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DiscoveryButton(
            running = state.running,
            idleText = "Lihat daftar share",
            runningText = "Batalkan",
            onClick = if (state.running) onCancel else onLoad
        )
        state.message?.let { DiscoveryMessage(it) }
        for (share in state.shares) {
            DiscoveryItem(title = DisplayNames.safe(share), subtitle = null, onClick = { onPick(share) })
        }
    }
}

@Composable
private fun DiscoveryButton(running: Boolean, idleText: String, runningText: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = KangColors.TextPrimary)
    ) {
        if (running) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                strokeWidth = 2.dp,
                color = KangColors.AccentOrange
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(if (running) runningText else idleText)
    }
}

@Composable
private fun DiscoveryMessage(text: String) {
    Text(text = text, style = MaterialTheme.typography.bodySmall, color = KangColors.TextSecondary)
}

@Composable
private fun DiscoveryItem(title: String, subtitle: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(KangColors.SurfaceElevated)
            .clickable(onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = KangColors.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = KangColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
