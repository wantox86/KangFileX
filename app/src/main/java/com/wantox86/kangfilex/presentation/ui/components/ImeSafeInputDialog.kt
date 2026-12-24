package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.wantox86.kangfilex.presentation.ui.theme.KangColors

/**
 * Dialog satu-input yang tombol aksinya tetap tercapai saat keyboard tampil (pola form server,
 * KF-23): isi bisa digulir, tombol di luar area gulir; bila ruang pendek ([useCompactForm])
 * tombol pindah ke baris judul, dan bila ruangnya sangat sempit ([compactHeaderScrolls]) baris itu
 * ikut digulir.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ImeSafeInputDialog(
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    // Dibaca dari jendela Activity: di dalam Dialog inset bar belum benar pada komposisi pertama.
    val usableHeightDp = rememberUsableScreenHeightDp()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        ConfigureDialogImeWindow()
        val configuration = LocalConfiguration.current
        val imeVisible = WindowInsets.isImeVisible
        val scrollViewport = remember { FormScrollViewport() }
        val scrollState = rememberScrollState()

        val titleLabel: @Composable (Modifier) -> Unit = { modifier ->
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = KangColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = modifier
            )
        }
        val buttons: @Composable () -> Unit = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Batal", color = KangColors.TextSecondary)
            }
            Button(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = KangColors.AccentOrange,
                    contentColor = KangColors.Background
                )
            ) {
                Text(confirmLabel, fontWeight = FontWeight.SemiBold)
            }
        }
        var headerHeightPx by remember { mutableIntStateOf(0) }
        val compactHeader: @Composable () -> Unit = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { headerHeightPx = it.height },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (compactTitleVisible(imeVisible)) {
                    titleLabel(Modifier.weight(1f))
                } else {
                    Spacer(modifier = Modifier.weight(1f))
                }
                buttons()
            }
        }

        CompositionLocalProvider(LocalFormScrollViewport provides scrollViewport) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                val compact = useCompactForm(usableHeightDp, maxHeight.value)
                val headerScrolls = compact && compactHeaderScrolls(
                    availableHeightDp = maxHeight.value,
                    headerHeightDp = with(LocalDensity.current) { headerHeightPx.toDp().value },
                    fontScale = configuration.fontScale
                )
                Surface(
                    modifier = Modifier
                        .padding(vertical = if (compact) 0.dp else 8.dp)
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { },
                    shape = RoundedCornerShape(if (compact) 12.dp else 28.dp),
                    color = KangColors.Surface
                ) {
                    Column(
                        modifier = Modifier.padding(
                            horizontal = if (compact) 16.dp else 24.dp,
                            vertical = if (compact) 4.dp else 20.dp
                        )
                    ) {
                        if (!compact) {
                            titleLabel(Modifier.fillMaxWidth())
                            Spacer(modifier = Modifier.height(12.dp))
                        } else if (!headerScrolls) {
                            compactHeader()
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .onSizeChanged { scrollViewport.heightPx = it.height }
                                .verticalScroll(scrollState)
                        ) {
                            if (headerScrolls) compactHeader()
                            content()
                        }
                        if (!compact) {
                            Spacer(modifier = Modifier.height(16.dp))
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                            ) {
                                buttons()
                            }
                        }
                    }
                }
            }
        }
    }
}
