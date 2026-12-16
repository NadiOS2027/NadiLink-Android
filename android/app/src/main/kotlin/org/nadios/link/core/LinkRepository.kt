package org.nadios.link.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.service.quicksettings.TileService
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.nadios.link.R
import org.nadios.link.model.AndroidLinkSnapshot
import org.nadios.link.model.DeviceTier
import org.nadios.link.model.LinkContract
import org.nadios.link.model.LinkJson
import org.nadios.link.model.LinkUiState
import org.nadios.link.model.PendingPairView
import org.nadios.link.model.PendingRemoteClipboard
import org.nadios.link.model.RootExecAuditEntry
import org.nadios.link.model.TransferState
import org.nadios.link.nativebridge.NadiLinkNative
import org.nadios.link.tier.coloros.ColorOsDetector
import org.nadios.link.tier.coloros.FluidCloudBridge
import org.nadios.link.tier.coloros.OShareLoopbackBridge
import org.nadios.link.tier.root.RootEnvironmentDetector
import org.nadios.link.tier.root.RootShellExecutor
import org.nadios.link.tiles.PullClipboardTileService
import org.nadios.link.tiles.PushClipboardTileService
import org.nadios.link.ui.MainActivity

/**
 * Application singleton owning the single in-process `NadiLinkNative` Rust-JNI engine,
 * 3-tier capability detection (Standard / Root / ColorOS), and reactive `StateFlow<LinkUiState>`.
 */
class LinkRepository private constructor(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val ioExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "nadi-link-io").apply { isDaemon = true }
    }

    private val _uiState = MutableStateFlow(
        LinkUiState(
            nativeLoaded = NadiLinkNative.libraryLoaded,
            oshareHookWanted = prefs.getBoolean(KEY_OSHARE_WANTED, true),
            fluidCloudWanted = prefs.getBoolean(KEY_FLUID_WANTED, true),
            lastError = NadiLinkNative.loadError?.let { "Native JNI load error: $it" },
        ),
    )
    val uiState: StateFlow<LinkUiState> = _uiState.asStateFlow()

    val stateDir: File = File(appContext.filesDir, "nadi_link_state")
    val stagingDir: File = File(appContext.cacheDir, "nadi_link_staging")

    private val callbacks = object : NadiLinkNative.Callbacks {
        override fun onStateChanged(snapshotJson: String) {
            val snap = LinkJson.parseSnapshot(snapshotJson) ?: return
            _uiState.update { cur ->
                cur.copy(engineStarted = true, snapshot = snap)
            }
            requestTileRefresh()
        }

        override fun onPairingRequested(pairJson: String) {
            val pair = LinkJson.parsePendingPairJson(pairJson) ?: return
            notifyPairingRequest(pair)
        }

        override fun onClipboardReceived(clipJson: String) {
            val pending = LinkJson.parsePendingClipboardJson(clipJson) ?: return
            requestTileRefresh()
            notifyIncomingClipboard(pending)
        }

        override fun onFileReceived(fileJson: String) {
            val notice = LinkJson.parseReceivedFileJson(fileJson) ?: return
            ioExecutor.execute {
                val uri = DownloadStorageHelper.moveStagedFileToDownloads(
                    appContext,
                    notice.tempPath,
                    notice.fileName,
                )
                if (notice.fileIndex >= notice.fileTotal) {
                    val label = if (uri != null) {
                        "Saved to Downloads/Nadi Link: ${notice.fileName}"
                    } else {
                        "Received: ${notice.fileName}"
                    }
                    FluidCloudBridge.showTransferDone(
                        appContext,
                        direction = "receive",
                        peerName = notice.peerName,
                        summary = label,
                    )
                }
            }
        }

        override fun onTransferUpdated(transferJson: String) {
            val rec = LinkJson.parseTransferJson(transferJson) ?: return
            if (rec.state == TransferState.TRANSFERRING && _uiState.value.fluidCloudWanted) {
                val pct = (rec.progressFraction * 100f).toInt()
                FluidCloudBridge.showTransferProgress(
                    appContext,
                    direction = rec.direction.wire,
                    peerName = rec.peerName,
                    summary = rec.summary,
                    percent = pct,
                    isMilestone = false,
                )
            } else if (rec.state == TransferState.COMPLETED && rec.direction.wire == "send") {
                FluidCloudBridge.showTransferDone(
                    appContext,
                    direction = "send",
                    peerName = rec.peerName,
                    summary = rec.summary,
                )
            } else if (rec.state == TransferState.FAILED) {
                FluidCloudBridge.showTransferError(
                    appContext,
                    direction = rec.direction.wire,
                    peerName = rec.peerName,
                    error = rec.errorMessage ?: "Transfer failed",
                )
            }
        }

        override fun onRootExec(command: String, timeoutSecs: Long): String {
            val state = _uiState.value
            val allowed = state.rootStatus.available && state.snapshot.allowRootShell
            val res = RootShellExecutor.execute(command, timeoutSecs, allowed)
            _uiState.update { cur ->
                cur.copy(auditLog = (listOf(res.audit) + cur.auditLog).take(30))
            }
            if (res.audit.allowed) {
                notifyRootCommandExecuted(res.audit)
            }
            return res.json
        }
    }

    init {
        ensureNotificationChannels()
        ColorOsDetector.ensureXposedListener { refreshEnvironmentAsync() }
        refreshEnvironmentAsync()
    }

    fun startEngineAsync() {
        ioExecutor.execute { startEngineSync() }
    }

    @Synchronized
    fun startEngineSync(): Boolean {
        if (!NadiLinkNative.libraryLoaded) return false
        if (_uiState.value.engineStarted) {
            refreshSnapshotSync()
            return true
        }
        stateDir.mkdirs()
        stagingDir.mkdirs()

        val root = RootEnvironmentDetector.detect()
        val colorOs = ColorOsDetector.detect(appContext)
        _uiState.update { it.copy(rootStatus = root, colorOsStatus = colorOs) }

        val cur = _uiState.value
        val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android Device"
        val resJson = NadiLinkNative.nativeStart(
            stateDir = stateDir.absolutePath,
            stagingDir = stagingDir.absolutePath,
            deviceName = defaultName,
            tier = cur.effectiveTier.wire,
            capabilities = cur.effectiveCapabilities.toTypedArray(),
            callbacks = callbacks,
        )
        val (ok, err) = LinkJson.parseNativeResult(resJson)
        if (!ok) {
            _uiState.update { it.copy(lastError = err ?: "Failed starting engine") }
            return false
        }

        val allowRoot = prefs.getBoolean(KEY_ALLOW_ROOT_SHELL, false) && root.available
        if (allowRoot) {
            pushCapabilitiesSync(allowRoot)
        }
        OShareLoopbackBridge.start(appContext, this)
        OShareLoopbackBridge.publishToXposed(ColorOsDetector.currentXposedService())
        if (!File(appContext.filesDir, SERVICE_ENABLED_FLAG_FILE).exists()) {
            writeServiceEnabledFlag(true)
        }
        _uiState.update { it.copy(engineStarted = true, lastError = null) }
        refreshSnapshotSync()
        return true
    }

    fun stopEngineSync() {
        if (!NadiLinkNative.libraryLoaded || !_uiState.value.engineStarted) return
        NadiLinkNative.nativeStop()
        _uiState.update { it.copy(engineStarted = false) }
    }

    fun refreshEnvironmentAsync() {
        ioExecutor.execute {
            val root = RootEnvironmentDetector.detect()
            val colorOs = ColorOsDetector.detect(appContext)
            OShareLoopbackBridge.publishToXposed(ColorOsDetector.currentXposedService())
            _uiState.update { it.copy(rootStatus = root, colorOsStatus = colorOs) }
            if (_uiState.value.engineStarted) {
                val allowRoot = _uiState.value.snapshot.allowRootShell && root.available
                pushCapabilitiesSync(allowRoot)
            }
        }
    }

    fun refreshSnapshotAsync() {
        ioExecutor.execute { refreshSnapshotSync() }
    }

    fun refreshSnapshotSync(): AndroidLinkSnapshot? {
        if (!NadiLinkNative.libraryLoaded || !_uiState.value.engineStarted) return null
        val json = NadiLinkNative.nativeGetSnapshotJson()
        val snap = LinkJson.parseSnapshot(json) ?: return null
        _uiState.update { it.copy(snapshot = snap) }
        requestTileRefresh()
        return snap
    }

    fun currentSnapshotJsonFast(): String {
        if (!NadiLinkNative.libraryLoaded || !_uiState.value.engineStarted) return "{}"
        return NadiLinkNative.nativeGetSnapshotJson()
    }

    private fun pushCapabilitiesSync(allowRootShell: Boolean) {
        val state = _uiState.value
        val tier = state.effectiveTier
        val caps = buildList {
            add(LinkContract.CAP_CLIPBOARD)
            add(LinkContract.CAP_FILES)
            add(LinkContract.CAP_QR_PAIR)
            if (state.rootStatus.available && allowRootShell) add(LinkContract.CAP_ROOT_SHELL)
            if (state.colorOsStatus.isColorOs && state.oshareHookWanted && state.colorOsStatus.oshareHookEnabled) {
                add(LinkContract.CAP_OSHARE)
            }
            if (state.fluidCloudWanted && state.colorOsStatus.fluidCloudSupported) {
                add(LinkContract.CAP_FLUID_CLOUD)
            }
        }
        NadiLinkNative.nativeSetTierAndCapabilities(
            tier = tier.wire,
            capabilities = caps.toTypedArray(),
            allowRootShell = allowRootShell,
        )
    }

    fun setEnabled(enabled: Boolean) {
        writeServiceEnabledFlag(enabled)
        runAsyncNative("setEnabled") {
            NadiLinkNative.nativeSetEnabled(enabled)
        }
    }

    private fun writeServiceEnabledFlag(enabled: Boolean) {
        runCatching {
            File(appContext.filesDir, SERVICE_ENABLED_FLAG_FILE).writeText(if (enabled) "1" else "0")
        }
    }

    fun setSyncPaused(paused: Boolean) = runAsyncNative("setSyncPaused") {
        NadiLinkNative.nativeSetSyncPaused(paused)
    }

    fun setDeviceName(name: String) = runAsyncNative("setDeviceName") {
        NadiLinkNative.nativeSetDeviceName(name.trim())
    }

    fun setPeerClipboardEnabled(deviceId: String, enabled: Boolean) = runAsyncNative("setPeerClipboardEnabled") {
        NadiLinkNative.nativeSetPeerClipboardEnabled(deviceId, enabled)
    }

    fun setAllowRootShell(allow: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_ROOT_SHELL, allow).apply()
        ioExecutor.execute {
            if (_uiState.value.engineStarted) {
                pushCapabilitiesSync(allow && _uiState.value.rootStatus.available)
                refreshSnapshotSync()
            }
        }
    }

    fun setOShareHookWanted(wanted: Boolean) {
        prefs.edit().putBoolean(KEY_OSHARE_WANTED, wanted).apply()
        _uiState.update { it.copy(oshareHookWanted = wanted) }
        ioExecutor.execute {
            if (_uiState.value.engineStarted) {
                pushCapabilitiesSync(_uiState.value.snapshot.allowRootShell)
            }
        }
    }

    fun setFluidCloudWanted(wanted: Boolean) {
        prefs.edit().putBoolean(KEY_FLUID_WANTED, wanted).apply()
        _uiState.update { it.copy(fluidCloudWanted = wanted) }
        ioExecutor.execute {
            if (_uiState.value.engineStarted) {
                pushCapabilitiesSync(_uiState.value.snapshot.allowRootShell)
            }
        }
    }

    fun triggerRescan() = runAsyncNative("rescan") {
        NadiLinkNative.nativeTriggerRescan()
    }

    fun startPair(deviceId: String) = runAsyncNative("startPair") {
        NadiLinkNative.nativeStartPair(deviceId)
    }

    fun startPairDirect(ip: String, port: Int) = runAsyncNative("startPairDirect") {
        NadiLinkNative.nativeStartPairDirect(ip.trim(), port)
    }

    fun startPairFromQrUri(uri: String) = runAsyncNative("startPairFromQrUri") {
        NadiLinkNative.nativeStartPairFromQrUri(uri.trim())
    }

    fun approvePair(sessionId: String) = runAsyncNative("approvePair") {
        NadiLinkNative.nativeApprovePair(sessionId)
    }

    fun rejectPair(sessionId: String) = runAsyncNative("rejectPair") {
        NadiLinkNative.nativeRejectPair(sessionId)
    }

    fun unpair(deviceId: String) = runAsyncNative("unpair") {
        NadiLinkNative.nativeUnpair(deviceId)
    }

    fun sendFilesAsync(peerId: String, paths: List<String>) {
        ioExecutor.execute {
            val (ok, err) = sendFilesSync(peerId, paths)
            _uiState.update { cur ->
                cur.copy(
                    lastStatusBanner = if (ok) "Transfer started (${paths.size} file(s))" else null,
                    lastError = err,
                )
            }
        }
    }

    fun sendFilesSync(peerId: String, paths: List<String>): Pair<Boolean, String?> {
        if (!startEngineSync()) return false to (_uiState.value.lastError ?: "Engine not ready")
        return LinkJson.parseNativeResult(
            NadiLinkNative.nativeSendFiles(peerId, paths.toTypedArray()),
        )
    }

    fun cancelTransfer(batchId: String) = runAsyncNative("cancelTransfer") {
        NadiLinkNative.nativeCancelTransfer(batchId)
    }

    fun clearTransfers() = runAsyncNative("clearTransfers") {
        NadiLinkNative.nativeClearTransfers()
    }

    fun pushClipboardTextSync(peerId: String = "", text: String): Pair<Boolean, String?> {
        if (text.isEmpty()) return false to "Clipboard text is empty"
        if (!startEngineSync()) return false to "Engine unavailable"
        val res = LinkJson.parseNativeResult(NadiLinkNative.nativePushClipboardText(peerId, text))
        if (res.first) {
            FluidCloudBridge.showClipboardFeedback(
                appContext,
                isPush = true,
                title = "Clipboard sent to Nadi OS",
                detail = "${text.length} chars",
            )
            refreshSnapshotSync()
        } else {
            FluidCloudBridge.showClipboardFeedback(
                appContext,
                isPush = true,
                title = "Clipboard send failed",
                detail = res.second ?: "Check connection",
                isError = true,
            )
        }
        return res
    }

    fun pushClipboardImageSync(peerId: String = "", bytes: ByteArray): Pair<Boolean, String?> {
        if (bytes.isEmpty()) return false to "Clipboard image is empty"
        if (!startEngineSync()) return false to "Engine unavailable"
        val res = LinkJson.parseNativeResult(NadiLinkNative.nativePushClipboardImage(peerId, bytes))
        if (res.first) {
            FluidCloudBridge.showClipboardFeedback(
                appContext,
                isPush = true,
                title = "Image sent to Nadi OS",
                detail = "${bytes.size / 1024} KiB",
            )
            refreshSnapshotSync()
        }
        return res
    }

    fun pullClipboardIntoAndroidSync(peerId: String = ""): Pair<Boolean, String?> {
        if (!startEngineSync()) return false to "Engine unavailable"
        val raw = NadiLinkNative.nativePullClipboard(peerId)
        val (ok, err) = LinkJson.parseNativeResult(raw)
        if (!ok) {
            FluidCloudBridge.showClipboardFeedback(
                appContext,
                isPush = false,
                title = "Pull clipboard failed",
                detail = err ?: "No clipboard available from PC",
                isError = true,
            )
            return false to err
        }

        val clipObj = runCatching {
            org.json.JSONObject(raw).optJSONObject("clipboard")
        }.getOrNull() ?: return false to "Empty clipboard payload"
        val pending = LinkJson.parsePendingClipboardJson(clipObj.toString())
            ?: return false to "Invalid clipboard payload"

        val written = applyPendingClipboardToSystem(pending)
        return if (written) {
            NadiLinkNative.nativeClearPendingRemoteClipboard()
            FluidCloudBridge.showClipboardFeedback(
                appContext,
                isPush = false,
                title = "Pulled from ${pending.peerName}",
                detail = if (pending.kind == "text") "${pending.size} bytes text" else "Image copied",
            )
            refreshSnapshotSync()
            true to null
        } else {
            false to "Failed writing Android clipboard"
        }
    }

    fun applyPendingClipboardToSystem(pending: PendingRemoteClipboard): Boolean {
        val cm = appContext.getSystemService(ClipboardManager::class.java) ?: return false
        return if (pending.kind == "text") {
            val text = pending.text ?: return false
            cm.setPrimaryClip(ClipData.newPlainText("Nadi Link", text))
            true
        } else {
            val path = pending.imagePath ?: return false
            val f = File(path)
            if (!f.exists()) return false
            val bytes = f.readBytes()
            val uri = ClipboardImageProvider.createUriForBytes(appContext, pending.mime, bytes)
                ?: return false
            cm.setPrimaryClip(ClipData.newUri(appContext.contentResolver, "Nadi Link Image", uri))
            true
        }
    }

    fun clearError() {
        _uiState.update { it.copy(lastError = null, lastStatusBanner = null) }
    }

    private fun runAsyncNative(tag: String, call: () -> String) {
        ioExecutor.execute {
            if (!NadiLinkNative.libraryLoaded) {
                _uiState.update { it.copy(lastError = "Native JNI library not loaded") }
                return@execute
            }
            val (ok, err) = LinkJson.parseNativeResult(call())
            if (!ok) {
                _uiState.update { it.copy(lastError = "$tag: ${err ?: "failed"}") }
            } else {
                _uiState.update { it.copy(lastError = null) }
            }
            refreshSnapshotSync()
        }
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, PushClipboardTileService::class.java),
            )
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, PullClipboardTileService::class.java),
            )
        }
    }

    private fun ensureNotificationChannels() {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_SERVICE) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_SERVICE,
                    appContext.getString(R.string.notification_service_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        if (nm.getNotificationChannel(CHANNEL_EVENTS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_EVENTS,
                    appContext.getString(R.string.notification_events_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
    }

    private fun notifyPairingRequest(pair: PendingPairView) {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pi = PendingIntent.getActivity(
            appContext,
            7201,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = android.app.Notification.Builder(appContext, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_link_status)
            .setContentTitle("${pair.peerName} wants to pair")
            .setContentText("6-digit SAS code: ${pair.sasCode}")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(7201, n)
    }

    private fun notifyIncomingClipboard(pending: PendingRemoteClipboard) {
        FluidCloudBridge.showClipboardFeedback(
            appContext,
            isPush = false,
            title = "Clipboard ready from ${pending.peerName}",
            detail = "Tap 'Pull Clipboard' Quick Settings tile to apply",
        )
    }

    private fun notifyRootCommandExecuted(audit: RootExecAuditEntry) {
        val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
        val n = android.app.Notification.Builder(appContext, CHANNEL_EVENTS)
            .setSmallIcon(R.drawable.ic_link_status)
            .setContentTitle("Remote Root Shell executed")
            .setContentText("${audit.command} (exit ${audit.exitCode})")
            .setAutoCancel(true)
            .build()
        nm.notify(7202, n)
    }

    companion object {
        const val CHANNEL_SERVICE = "nadi_link_service"
        const val CHANNEL_EVENTS = "nadi_link_events"
        const val SERVICE_ENABLED_FLAG_FILE = "service_enabled.flag"
        private const val PREFS_NAME = "nadi_link_prefs"
        private const val KEY_ALLOW_ROOT_SHELL = "allow_root_shell"
        private const val KEY_OSHARE_WANTED = "oshare_wanted"
        private const val KEY_FLUID_WANTED = "fluid_wanted"

        fun isServiceEnabledFlag(context: Context): Boolean {
            val file = File(context.applicationContext.filesDir, SERVICE_ENABLED_FLAG_FILE)
            if (!file.exists()) return true
            return runCatching { file.readText().trim() != "0" }.getOrDefault(true)
        }

        @Volatile
        private var instance: LinkRepository? = null

        fun getInstance(context: Context): LinkRepository {
            return instance ?: synchronized(this) {
                instance ?: LinkRepository(context).also { instance = it }
            }
        }
    }
}
