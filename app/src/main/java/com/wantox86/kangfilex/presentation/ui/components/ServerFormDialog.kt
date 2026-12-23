package com.wantox86.kangfilex.presentation.ui.components

import androidx.compose.runtime.saveable.Saver
import com.wantox86.kangfilex.presentation.model.lostSecretWarning
import com.wantox86.kangfilex.presentation.model.EnteredSecretMarks
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.wantox86.kangfilex.data.repository.ServerRepository
import com.wantox86.kangfilex.data.sftp.SftpSecret
import com.wantox86.kangfilex.domain.model.AuthType
import com.wantox86.kangfilex.domain.model.ProtocolType
import com.wantox86.kangfilex.domain.model.ServerConfig
import com.wantox86.kangfilex.domain.vfs.ServerTestResult
import com.wantox86.kangfilex.presentation.model.ServerTestState
import com.wantox86.kangfilex.presentation.model.RootNetworkSection
import com.wantox86.kangfilex.presentation.model.ServerFormInput
import com.wantox86.kangfilex.presentation.model.ServerFormState
import com.wantox86.kangfilex.presentation.model.ServerFormValidation
import com.wantox86.kangfilex.presentation.model.SmbScanState
import com.wantox86.kangfilex.presentation.model.SmbShareListState
import com.wantox86.kangfilex.presentation.ui.theme.KangColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ambang tinggi layar (dp) di bawahnya form memakai layout kompak.
 *
 * Keputusan menggunakan tinggi layar (`LocalConfiguration.current.screenHeightDp`, tidak
 * terpengaruh keyboard) alih-alih tinggi area terlihat agar cabang layout tidak berpindah saat
 * keyboard muncul (pindah cabang membuat field kehilangan fokus sehingga keyboard menutup sendiri).
 * Ambang 600dp membuat semua landscape ponsel dan portrait ponsel kecil (mis. 360x640 ->
 * `screenHeightDp` ≈ 568) memakai layout kompak, sedangkan portrait ponsel yang lebih tinggi
 * (`screenHeightDp >= 600`, mis. 411x891) memakai layout biasa.
 *
 * Di dalam mode kompak, keputusan apakah tombol aksi ditaruh di bawah judul (stacked) ditentukan
 * oleh lebar efektif layar (`screenWidthDp / max(fontScale, 1f) < 420dp`) lewat
 * [compactActionsStacked] agar tombol tidak terpotong pada layar sempit atau skala font besar.
 * Pada mode kompak (stacked maupun tidak), judul disembunyikan saat keyboard (IME) terlihat lewat
 * [compactTitleVisible] untuk menghemat ruang vertikal bagi area field.
 */
internal const val COMPACT_FORM_SCREEN_HEIGHT_DP = 600

/**
 * Batas atas lebar efektif layar (dp) di bawahnya header mode kompak menumpuk judul di atas
 * baris tombol aksi agar tombol dapat membungkus rapi tanpa terpotong.
 */
internal const val COMPACT_ACTIONS_STACKED_MAX_EFFECTIVE_WIDTH_DP = 420

internal fun isCompactFormHeight(screenHeightDp: Int): Boolean =
    screenHeightDp < COMPACT_FORM_SCREEN_HEIGHT_DP

/**
 * Menentukan apakah tombol aksi pada mode kompak harus ditaruh di bawah judul (stacked)
 * berdasarkan lebar efektif `screenWidthDp / max(fontScale, 1f)`.
 */
internal fun compactActionsStacked(screenWidthDp: Int, fontScale: Float): Boolean {
    val effectiveWidthDp = screenWidthDp / maxOf(fontScale, 1f)
    return effectiveWidthDp < COMPACT_ACTIONS_STACKED_MAX_EFFECTIVE_WIDTH_DP
}

/**
 * Menentukan apakah judul ditampilkan pada header mode kompak.
 * Saat keyboard (IME) terlihat, judul disembunyikan agar ruang vertikal area field lebih lega.
 */
internal fun compactTitleVisible(imeVisible: Boolean): Boolean = !imeVisible

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ServerFormDialog(
    state: ServerFormState,
    onDismiss: () -> Unit,
    onSave: (ServerConfig, String?) -> Unit,
    testState: ServerTestState,
    onTest: (ServerConfig, String?) -> Unit,
    onClearTest: () -> Unit,
    smbScan: SmbScanState,
    onSmbScan: () -> Unit,
    onSmbScanCancel: () -> Unit,
    smbShares: SmbShareListState,
    onSmbListShares: (ServerConfig, String?) -> Unit,
    onSmbSharesClear: () -> Unit
) {
    val editing = state.editing
    val isEdit = editing != null
    val isSmb = state.section == RootNetworkSection.SMB
    val isSftp = state.section == RootNetworkSection.SFTP
    val formKey = editing?.id ?: "new_${state.section.name}"
    val initialProtocol = editing?.protocol ?: when {
        isSmb -> ProtocolType.SMB
        isSftp -> ProtocolType.SFTP
        else -> ProtocolType.FTP
    }

    val serverId = rememberSaveable(formKey) {
        editing?.id ?: ServerRepository.newId()
    }

    var label by rememberSaveable(formKey) { mutableStateOf(editing?.label.orEmpty()) }
    var host by rememberSaveable(formKey) { mutableStateOf(editing?.host.orEmpty()) }
    var protocolName by rememberSaveable(formKey) { mutableStateOf(initialProtocol.name) }
    val protocol = remember(protocolName) { ProtocolType.valueOf(protocolName) }

    var portText by rememberSaveable(formKey) {
        mutableStateOf((editing?.port ?: ServerFormValidation.defaultPort(initialProtocol)).toString())
    }
    var portEdited by rememberSaveable(formKey) {
        mutableStateOf(
            editing != null && editing.port != ServerFormValidation.defaultPort(editing.protocol)
        )
    }

    var shareName by rememberSaveable(formKey) { mutableStateOf(editing?.shareName.orEmpty()) }
    var domain by rememberSaveable(formKey) { mutableStateOf(editing?.domain.orEmpty()) }
    var anonymous by rememberSaveable(formKey) { mutableStateOf(editing?.anonymous ?: false) }
    var username by rememberSaveable(formKey) { mutableStateOf(editing?.username.orEmpty()) }
    // Password disimpan hanya di memori sementara (BUKAN rememberSaveable agar tidak masuk Bundle)
    var password by remember(formKey) { mutableStateOf("") }
    var authTypeName by rememberSaveable(formKey) {
        mutableStateOf(
            if (editing?.authType == AuthType.PRIVATE_KEY) AuthType.PRIVATE_KEY.name else AuthType.PASSWORD.name
        )
    }
    val authType = remember(authTypeName) { AuthType.valueOf(authTypeName) }
    // Isi private key & passphrase HANYA di memori (remember, BUKAN rememberSaveable): tidak masuk Bundle,
    // hilang saat rotasi/proses dimatikan sehingga pengguna perlu memilih ulang.
    var keyBytes by remember(formKey) { mutableStateOf<ByteArray?>(null) }
    var keyFileName by remember(formKey) { mutableStateOf<String?>(null) }
    var keyError by remember(formKey) { mutableStateOf<String?>(null) }
    var passphrase by remember(formKey) { mutableStateOf("") }
    DisposableEffect(formKey) {
        onDispose { keyBytes?.fill(0) }
    }
    // HANYA penanda boolean "pernah diisi" (bukan secretnya) agar kehilangan secret akibat recreate terdeteksi.
    var secretMarks by rememberSaveable(formKey, stateSaver = EnteredSecretMarksSaver) {
        mutableStateOf(EnteredSecretMarks())
    }
    var blockedByLostSecret by remember(formKey) { mutableStateOf(0) }
    val usesKey = isSftp && authTypeName == AuthType.PRIVATE_KEY.name
    val secretLost = secretMarks.isLost(
        anonymous = anonymous && !isSftp,
        usesKey = usesKey,
        password = password,
        keyPresent = keyBytes != null,
        passphrase = passphrase
    )
    var passiveMode by rememberSaveable(formKey) { mutableStateOf(editing?.passiveMode ?: true) }
    var rootPath by rememberSaveable(formKey) { mutableStateOf(editing?.rootPath ?: "/") }

    var attemptedSubmit by rememberSaveable(formKey) { mutableStateOf(false) }
    var labelTouched by rememberSaveable(formKey) { mutableStateOf(false) }
    var hostTouched by rememberSaveable(formKey) { mutableStateOf(false) }
    var shareTouched by rememberSaveable(formKey) { mutableStateOf(false) }

    // Tes berjalan di ViewModel sehingga rotasi tidak membatalkan atau menghilangkan hasilnya.
    val isTesting = testState.running
    // Hasil tes disembunyikan bila secret yang diuji sudah hilang dari form: Simpan tidak akan memakainya.
    val testResult = testState.result.takeUnless { secretLost }

    val scope = rememberCoroutineScope()

    val formInput = ServerFormInput(
        section = state.section,
        label = label,
        host = host,
        protocol = protocol,
        portText = portText,
        shareName = shareName,
        domain = domain,
        anonymous = anonymous,
        username = username,
        passiveMode = passiveMode,
        rootPath = rootPath,
        authType = authType,
        editingAuthType = editing?.authType,
        passwordEntered = password.isNotBlank(),
        keySelected = keyBytes != null,
        passphraseEntered = passphrase.isNotEmpty(),
        passwordOnlyWhitespace = password.isNotEmpty() && password.isBlank()
    )
    val errors = remember(formInput) { ServerFormValidation.validate(formInput) }

    val visibleLabelError = if (attemptedSubmit || labelTouched) errors.label else null
    val visibleHostError = if (attemptedSubmit || hostTouched) errors.host else null
    val visiblePortError = if (attemptedSubmit || portText.isNotEmpty()) errors.port else null
    val visibleShareError = if (attemptedSubmit || shareTouched) errors.shareName else null
    val visibleUsernameError = if (attemptedSubmit) errors.username else null
    val visiblePasswordError = if (attemptedSubmit || password.isNotEmpty()) errors.password else null
    val visibleKeyError = keyError ?: if (attemptedSubmit) errors.privateKey else null
    val visibleRootPathError = if (attemptedSubmit || rootPath.isNotEmpty()) errors.rootPath else null

    val titleText = when {
        isEdit -> "Edit Server"
        isSmb -> "Tambah Server SMB"
        isSftp -> "Tambah Server SSH / SFTP"
        else -> "Tambah Server FTP / FTPS"
    }

    // Field selain nama share yang berubah membuat daftar share lama tidak berlaku.
    fun clearTestResult() {
        onClearTest()
        if (isSmb) onSmbSharesClear()
    }

    val scrollState = rememberScrollState()
    val configuration = LocalConfiguration.current
    val stackedActions = compactActionsStacked(configuration.screenWidthDp, configuration.fontScale)

    val context = LocalContext.current
    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val loaded = withContext(Dispatchers.IO) { readKeyFile(context, uri) }
                when (loaded) {
                    is KeyFileResult.Ok -> {
                        keyBytes?.fill(0)
                        keyBytes = loaded.bytes
                        keyFileName = loaded.displayName
                        keyError = null
                        secretMarks = secretMarks.onKeyPicked()
                    }
                    is KeyFileResult.Error -> keyError = loaded.message
                }
                clearTestResult()
            }
        }
    }

    // Secret yang dikirim ke tes/simpan: password, atau bundel private key (+passphrase). null = pertahankan yang lama.
    val buildSecret: () -> String? = {
        when {
            anonymous && !isSftp -> null
            isSftp && authType == AuthType.PRIVATE_KEY ->
                keyBytes?.let { SftpSecret.encodeKey(it, passphrase) }
            else -> password.ifBlank { null }
        }
    }

    val performTest: (hideIme: () -> Unit) -> Unit = { hideIme ->
        attemptedSubmit = true
        if (secretLost) {
            hideIme()
            blockedByLostSecret++
        } else if (!errors.hasErrors) {
            val config = ServerFormValidation.buildConfig(formInput, serverId, editing)
            val pwd = buildSecret()
            hideIme()
            onTest(config, pwd)
        }
    }

    // Daftar share tidak butuh label/nama share, hanya host dan port yang valid.
    val onListSharesClick: () -> Unit = {
        hostTouched = true
        if (secretLost) {
            blockedByLostSecret++
        } else if (errors.host == null && errors.port == null) {
            onSmbListShares(
                ServerFormValidation.buildConfig(formInput, serverId, editing),
                buildSecret()
            )
        }
    }

    val onSaveClick: () -> Unit = {
        attemptedSubmit = true
        if (secretLost) {
            blockedByLostSecret++
        } else if (!errors.hasErrors) {
            val config = ServerFormValidation.buildConfig(formInput, serverId, editing)
            val pwd = buildSecret()
            onSave(config, pwd)
        }
    }

    val fieldsContent: @Composable ColumnScope.() -> Unit = {
                        OutlinedTextField(
                            value = label,
                            onValueChange = {
                                label = it
                                labelTouched = true
                                clearTestResult()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(rememberBringIntoViewOnFocusModifier()),
                            singleLine = true,
                            label = { Text("Label *") },
                            placeholder = { Text("Mis. NAS Rumah", color = KangColors.TextMuted) },
                            isError = visibleLabelError != null,
                            supportingText = visibleLabelError?.let { err ->
                                {
                                    Text(
                                        text = err,
                                        color = KangColors.ErrorRed,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            colors = serverFormTextFieldColors()
                        )

                        OutlinedTextField(
                            value = host,
                            onValueChange = {
                                host = it
                                hostTouched = true
                                clearTestResult()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(rememberBringIntoViewOnFocusModifier()),
                            singleLine = true,
                            label = { Text("Host / IP *") },
                            placeholder = { Text("Mis. 192.168.1.10", color = KangColors.TextMuted) },
                            isError = visibleHostError != null,
                            supportingText = visibleHostError?.let { err ->
                                {
                                    Text(
                                        text = err,
                                        color = KangColors.ErrorRed,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Next
                            ),
                            colors = serverFormTextFieldColors()
                        )

                        if (isSmb) {
                            SmbScanSection(
                                state = smbScan,
                                onScan = onSmbScan,
                                onCancel = onSmbScanCancel,
                                onPick = { server ->
                                    onSmbScanCancel()
                                    host = server.address
                                    hostTouched = true
                                    portText = ServerFormValidation.defaultPort(ProtocolType.SMB).toString()
                                    portEdited = false
                                    clearTestResult()
                                }
                            )
                        }

                        if (!isSmb && !isSftp) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "Tipe Protokol",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = KangColors.TextSecondary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val ftpOptions = listOf(
                                        ProtocolType.FTP to "FTP",
                                        ProtocolType.FTPES to "FTPES (Explicit TLS)",
                                        ProtocolType.FTPS to "FTPS (Implicit TLS)"
                                    )
                                    for ((option, optionLabel) in ftpOptions) {
                                        val isSelected = protocol == option
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = {
                                                protocolName = option.name
                                                if (!portEdited) {
                                                    portText = ServerFormValidation.defaultPort(option).toString()
                                                }
                                                clearTestResult()
                                            },
                                            label = { Text(optionLabel) },
                                            colors = FilterChipDefaults.filterChipColors(
                                                containerColor = KangColors.SurfaceElevated,
                                                labelColor = KangColors.TextSecondary,
                                                selectedContainerColor = KangColors.AccentOrangeSubtle,
                                                selectedLabelColor = KangColors.AccentOrange
                                            ),
                                            border = FilterChipDefaults.filterChipBorder(
                                                enabled = true,
                                                selected = isSelected,
                                                borderColor = KangColors.Divider,
                                                selectedBorderColor = KangColors.AccentOrange
                                            )
                                        )
                                    }
                                }
                            }
                        }

                        OutlinedTextField(
                            value = portText,
                            onValueChange = { newValue ->
                                portText = newValue
                                portEdited = newValue.isNotBlank()
                                clearTestResult()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(rememberBringIntoViewOnFocusModifier()),
                            singleLine = true,
                            label = { Text("Port") },
                            placeholder = {
                                Text(
                                    text = ServerFormValidation.defaultPort(protocol).toString(),
                                    color = KangColors.TextMuted
                                )
                            },
                            isError = visiblePortError != null,
                            supportingText = visiblePortError?.let { err ->
                                {
                                    Text(
                                        text = err,
                                        color = KangColors.ErrorRed,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Number,
                                autoCorrectEnabled = false,
                                imeAction = ImeAction.Next
                            ),
                            colors = serverFormTextFieldColors()
                        )

                        if (isSmb) {
                            OutlinedTextField(
                                value = domain,
                                onValueChange = {
                                    domain = it
                                    clearTestResult()
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(rememberBringIntoViewOnFocusModifier()),
                                singleLine = true,
                                label = { Text("Domain (opsional)") },
                                placeholder = { Text("Mis. WORKGROUP", color = KangColors.TextMuted) },
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Next
                                ),
                                colors = serverFormTextFieldColors()
                            )
                        }

                        if (!isSftp) {
                            FormSwitchRow(
                                title = "Anonymous / Guest",
                                subtitle = if (anonymous) "Masuk tanpa username & password" else null,
                                checked = anonymous,
                                onCheckedChange = { checked ->
                                    anonymous = checked
                                    clearTestResult()
                                }
                            )

                            if (protocol == ProtocolType.FTP && !anonymous) {
                                Text(
                                    text = "Password dikirim tanpa enkripsi (FTP biasa). Gunakan FTPES/FTPS bila server mendukung.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = KangColors.ErrorRed,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        if (isSftp) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "Tipe Autentikasi",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = KangColors.TextSecondary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    val authOptions = listOf(
                                        AuthType.PASSWORD to "Password",
                                        AuthType.PRIVATE_KEY to "SSH Private Key"
                                    )
                                    for ((option, optionLabel) in authOptions) {
                                        val isSelected = authType == option
                                        FilterChip(
                                            selected = isSelected,
                                            onClick = {
                                                authTypeName = option.name
                                                clearTestResult()
                                            },
                                            label = { Text(optionLabel) },
                                            colors = FilterChipDefaults.filterChipColors(
                                                containerColor = KangColors.SurfaceElevated,
                                                labelColor = KangColors.TextSecondary,
                                                selectedContainerColor = KangColors.AccentOrangeSubtle,
                                                selectedLabelColor = KangColors.AccentOrange
                                            ),
                                            border = FilterChipDefaults.filterChipBorder(
                                                enabled = true,
                                                selected = isSelected,
                                                borderColor = KangColors.Divider,
                                                selectedBorderColor = KangColors.AccentOrange
                                            )
                                        )
                                    }
                                }
                            }
                        }

                        if (!anonymous || isSftp) {
                            OutlinedTextField(
                                value = username,
                                onValueChange = {
                                    username = it
                                    clearTestResult()
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(rememberBringIntoViewOnFocusModifier()),
                                singleLine = true,
                                label = { Text(if (isSftp) "Username *" else "Username") },
                                isError = visibleUsernameError != null,
                                supportingText = visibleUsernameError?.let { err ->
                                    {
                                        Text(
                                            text = err,
                                            color = KangColors.ErrorRed,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Next
                                ),
                                colors = serverFormTextFieldColors()
                            )

                            if (!isSftp || authType == AuthType.PASSWORD) {
                                OutlinedTextField(
                                    value = password,
                                    onValueChange = {
                                        password = it
                                        secretMarks = secretMarks.onPasswordChanged(it)
                                        clearTestResult()
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(rememberBringIntoViewOnFocusModifier()),
                                    singleLine = true,
                                    label = { Text(if (isSftp) "Password *" else "Password") },
                                    isError = visiblePasswordError != null,
                                    visualTransformation = PasswordVisualTransformation(),
                                    supportingText = if (visiblePasswordError != null) {
                                        {
                                            Text(
                                                text = visiblePasswordError,
                                                color = KangColors.ErrorRed,
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    } else if (isEdit) {
                                        {
                                            Text(
                                                text = "Kosongkan untuk tetap memakai password lama (ketik ulang bila host/port berubah)",
                                                color = KangColors.TextMuted,
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        autoCorrectEnabled = false,
                                        imeAction = ImeAction.Next
                                    ),
                                    colors = serverFormTextFieldColors()
                                )
                            }

                            if (isSftp && authType == AuthType.PRIVATE_KEY) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(KangColors.SurfaceElevated.copy(alpha = 0.6f))
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Private Key *",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = KangColors.TextSecondary
                                    )
                                    Text(
                                        text = when {
                                            keyFileName != null -> "Dipilih: $keyFileName"
                                            isEdit && editing?.authType == AuthType.PRIVATE_KEY ->
                                                "Key tersimpan terenkripsi. Pilih ulang file untuk menggantinya."
                                            else -> "Belum ada file dipilih (PEM / OpenSSH)"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = KangColors.TextPrimary
                                    )
                                    OutlinedButton(
                                        onClick = { keyPicker.launch(arrayOf("*/*")) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        border = BorderStroke(1.dp, KangColors.Divider),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = KangColors.TextPrimary
                                        )
                                    ) {
                                        Text(if (keyFileName == null) "Pilih File Key" else "Ganti File Key")
                                    }
                                    visibleKeyError?.let { err ->
                                        Text(
                                            text = err,
                                            color = KangColors.ErrorRed,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                    Text(
                                        text = "Isi file dibaca langsung dan disimpan terenkripsi; file aslinya tidak dirujuk lagi.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = KangColors.TextMuted
                                    )
                                }

                                OutlinedTextField(
                                    value = passphrase,
                                    onValueChange = {
                                        passphrase = it
                                        secretMarks = secretMarks.onPassphraseChanged(it)
                                        clearTestResult()
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(rememberBringIntoViewOnFocusModifier()),
                                    singleLine = true,
                                    label = { Text("Passphrase (opsional)") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Password,
                                        autoCorrectEnabled = false,
                                        imeAction = ImeAction.Next
                                    ),
                                    colors = serverFormTextFieldColors()
                                )
                            }
                        }

                        if (isSmb) {
                            OutlinedTextField(
                                value = shareName,
                                onValueChange = {
                                    shareName = it
                                    shareTouched = true
                                    onClearTest()
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(rememberBringIntoViewOnFocusModifier()),
                                singleLine = true,
                                label = { Text("Nama Share *") },
                                placeholder = { Text("Mis. Media", color = KangColors.TextMuted) },
                                isError = visibleShareError != null,
                                supportingText = visibleShareError?.let { err ->
                                    {
                                        Text(
                                            text = err,
                                            color = KangColors.ErrorRed,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Done
                                ),
                                colors = serverFormTextFieldColors()
                            )

                            SmbShareSection(
                                state = smbShares,
                                onLoad = onListSharesClick,
                                onCancel = onSmbSharesClear,
                                onPick = { picked ->
                                    shareName = picked
                                    shareTouched = true
                                    onClearTest()
                                }
                            )
                        }

                        if (!isSmb) {
                            if (!isSftp) {
                                FormSwitchRow(
                                    title = "Mode Passive",
                                    subtitle = "Disarankan untuk koneksi di balik NAT/firewall",
                                    checked = passiveMode,
                                    onCheckedChange = { checked ->
                                        passiveMode = checked
                                        clearTestResult()
                                    }
                                )
                            }

                            OutlinedTextField(
                                value = rootPath,
                                onValueChange = {
                                    rootPath = it
                                    clearTestResult()
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(rememberBringIntoViewOnFocusModifier()),
                                singleLine = true,
                                label = { Text("Root Path") },
                                placeholder = {
                                    Text(
                                        if (isSftp) "/ atau mis. /home/user" else "/",
                                        color = KangColors.TextMuted
                                    )
                                },
                                isError = visibleRootPathError != null,
                                supportingText = visibleRootPathError?.let { err ->
                                    {
                                        Text(
                                            text = err,
                                            color = KangColors.ErrorRed,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    }
                                },
                                keyboardOptions = KeyboardOptions(
                                    autoCorrectEnabled = false,
                                    imeAction = ImeAction.Done
                                ),
                                colors = serverFormTextFieldColors()
                            )
                        }

                        if (secretLost) {
                            val warningRequester = remember { BringIntoViewRequester() }
                            LaunchedEffect(blockedByLostSecret) {
                                if (blockedByLostSecret > 0) {
                                    withFrameNanos { }
                                    warningRequester.bringIntoView()
                                }
                            }
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .bringIntoViewRequester(warningRequester)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(KangColors.ErrorRed.copy(alpha = 0.14f))
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            ) {
                                Text(
                                    text = lostSecretWarning(
                                        usesKey = usesKey,
                                        keyPresent = keyBytes != null,
                                        hasStoredSecret = editing?.authType ==
                                            if (usesKey) AuthType.PRIVATE_KEY else AuthType.PASSWORD
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = KangColors.ErrorRed
                                )
                                TextButton(
                                    onClick = {
                                        secretMarks = EnteredSecretMarks()
                                        clearTestResult()
                                    }
                                ) {
                                    Text("Lanjut tanpa isi ulang", color = KangColors.TextPrimary)
                                }
                            }
                        }

                        val testResultRequester = remember { BringIntoViewRequester() }
                        val resultDensity = LocalDensity.current
                        val resultImeInsets = WindowInsets.ime
                        LaunchedEffect(testResult) {
                            if (testResult != null) {
                                // Tunggu IME benar-benar tertutup (maks IME_HIDE_TIMEOUT_MS); bila tetap
                                // terbuka, viewport sudah menyusut sehingga scroll tetap ke atas IME.
                                awaitImeClosed(snapshotFlow { resultImeInsets.getBottom(resultDensity) })
                                withFrameNanos { }
                                withFrameNanos { }
                                testResultRequester.bringIntoView()
                            }
                        }
                        testState.saveError?.let { message ->
                            val errorRequester = remember { BringIntoViewRequester() }
                            LaunchedEffect(message) {
                                awaitImeClosed(snapshotFlow { resultImeInsets.getBottom(resultDensity) })
                                withFrameNanos { }
                                errorRequester.bringIntoView()
                            }
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = KangColors.ErrorRed,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .bringIntoViewRequester(errorRequester)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(KangColors.ErrorRed.copy(alpha = 0.14f))
                                    .padding(horizontal = 12.dp, vertical = 10.dp)
                            )
                        }
                        testResult?.let { result ->
                            TestConnectionResultBanner(
                                result = result,
                                modifier = Modifier.bringIntoViewRequester(testResultRequester)
                            )
                        }
    }

    // Dibaca dari jendela Activity: di dalam Dialog inset bar belum benar pada komposisi pertama.
    val usableHeightDp = rememberUsableScreenHeightDp()

    Dialog(
        onDismissRequest = {
            if (!isTesting) onDismiss()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        ConfigureDialogImeWindow()
        val imeVisible = WindowInsets.isImeVisible
        val scrollViewport = remember { FormScrollViewport() }
        val hideIme = rememberDialogImeHider()
        val onTestClick: () -> Unit = { performTest(hideIme) }

        CompositionLocalProvider(LocalFormScrollViewport provides scrollViewport) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {
                        if (!isTesting) onDismiss()
                    }
                    .windowInsetsPadding(WindowInsets.safeDrawing),
                contentAlignment = Alignment.Center
            ) {
                val compact = useCompactForm(usableHeightDp, maxHeight.value)
                Surface(
                    modifier = (
                        if (compact) Modifier.fillMaxSize().padding(horizontal = 8.dp)
                        else Modifier.padding(vertical = 8.dp).fillMaxWidth(0.94f)
                        )
                        .align(if (!compact && imeVisible) Alignment.BottomCenter else Alignment.Center)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { },
                    shape = RoundedCornerShape(if (compact) 12.dp else 16.dp),
                    color = KangColors.Surface,
                    tonalElevation = 6.dp
                ) {
                    // Satu pohon untuk kedua layout: field tidak berpindah (fokus aman) saat keputusan berubah.
                    BoxWithConstraints {
                        var headerHeightPx by remember { mutableIntStateOf(0) }
                        val headerScrolls = compact && compactHeaderScrolls(
                            availableHeightDp = maxHeight.value,
                            headerHeightDp = with(LocalDensity.current) { headerHeightPx.toDp().value },
                            fontScale = configuration.fontScale
                        )
                        val header: @Composable () -> Unit = {
                            Column(modifier = Modifier.onSizeChanged { headerHeightPx = it.height }) {
                                CompactFormHeader(
                                    title = titleText,
                                    showTitle = compactTitleVisible(imeVisible),
                                    stacked = stackedActions,
                                    isTesting = isTesting,
                                    saveEnabled = !errors.hasErrors && !isTesting,
                                    onTest = onTestClick,
                                    onCancel = onDismiss,
                                    onSave = onSaveClick
                                )
                                if (!imeVisible) {
                                    HorizontalDivider(color = KangColors.Divider, thickness = 1.dp)
                                    Spacer(modifier = Modifier.height(4.dp))
                                }
                            }
                        }
                        Column(
                            modifier = if (compact) {
                                Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                            } else {
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 16.dp)
                            }
                        ) {
                            if (compact) {
                                if (!headerScrolls) header()
                            } else {
                                Text(
                                    text = titleText,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = KangColors.TextPrimary
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f, fill = compact)
                                    .onSizeChanged { scrollViewport.heightPx = it.height }
                                    .verticalScroll(scrollState)
                                    .padding(top = 8.dp, bottom = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (headerScrolls) header()
                                fieldsContent()
                            }

                            if (!compact) {
                                Spacer(modifier = Modifier.height(12.dp))
                                HorizontalDivider(color = KangColors.Divider, thickness = 1.dp)
                                Spacer(modifier = Modifier.height(10.dp))

                                ServerFormActions(
                                    isTesting = isTesting,
                                    saveEnabled = !errors.hasErrors && !isTesting,
                                    compact = false,
                                    onTest = onTestClick,
                                    onCancel = onDismiss,
                                    onSave = onSaveClick
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactFormHeader(
    title: String,
    showTitle: Boolean,
    stacked: Boolean,
    isTesting: Boolean,
    saveEnabled: Boolean,
    onTest: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit
) {
    val titleLabel: @Composable (Modifier, Int) -> Unit = { modifier, lines ->
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = KangColors.TextPrimary,
            maxLines = lines,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier
        )
    }
    val actions: @Composable () -> Unit = {
        ServerFormActions(
            isTesting = isTesting,
            saveEnabled = saveEnabled,
            compact = true,
            stacked = stacked,
            onTest = onTest,
            onCancel = onCancel,
            onSave = onSave
        )
    }
    if (stacked) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (showTitle) titleLabel(Modifier.fillMaxWidth(), 2)
            actions()
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showTitle) titleLabel(Modifier.weight(1f), 1) else Spacer(modifier = Modifier.weight(1f))
            actions()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerFormActions(
    isTesting: Boolean,
    saveEnabled: Boolean,
    compact: Boolean,
    stacked: Boolean = false,
    onTest: () -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit
) {
    if (compact) {
        val compactPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        val compactModifier = Modifier.heightIn(min = 48.dp)
        val compactButtons: @Composable () -> Unit = {
            OutlinedButton(
                onClick = onTest,
                enabled = !isTesting,
                modifier = compactModifier,
                contentPadding = compactPadding,
                border = BorderStroke(1.dp, KangColors.Divider),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = KangColors.TextPrimary
                )
            ) {
                if (isTesting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = KangColors.AccentOrange
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Menguji…",
                        style = MaterialTheme.typography.labelLarge
                    )
                } else {
                    Text(
                        text = "Test",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            TextButton(
                onClick = onCancel,
                enabled = !isTesting,
                modifier = compactModifier,
                contentPadding = compactPadding
            ) {
                Text(
                    text = "Batal",
                    color = KangColors.TextSecondary,
                    style = MaterialTheme.typography.labelLarge
                )
            }

            Button(
                onClick = onSave,
                enabled = saveEnabled,
                modifier = compactModifier,
                contentPadding = compactPadding,
                colors = ButtonDefaults.buttonColors(
                    containerColor = KangColors.AccentOrange,
                    contentColor = KangColors.Background,
                    disabledContainerColor = KangColors.SurfaceElevated,
                    disabledContentColor = KangColors.TextMuted
                )
            ) {
                Text(
                    text = "Simpan",
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }

        if (stacked) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                compactButtons()
            }
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                compactButtons()
            }
        }
    } else {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onTest,
                enabled = !isTesting,
                border = BorderStroke(1.dp, KangColors.Divider),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = KangColors.TextPrimary
                )
            ) {
                if (isTesting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = KangColors.AccentOrange
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Menguji…")
                } else {
                    Text("Test Connection")
                }
            }

            TextButton(
                onClick = onCancel,
                enabled = !isTesting
            ) {
                Text("Batal", color = KangColors.TextSecondary)
            }

            Button(
                onClick = onSave,
                enabled = saveEnabled,
                colors = ButtonDefaults.buttonColors(
                    containerColor = KangColors.AccentOrange,
                    contentColor = KangColors.Background,
                    disabledContainerColor = KangColors.SurfaceElevated,
                    disabledContentColor = KangColors.TextMuted
                )
            ) {
                Text("Simpan", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun FormSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(KangColors.SurfaceElevated.copy(alpha = 0.6f))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = KangColors.TextPrimary,
                fontWeight = FontWeight.Medium
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = KangColors.TextSecondary
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = KangColors.Background,
                checkedTrackColor = KangColors.AccentOrange,
                uncheckedThumbColor = KangColors.TextSecondary,
                uncheckedTrackColor = KangColors.Surface,
                uncheckedBorderColor = KangColors.Divider
            )
        )
    }
}

internal fun testFailureFooter(canStillSave: Boolean): String =
    if (canStillSave) {
        "Tes koneksi gagal. Anda tetap dapat menyimpan konfigurasi ini."
    } else {
        "Tes tidak dijalankan. Isi ulang secret sebelum Test atau Simpan."
    }

@Composable
private fun TestConnectionResultBanner(
    result: ServerTestResult,
    modifier: Modifier = Modifier
) {
    when (result) {
        is ServerTestResult.Success -> {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(KangColors.NetworkGreen.copy(alpha = 0.14f))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "Koneksi berhasil",
                    style = MaterialTheme.typography.bodySmall,
                    color = KangColors.NetworkGreen,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        is ServerTestResult.Failure -> {
            Column(
                modifier = modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(KangColors.ErrorRed.copy(alpha = 0.14f))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = result.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = KangColors.ErrorRed,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = testFailureFooter(result.canStillSave),
                    style = MaterialTheme.typography.labelSmall,
                    color = KangColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun serverFormTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = KangColors.TextPrimary,
    unfocusedTextColor = KangColors.TextPrimary,
    focusedContainerColor = KangColors.SurfaceElevated,
    unfocusedContainerColor = KangColors.SurfaceElevated,
    errorContainerColor = KangColors.SurfaceElevated,
    cursorColor = KangColors.AccentOrange,
    focusedBorderColor = KangColors.AccentOrange,
    unfocusedBorderColor = KangColors.Divider,
    errorBorderColor = KangColors.ErrorRed,
    focusedLabelColor = KangColors.AccentOrange,
    unfocusedLabelColor = KangColors.TextSecondary,
    errorLabelColor = KangColors.ErrorRed
)

private val EnteredSecretMarksSaver = Saver<EnteredSecretMarks, Int>(
    save = { it.toBits() },
    restore = { EnteredSecretMarks.fromBits(it) }
)

private sealed interface KeyFileResult {
    class Ok(val bytes: ByteArray, val displayName: String?) : KeyFileResult
    class Error(val message: String) : KeyFileResult
}

/** Membaca file key dari SAF dengan batas ukuran; isi langsung dipakai, URI tidak disimpan. */
private fun readKeyFile(context: Context, uri: Uri): KeyFileResult {
    return try {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        val input = context.contentResolver.openInputStream(uri)
            ?: return KeyFileResult.Error("Tidak bisa membuka file")
        input.use { stream ->
            val buf = ByteArray(SftpSecret.MAX_KEY_BYTES + 1)
            var total = 0
            while (total < buf.size) {
                val n = stream.read(buf, total, buf.size - total)
                if (n < 0) break
                total += n
            }
            val bytes = buf.copyOf(total)
            buf.fill(0)
            when (val check = SftpSecret.checkKeyFile(bytes, truncated = total > SftpSecret.MAX_KEY_BYTES)) {
                is SftpSecret.KeyCheck.Ok -> KeyFileResult.Ok(bytes, name)
                is SftpSecret.KeyCheck.Invalid -> {
                    bytes.fill(0)
                    KeyFileResult.Error(check.message)
                }
            }
        }
    } catch (_: Exception) {
        KeyFileResult.Error("Gagal membaca file key")
    }
}
