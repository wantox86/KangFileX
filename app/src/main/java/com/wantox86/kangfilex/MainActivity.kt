package com.wantox86.kangfilex

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wantox86.kangfilex.domain.thumbnail.RemoteThumbnailSource
import com.wantox86.kangfilex.presentation.ui.components.LocalNetworkThumbnails
import com.wantox86.kangfilex.presentation.ui.components.NetworkThumbnails
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wantox86.kangfilex.data.local.LocalVfsProvider
import com.wantox86.kangfilex.data.local.StorageVolumeDetector
import com.wantox86.kangfilex.data.net.AndroidSmbDiscovery
import com.wantox86.kangfilex.data.smb.SmbjShareLister
import com.wantox86.kangfilex.data.transfer.TransferQueueManager
import com.wantox86.kangfilex.di.AppContainer
import com.wantox86.kangfilex.domain.open.OpenCache
import com.wantox86.kangfilex.domain.stream.HubStreamGateway
import com.wantox86.kangfilex.util.SmbStreamProvider
import com.wantox86.kangfilex.util.ExternalFileOpener
import com.wantox86.kangfilex.presentation.ui.DualPaneScreen
import com.wantox86.kangfilex.presentation.ui.components.LocalThumbnailRepository
import com.wantox86.kangfilex.presentation.ui.theme.KangFileXTheme
import com.wantox86.kangfilex.presentation.viewmodel.DualPaneViewModel
import com.wantox86.kangfilex.service.TransferForegroundService
import com.wantox86.kangfilex.service.TransferNotificationIntents
import java.lang.ref.WeakReference

class MainActivity : ComponentActivity() {

    private val viewModel: DualPaneViewModel by viewModels {
        val container = AppContainer.requireInstance()
        // ViewModel hidup lebih lama dari Activity: lambda di bawah tidak boleh memegang instance ini.
        val appContext = applicationContext
        val appPackage = packageName
        DualPaneViewModel.Factory(
            storageVolumeProvider = StorageVolumeDetector(applicationContext),
            vfsProvider = container.providerRegistry.getProvider(LocalVfsProvider.DEFAULT_PROVIDER_ID),
            transferQueueManager = TransferQueueManager.getInstance(),
            startTransferService = {
                current?.get()?.ensureNotificationPermission()
                TransferForegroundService.start(appContext)
            },
            providerRegistry = container.providerRegistry,
            serverRepository = container.serverRepository,
            providerFactory = container.providerFactory,
            hostKeyCoordinator = container.hostKeyPromptCoordinator,
            knownHostStore = container.knownHostStore,
            openCache = OpenCache(java.io.File(cacheDir, OpenCache.DIR_NAME)),
            primaryStorageRoot = Environment.getExternalStorageDirectory().path,
            mimeLookup = ExternalFileOpener::mimeFromExtension,
            smbDiscovery = AndroidSmbDiscovery(applicationContext),
            smbShareLister = SmbjShareLister(),
            streamGateway = HubStreamGateway(
                hub = container.streamHub,
                registry = container.providerRegistry,
                preference = container.streamPreference,
                uriFor = { token, name -> SmbStreamProvider.uriFor(appPackage, token, name) }
            ),
            onStreamStarting = { current?.get()?.ensureNotificationPermission() }
        )
    }

    private val legacyPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.onPermissionChanged(hasAllFilesAccess())
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Hasil diabaikan; transfer tetap berjalan tanpa notifikasi bila ditolak
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = WeakReference(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        viewModel.onPermissionChanged(hasAllFilesAccess())
        handleTransferDetailIntent(intent, isRecreated = savedInstanceState != null)

        setContent {
            KangFileXTheme {
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            viewModel.onPermissionChanged(hasAllFilesAccess())
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                val container = AppContainer.requireInstance()
                val networkEnabled by container.networkThumbnailsEnabled.collectAsStateWithLifecycle()
                val networkThumbnails = remember(networkEnabled) {
                    NetworkThumbnails(
                        enabled = networkEnabled,
                        onEnabledChange = container::setNetworkThumbnailsEnabled,
                        repository = container.networkThumbnailRepository,
                        sourceIdFor = {
                            (container.providerRegistry.findProvider(it) as? RemoteThumbnailSource)?.thumbnailSourceId
                        }
                    )
                }
                CompositionLocalProvider(
                    LocalThumbnailRepository provides container.thumbnailRepository,
                    LocalNetworkThumbnails provides networkThumbnails
                ) {
                    DualPaneScreen(
                        viewModel = viewModel,
                        onRequestStoragePermission = { requestStoragePermission() }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTransferDetailIntent(intent, isRecreated = false)
    }

    private fun handleTransferDetailIntent(intent: Intent?, isRecreated: Boolean) {
        val rawJobId = intent?.getStringExtra(TransferNotificationIntents.EXTRA_TRANSFER_JOB_ID)
        val fromHistory = intent != null &&
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val jobId = TransferNotificationIntents.jobIdToOpen(rawJobId, isRecreated, fromHistory)
        if (jobId != null) {
            TransferNotificationIntents.handleResultTap(
                jobId = jobId,
                hasReport = intent?.getBooleanExtra(TransferNotificationIntents.EXTRA_HAS_REPORT, false) == true,
                openDetail = viewModel::onTransferDetailOpen,
                dismissOrphanSummary = { TransferForegroundService.dismissOrphanResultSummary(this, it) }
            )
        }
        intent?.removeExtra(TransferNotificationIntents.EXTRA_TRANSFER_JOB_ID)
    }

    private fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val hasRead = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val hasWrite = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            hasRead && hasWrite
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            try {
                startActivity(intent)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    private companion object {
        /** Activity yang sedang hidup; hanya dia yang punya ActivityResultLauncher terdaftar. */
        var current: WeakReference<MainActivity>? = null
    }
}
