package org.nadios.link.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import org.nadios.link.R
import org.nadios.link.core.LinkForegroundService
import org.nadios.link.core.LinkRepository
import org.nadios.link.model.LinkJson
import org.nadios.link.qr.QrScanActivity
import org.nadios.link.ui.theme.NadiTheme

class MainActivity : ComponentActivity() {
    private val ioWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nadi-ui-picker").apply { isDaemon = true }
    }
    private var pendingSendPeerId: String = ""

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {}

    private val qrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val uri = res.data?.getStringExtra(QrScanActivity.EXTRA_QR_URI).orEmpty()
        if (res.resultCode == RESULT_OK && LinkJson.isValidPairQrUri(uri)) {
            LinkRepository.getInstance(this).startPairFromQrUri(uri)
        }
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val peerId = pendingSendPeerId
        if (peerId.isBlank() || uris.isEmpty()) return@registerForActivityResult
        ioWorker.execute {
            val stageDir = File(cacheDir, "picker_staging").apply { mkdirs() }
            val paths = uris.mapNotNull { u -> stagePickedUri(stageDir, u) }
            if (paths.isNotEmpty()) {
                LinkRepository.getInstance(this).sendFilesAsync(peerId, paths)
            }
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        LinkForegroundService.ensureStarted(this)
        requestNotificationPermissionIfNeeded()

        val repo = LinkRepository.getInstance(this)
        handleIncomingDeepLink(intent, repo)

        setContent {
            NadiTheme {
                val state by repo.uiState.collectAsStateWithLifecycle()
                var selectedTab by rememberSaveable { mutableIntStateOf(0) }
                val snackbarHostState = remember { SnackbarHostState() }

                LaunchedEffect(state.lastError, state.lastStatusBanner) {
                    val msg = state.lastError ?: state.lastStatusBanner
                    if (!msg.isNullOrBlank()) {
                        snackbarHostState.showSnackbar(msg)
                        repo.clearError()
                    }
                }

                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text(stringResource(R.string.app_name)) },
                        )
                    },
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Rounded.Devices, contentDescription = null) },
                                label = { Text("Devices", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Rounded.ContentPaste, contentDescription = null) },
                                label = { Text("Clipboard", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Rounded.SwapHoriz, contentDescription = null) },
                                label = { Text("Transfers", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 3,
                                onClick = { selectedTab = 3 },
                                icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                                label = { Text("Settings", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    },
                ) { innerPadding ->
                    when (selectedTab) {
                        0 -> DevicesScreen(
                            state = state,
                            onRescan = { repo.triggerRescan() },
                            onScanQr = { qrLauncher.launch(Intent(this, QrScanActivity::class.java)) },
                            onPairDiscovered = { id -> repo.startPair(id) },
                            onPairDirect = { ip, port -> repo.startPairDirect(ip, port) },
                            onApprovePair = { sid -> repo.approvePair(sid) },
                            onRejectPair = { sid -> repo.rejectPair(sid) },
                            onSendFilesToPeer = { peerId ->
                                pendingSendPeerId = peerId
                                filePickerLauncher.launch(arrayOf("*/*"))
                            },
                            onSetPeerClipboard = { id, en -> repo.setPeerClipboardEnabled(id, en) },
                            onUnpair = { id -> repo.unpair(id) },
                            modifier = Modifier.padding(innerPadding),
                        )
                        1 -> ClipboardScreen(
                            state = state,
                            onApplyPendingNow = {
                                state.snapshot.pendingRemoteClipboard?.let { pending ->
                                    ioWorker.execute {
                                        repo.applyPendingClipboardToSystem(pending)
                                        repo.refreshSnapshotAsync()
                                    }
                                }
                            },
                            modifier = Modifier.padding(innerPadding),
                        )
                        2 -> TransfersScreen(
                            state = state,
                            onCancelTransfer = { id -> repo.cancelTransfer(id) },
                            onClearHistory = { repo.clearTransfers() },
                            modifier = Modifier.padding(innerPadding),
                        )
                        3 -> SettingsScreen(
                            state = state,
                            onSetEnabled = { en -> repo.setEnabled(en) },
                            onSetSyncPaused = { p -> repo.setSyncPaused(p) },
                            onSetDeviceName = { n -> repo.setDeviceName(n) },
                            onSetAllowRootShell = { a -> repo.setAllowRootShell(a) },
                            onSetOShareWanted = { w -> repo.setOShareHookWanted(w) },
                            onSetFluidCloudWanted = { w -> repo.setFluidCloudWanted(w) },
                            onRefreshEnv = { repo.refreshEnvironmentAsync() },
                            modifier = Modifier.padding(innerPadding),
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingDeepLink(intent, LinkRepository.getInstance(this))
    }

    private fun handleIncomingDeepLink(intent: Intent?, repo: LinkRepository) {
        val raw = intent?.dataString?.trim().orEmpty()
        if (LinkJson.isValidPairQrUri(raw)) {
            repo.startPairFromQrUri(raw)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun stagePickedUri(dir: File, uri: Uri): String? {
        val rawName = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file_${System.currentTimeMillis()}"
        val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file" }
        val dest = File(dir, "${UUID.randomUUID().toString().take(8)}_$safeName")
        return runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { out ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: return null
            dest.absolutePath
        }.getOrNull()
    }

    override fun onDestroy() {
        ioWorker.shutdown()
        super.onDestroy()
    }
}
