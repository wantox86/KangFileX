package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.wantox86.kangfilex.data.ssh.KnownHost
import com.wantox86.kangfilex.domain.vfs.HostKeyDecision
import com.wantox86.kangfilex.domain.vfs.HostKeyPrompt
import com.wantox86.kangfilex.presentation.ui.theme.KangColors

/**
 * Dialog konfirmasi host key SSH (TOFU). Tidak bisa ditutup dengan tap di luar / back: satu-satunya jalan keluar
 * adalah tombol eksplisit. Menutup lewat back = tolak (default aman).
 *
 * Host BARU: "Trust & Connect" / "Batal". Host BERUBAH: peringatan keras, default Tolak; mengganti key
 * lama hanya lewat langkah konfirmasi kedua yang eksplisit.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TofuHostKeyDialog(
    prompt: HostKeyPrompt,
    onDecision: (HostKeyDecision) -> Unit
) {
    var confirmingReplace by remember(prompt) { mutableStateOf(false) }
    val changed = prompt.isChanged

    AlertDialog(
        onDismissRequest = { onDecision(HostKeyDecision.REJECT) },
        properties = DialogProperties(dismissOnClickOutside = false),
        containerColor = KangColors.Surface,
        titleContentColor = if (changed) KangColors.ErrorRed else KangColors.TextPrimary,
        textContentColor = KangColors.TextSecondary,
        title = {
            Text(
                text = if (changed) "Host Key Berubah!" else "Percayai server ini?",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (changed) {
                    Text(
                        text = if (confirmingReplace) {
                            "Anda yakin mengganti key tepercaya? Lanjutkan HANYA bila Anda tahu server ini memang " +
                                "diinstal ulang / key-nya diganti oleh administrator."
                        } else {
                            "Key server ini berbeda dari yang pernah Anda percayai. Bisa jadi server diinstal ulang, " +
                                "tetapi bisa juga ada pihak lain yang menyamar (serangan MITM). Disarankan: Tolak."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = KangColors.ErrorRed
                    )
                } else {
                    Text(
                        text = "Ini pertama kali Anda terhubung ke server ini. Cocokkan fingerprint di bawah dengan " +
                            "yang ditampilkan server/administrator sebelum mempercayainya.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = KangColors.TextPrimary
                    )
                }
                LabeledValue("Host", "${prompt.host}:${prompt.port}")
                hostKeyFields(prompt).forEach { (label, value) -> LabeledValue(label, value) }
            }
        },
        confirmButton = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!changed) {
                    TextButton(onClick = { onDecision(HostKeyDecision.REJECT) }) {
                        Text("Batal", color = KangColors.TextSecondary)
                    }
                    Button(
                        onClick = { onDecision(HostKeyDecision.TRUST) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = KangColors.AccentOrange,
                            contentColor = KangColors.Background
                        )
                    ) {
                        Text("Trust & Connect", fontWeight = FontWeight.SemiBold)
                    }
                } else if (!confirmingReplace) {
                    OutlinedButton(onClick = { confirmingReplace = true }) {
                        Text("Replace Trusted Key…", color = KangColors.ErrorRed)
                    }
                    Button(
                        onClick = { onDecision(HostKeyDecision.REJECT) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = KangColors.AccentOrange,
                            contentColor = KangColors.Background
                        )
                    ) {
                        Text("Tolak & Putuskan", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    TextButton(onClick = { confirmingReplace = false }) {
                        Text("Kembali", color = KangColors.TextSecondary)
                    }
                    Button(
                        onClick = { onDecision(HostKeyDecision.TRUST) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = KangColors.ErrorRed,
                            contentColor = KangColors.TextPrimary
                        )
                    ) {
                        Text("Ya, Ganti Key", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    )
}

/**
 * Pasangan label-nilai key pada dialog TOFU. Bila key BERUBAH, tiap tipe ditampilkan bersama fingerprint-nya sendiri
 * (tipe lama dan baru bisa berbeda), tanpa baris "Tipe key" tunggal yang bisa terbaca sebagai milik fingerprint lama.
 */
internal fun hostKeyFields(prompt: HostKeyPrompt): List<Pair<String, String>> =
    if (prompt.isChanged) {
        listOf(
            "Tipe key LAMA" to prompt.previousKeyType.orEmpty(),
            "Fingerprint LAMA" to prompt.previousFingerprint.orEmpty(),
            "Tipe key BARU" to prompt.keyType,
            "Fingerprint BARU" to prompt.fingerprint
        )
    } else {
        listOf(
            "Tipe key" to prompt.keyType,
            "Fingerprint SHA-256" to prompt.fingerprint
        )
    }

@Composable
private fun LabeledValue(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = KangColors.TextSecondary
        )
        SelectionContainer {
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = KangColors.TextPrimary
            )
        }
    }
}

/** Dialog Kelola Known Hosts: lihat & hapus host SSH tepercaya. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun KnownHostsDialog(
    hosts: List<KnownHost>,
    onDelete: (KnownHost) -> Unit,
    onDismiss: () -> Unit
) {
    var pendingDelete by remember { mutableStateOf<KnownHost?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = KangColors.Surface,
        titleContentColor = KangColors.TextPrimary,
        textContentColor = KangColors.TextSecondary,
        title = {
            Text(
                text = "Known Hosts",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            if (hosts.isEmpty()) {
                Text(
                    text = "Belum ada host SSH yang dipercaya.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = KangColors.TextSecondary
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    hosts.forEachIndexed { index, host ->
                        if (index > 0) {
                            HorizontalDivider(
                                color = KangColors.Divider,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${host.host}:${host.port}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = KangColors.TextPrimary,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = host.keyType,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = KangColors.TextSecondary
                                )
                                SelectionContainer {
                                    Text(
                                        text = host.fingerprintSha256,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = KangColors.TextPrimary
                                    )
                                }
                            }
                            TextButton(onClick = { pendingDelete = host }) {
                                Text("Hapus", color = KangColors.ErrorRed)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Tutup", color = KangColors.AccentOrange)
            }
        }
    )

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = KangColors.Surface,
            titleContentColor = KangColors.TextPrimary,
            textContentColor = KangColors.TextSecondary,
            title = { Text("Hapus Known Host", style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    text = "Hapus ${target.host}:${target.port}? Koneksi berikutnya akan meminta Anda memverifikasi " +
                        "fingerprint lagi.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = KangColors.TextPrimary
                )
            },
            confirmButton = {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextButton(onClick = { pendingDelete = null }) {
                        Text("Batal", color = KangColors.TextSecondary)
                    }
                    Button(
                        onClick = {
                            onDelete(target)
                            pendingDelete = null
                        },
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
}
