package org.nadios.link.model

enum class DeviceTier(val wire: String) {
    DESKTOP("desktop"),
    STANDARD("standard"),
    ROOT("root"),
    COLOR_OS("color_os"),
    ;

    companion object {
        fun fromWire(raw: String?): DeviceTier = when (raw?.trim()?.lowercase()) {
            "desktop" -> DESKTOP
            "root" -> ROOT
            "color_os", "coloros" -> COLOR_OS
            else -> STANDARD
        }
    }
}

enum class TransferDirection(val wire: String) {
    SEND("send"),
    RECEIVE("receive"),
    ;

    companion object {
        fun fromWire(raw: String?): TransferDirection =
            if (raw?.trim()?.lowercase() == "send") SEND else RECEIVE
    }
}

enum class TransferState(val wire: String) {
    TRANSFERRING("transferring"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled"),
    ;

    companion object {
        fun fromWire(raw: String?): TransferState = when (raw?.trim()?.lowercase()) {
            "completed" -> COMPLETED
            "failed" -> FAILED
            "cancelled" -> CANCELLED
            else -> TRANSFERRING
        }
    }
}

data class DiscoveredPeer(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val tier: DeviceTier,
    val capabilities: List<String>,
    val ip: String,
    val tlsPort: Int,
    val fingerprint: String,
    val isTrusted: Boolean,
)

data class PairedPeerStatus(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val tier: DeviceTier,
    val capabilities: List<String>,
    val fingerprint: String,
    val connected: Boolean,
    val ip: String?,
    val tlsPort: Int,
    val rttMs: Long?,
    val lastSeenMs: Long?,
    val clipboardEnabled: Boolean,
    val allowRootShell: Boolean,
)

data class PendingPairView(
    val sessionId: String,
    val peerId: String,
    val peerName: String,
    val peerPlatform: String,
    val peerTier: DeviceTier,
    val peerIp: String,
    val peerTlsPort: Int,
    val peerFingerprint: String,
    val sasCode: String,
    val isInitiator: Boolean,
    val state: String,
)

data class PendingRemoteClipboard(
    val messageId: String,
    val peerId: String,
    val peerName: String,
    val kind: String, // "text" | "image"
    val mime: String,
    val text: String?,
    val imagePath: String?,
    val size: Int,
    val timestampMs: Long,
)

data class TransferRecord(
    val id: String,
    val peerId: String,
    val peerName: String,
    val direction: TransferDirection,
    val summary: String,
    val fileCount: Int,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val state: TransferState,
    val errorMessage: String?,
    val destPath: String?,
    val updatedAtMs: Long,
) {
    val progressFraction: Float
        get() = if (totalBytes <= 0L) 0f else (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}

data class ClipboardSummary(
    val direction: TransferDirection,
    val peerName: String,
    val kind: String,
    val size: Int,
    val timestampMs: Long,
)

data class ReceivedFileNotice(
    val batchId: String,
    val peerId: String,
    val peerName: String,
    val fileName: String,
    val tempPath: String,
    val size: Long,
    val fileIndex: Int,
    val fileTotal: Int,
)

data class AndroidLinkSnapshot(
    val enabled: Boolean = true,
    val syncPaused: Boolean = false,
    val allowRootShell: Boolean = false,
    val deviceId: String = "",
    val deviceName: String = "",
    val fingerprint: String = "",
    val platform: String = "android",
    val tier: DeviceTier = DeviceTier.STANDARD,
    val capabilities: List<String> = emptyList(),
    val tlsPort: Int = LinkContract.DEFAULT_TLS_PORT,
    val discoveryPort: Int = LinkContract.DEFAULT_DISCOVERY_PORT,
    val lanIps: List<String> = emptyList(),
    val qrUri: String = "",
    val qrSize: Int = 0,
    val qrModules: List<Int> = emptyList(),
    val discoveredPeers: List<DiscoveredPeer> = emptyList(),
    val pairedPeers: List<PairedPeerStatus> = emptyList(),
    val pendingPairs: List<PendingPairView> = emptyList(),
    val pendingRemoteClipboard: PendingRemoteClipboard? = null,
    val lastClipboard: ClipboardSummary? = null,
    val transfers: List<TransferRecord> = emptyList(),
)

data class RootStatus(
    val available: Boolean = false,
    val detail: String = "",
)

data class ColorOsStatus(
    val isColorOs: Boolean = false,
    val romVersion: String = "",
    val hasOShareApp: Boolean = false,
    val xposedServiceConnected: Boolean = false,
    val oshareHookEnabled: Boolean = false,
    val fluidCloudSupported: Boolean = false,
)

data class RootExecAuditEntry(
    val timestampMs: Long,
    val command: String,
    val exitCode: Int,
    val durationMs: Long,
    val allowed: Boolean,
)

data class LinkUiState(
    val engineStarted: Boolean = false,
    val nativeLoaded: Boolean = false,
    val snapshot: AndroidLinkSnapshot = AndroidLinkSnapshot(),
    val rootStatus: RootStatus = RootStatus(),
    val colorOsStatus: ColorOsStatus = ColorOsStatus(),
    val oshareHookWanted: Boolean = true,
    val fluidCloudWanted: Boolean = true,
    val auditLog: List<RootExecAuditEntry> = emptyList(),
    val lastStatusBanner: String? = null,
    val lastError: String? = null,
) {
    val effectiveTier: DeviceTier
        get() = when {
            colorOsStatus.isColorOs && (colorOsStatus.hasOShareApp || colorOsStatus.fluidCloudSupported) -> DeviceTier.COLOR_OS
            rootStatus.available -> DeviceTier.ROOT
            else -> DeviceTier.STANDARD
        }

    val effectiveCapabilities: List<String>
        get() = buildList {
            add(LinkContract.CAP_CLIPBOARD)
            add(LinkContract.CAP_FILES)
            add(LinkContract.CAP_QR_PAIR)
            if (rootStatus.available && snapshot.allowRootShell) {
                add(LinkContract.CAP_ROOT_SHELL)
            }
            if (colorOsStatus.isColorOs && oshareHookWanted && colorOsStatus.oshareHookEnabled) {
                add(LinkContract.CAP_OSHARE)
            }
            if (fluidCloudWanted && colorOsStatus.fluidCloudSupported) {
                add(LinkContract.CAP_FLUID_CLOUD)
            }
        }
}

object LinkContract {
    const val APP_PACKAGE = "org.nadios.link"
    const val PROTOCOL_VERSION = 2
    const val DEFAULT_DISCOVERY_PORT = 45886
    const val DEFAULT_TLS_PORT = 45887
    const val OSHARE_PACKAGE = "com.coloros.oshare"
    const val OSHARE_MAC_PREFIX = "nadi_lan:"
    const val MAX_CLIP_IMAGE_BYTES = 20 * 1024 * 1024

    const val CAP_CLIPBOARD = "clipboard"
    const val CAP_FILES = "files"
    const val CAP_ROOT_SHELL = "root_shell"
    const val CAP_OSHARE = "oshare"
    const val CAP_FLUID_CLOUD = "fluid_cloud"
    const val CAP_QR_PAIR = "qr_pair"

    fun oshareVirtualMac(deviceId: String): String = "$OSHARE_MAC_PREFIX$deviceId"

    fun parseDeviceIdFromOshareMac(mac: String?): String? {
        if (mac == null || !mac.startsWith(OSHARE_MAC_PREFIX)) return null
        val id = mac.removePrefix(OSHARE_MAC_PREFIX)
        return id.takeIf { it.isNotEmpty() }
    }
}
