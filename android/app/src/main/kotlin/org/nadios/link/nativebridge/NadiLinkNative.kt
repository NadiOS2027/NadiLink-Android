package org.nadios.link.nativebridge

object NadiLinkNative {
    interface Callbacks {
        fun onStateChanged(snapshotJson: String)
        fun onPairingRequested(pairJson: String)
        fun onClipboardReceived(clipJson: String)
        fun onFileReceived(fileJson: String)
        fun onTransferUpdated(transferJson: String)
        fun onRootExec(command: String, timeoutSecs: Long): String
    }

    @Volatile
    var libraryLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("nadi_link_jni")
            libraryLoaded = true
        } catch (t: Throwable) {
            libraryLoaded = false
            loadError = t.message ?: t.javaClass.simpleName
        }
    }

    @JvmStatic
    external fun nativeStart(
        stateDir: String,
        stagingDir: String,
        deviceName: String,
        tier: String,
        capabilities: Array<String>,
        callbacks: Callbacks,
    ): String

    @JvmStatic
    external fun nativeStop(): String

    @JvmStatic
    external fun nativeGetSnapshotJson(): String

    @JvmStatic
    external fun nativeGetPendingRemoteClipboardJson(): String

    @JvmStatic
    external fun nativeClearPendingRemoteClipboard(): String

    @JvmStatic
    external fun nativeSetEnabled(enabled: Boolean): String

    @JvmStatic
    external fun nativeSetDeviceName(name: String): String

    @JvmStatic
    external fun nativeSetSyncPaused(paused: Boolean): String

    @JvmStatic
    external fun nativeSetTierAndCapabilities(
        tier: String,
        capabilities: Array<String>,
        allowRootShell: Boolean,
    ): String

    @JvmStatic
    external fun nativeSetPeerClipboardEnabled(deviceId: String, enabled: Boolean): String

    @JvmStatic
    external fun nativeTriggerRescan(): String

    @JvmStatic
    external fun nativeStartPair(deviceId: String): String

    @JvmStatic
    external fun nativeStartPairDirect(ip: String, port: Int): String

    @JvmStatic
    external fun nativeStartPairFromQrUri(uri: String): String

    @JvmStatic
    external fun nativeApprovePair(sessionId: String): String

    @JvmStatic
    external fun nativeRejectPair(sessionId: String): String

    @JvmStatic
    external fun nativeUnpair(deviceId: String): String

    @JvmStatic
    external fun nativePushClipboardText(peerId: String, text: String): String

    @JvmStatic
    external fun nativePushClipboardImage(peerId: String, bytes: ByteArray): String

    @JvmStatic
    external fun nativePullClipboard(peerId: String): String

    @JvmStatic
    external fun nativeSendFiles(peerId: String, paths: Array<String>): String

    @JvmStatic
    external fun nativeCancelTransfer(batchId: String): String

    @JvmStatic
    external fun nativeClearTransfers(): String
}
