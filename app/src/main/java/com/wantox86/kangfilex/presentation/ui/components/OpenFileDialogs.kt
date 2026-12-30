package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wantox86.kangfilex.presentation.model.OpenFileUiState
import com.wantox86.kangfilex.util.Formatters

@Composable
fun OpenFileDialogHost(
    state: OpenFileUiState?,
    onConfirmLarge: () -> Unit,
    onCancelDownload: () -> Unit,
    onShare: (OpenFileUiState.NoApp) -> Unit,
    onDismiss: () -> Unit,
    onStream: () -> Unit = {},
    onStreamDownload: () -> Unit = {}
) {
    when (state) {
        null -> Unit
        is OpenFileUiState.ConfirmLarge -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Unduh file besar?") },
            text = {
                Text(
                    "${state.file.name} berukuran ${Formatters.formatFileSize(state.file.size)}. " +
                        "File harus diunduh dulu ke penyimpanan sementara sebelum dibuka."
                )
            },
            confirmButton = { TextButton(onClick = onConfirmLarge) { Text("Unduh & Buka") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Batal") } }
        )
        is OpenFileUiState.ChooseStream -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Buka video") },
            text = {
                Text("${state.file.name} (${Formatters.formatFileSize(state.file.size)})")
            },
            confirmButton = { TextButton(onClick = onStream) { Text("Putar langsung") } },
            dismissButton = { TextButton(onClick = onStreamDownload) { Text("Unduh dulu") } }
        )
        is OpenFileUiState.Downloading -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Mengunduh untuk dibuka") },
            text = {
                Column {
                    Text(state.fileName, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(12.dp))
                    if (state.totalBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { (state.bytesDone.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(8.dp))
                        Text("${Formatters.formatFileSize(state.bytesDone)} / ${Formatters.formatFileSize(state.totalBytes)}")
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        Text(Formatters.formatFileSize(state.bytesDone))
                    }
                }
            },
            confirmButton = { TextButton(onClick = onCancelDownload) { Text("Batal") } }
        )
        is OpenFileUiState.NoApp -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Tidak ada aplikasi untuk membuka file ini") },
            text = {
                val ext = state.request.extension.ifEmpty { "(tanpa ekstensi)" }
                Text("${state.request.displayName}\nEkstensi: $ext")
            },
            confirmButton = { TextButton(onClick = { onShare(state) }) { Text("Bagikan") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Tutup") } }
        )
    }
}
