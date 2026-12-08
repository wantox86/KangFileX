package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wantox86.kangfilex.data.transfer.TransferReport
import com.wantox86.kangfilex.presentation.model.DisplayNames
import com.wantox86.kangfilex.presentation.ui.theme.KangColors

@Composable
fun TransferDetailDialog(
    report: TransferReport,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = KangColors.Surface,
        titleContentColor = KangColors.TextPrimary,
        textContentColor = KangColors.TextSecondary,
        title = {
            Text(
                text = "Detail transfer",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = KangColors.TextPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = DisplayNames.safe(report.title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = KangColors.TextPrimary
                )
                if (report.summary.isNotBlank() && report.summary != report.title) {
                    Text(
                        text = DisplayNames.safe(report.summary),
                        style = MaterialTheme.typography.bodyMedium,
                        color = KangColors.TextSecondary
                    )
                }
                report.items.forEach { item ->
                    Text(
                        text = DisplayNames.safe(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = KangColors.TextSecondary
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "Tutup",
                    color = KangColors.AccentOrange,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    )
}
