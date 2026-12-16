package org.nadios.link.model

import org.json.JSONArray
import org.json.JSONObject

object LinkJson {
    fun parseSnapshot(rawJson: String): AndroidLinkSnapshot? {
        if (rawJson.isBlank()) return null
        return runCatching {
            val obj = JSONObject(rawJson)
            AndroidLinkSnapshot(
                enabled = obj.optBoolean("enabled", true),
                syncPaused = obj.optBoolean("sync_paused", false),
                allowRootShell = obj.optBoolean("allow_root_shell", false),
                deviceId = obj.optString("device_id", ""),
                deviceName = obj.optString("device_name", ""),
                fingerprint = obj.optString("fingerprint", ""),
                platform = obj.optString("platform", "android"),
                tier = DeviceTier.fromWire(obj.optString("tier", "standard")),
                capabilities = parseStringArray(obj.optJSONArray("capabilities")),
                tlsPort = obj.optInt("tls_port", LinkContract.DEFAULT_TLS_PORT),
                discoveryPort = obj.optInt("discovery_port", LinkContract.DEFAULT_DISCOVERY_PORT),
                lanIps = parseStringArray(obj.optJSONArray("lan_ips")),
                qrUri = obj.optString("qr_uri", ""),
                qrSize = obj.optInt("qr_size", 0),
                qrModules = parseIntArray(obj.optJSONArray("qr_modules")),
                discoveredPeers = parseDiscoveredPeers(obj.optJSONArray("discovered_peers")),
                pairedPeers = parsePairedPeers(obj.optJSONArray("paired_peers")),
                pendingPairs = parsePendingPairs(obj.optJSONArray("pending_pairs")),
                pendingRemoteClipboard = obj.optJSONObject("pending_remote_clipboard")?.let(::parsePendingClipboard),
                lastClipboard = obj.optJSONObject("last_clipboard")?.let(::parseClipboardSummary),
                transfers = parseTransfers(obj.optJSONArray("transfers")),
            )
        }.getOrNull()
    }

    fun parsePendingClipboardJson(rawJson: String): PendingRemoteClipboard? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return runCatching { parsePendingClipboard(JSONObject(trimmed)) }.getOrNull()
    }

    fun parsePendingPairJson(rawJson: String): PendingPairView? {
        if (rawJson.isBlank()) return null
        return runCatching { parsePendingPair(JSONObject(rawJson)) }.getOrNull()
    }

    fun parseReceivedFileJson(rawJson: String): ReceivedFileNotice? {
        if (rawJson.isBlank()) return null
        return runCatching {
            val obj = JSONObject(rawJson)
            ReceivedFileNotice(
                batchId = obj.optString("batch_id", ""),
                peerId = obj.optString("peer_id", ""),
                peerName = obj.optString("peer_name", ""),
                fileName = obj.optString("file_name", ""),
                tempPath = obj.optString("temp_path", ""),
                size = obj.optLong("size", 0L),
                fileIndex = obj.optInt("file_index", 1),
                fileTotal = obj.optInt("file_total", 1),
            )
        }.getOrNull()
    }

    fun parseTransferJson(rawJson: String): TransferRecord? {
        if (rawJson.isBlank()) return null
        return runCatching { parseTransfer(JSONObject(rawJson)) }.getOrNull()
    }

    fun parseNativeResult(rawJson: String): Pair<Boolean, String?> {
        if (rawJson.isBlank()) return false to "Empty native response"
        return runCatching {
            val obj = JSONObject(rawJson)
            val ok = obj.optBoolean("ok", false)
            val err = if (obj.has("error") && !obj.isNull("error")) obj.optString("error", "") else null
            ok to err?.takeIf { it.isNotBlank() }
        }.getOrElse { false to (it.message ?: "Invalid native JSON") }
    }

    fun parseRootExecResponseJson(
        ok: Boolean,
        exitCode: Int,
        stdout: String,
        stderr: String,
        durationMs: Long,
    ): String {
        return JSONObject().apply {
            put("ok", ok)
            put("exit_code", exitCode)
            put("stdout", stdout)
            put("stderr", stderr)
            put("duration_ms", durationMs)
        }.toString()
    }

    fun isValidPairQrUri(uri: String): Boolean {
        val t = uri.trim()
        return t.startsWith("nadi-link://pair?") &&
            t.contains("v=2") &&
            t.contains("pk=") &&
            t.contains("ip=")
    }

    private fun parseStringArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i -> arr.optString(i, "") }.filter { it.isNotEmpty() }
    }

    private fun parseIntArray(arr: JSONArray?): List<Int> {
        if (arr == null) return emptyList()
        return List(arr.length()) { i -> arr.optInt(i, 0) }
    }

    private fun parseDiscoveredPeers(arr: JSONArray?): List<DiscoveredPeer> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    DiscoveredPeer(
                        deviceId = obj.optString("device_id", ""),
                        deviceName = obj.optString("device_name", ""),
                        platform = obj.optString("platform", "linux"),
                        tier = DeviceTier.fromWire(obj.optString("tier", "desktop")),
                        capabilities = parseStringArray(obj.optJSONArray("capabilities")),
                        ip = obj.optString("ip", ""),
                        tlsPort = obj.optInt("tls_port", LinkContract.DEFAULT_TLS_PORT),
                        fingerprint = obj.optString("fingerprint", ""),
                        isTrusted = obj.optBoolean("is_trusted", false),
                    ),
                )
            }
        }
    }

    private fun parsePairedPeers(arr: JSONArray?): List<PairedPeerStatus> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(
                    PairedPeerStatus(
                        deviceId = obj.optString("device_id", ""),
                        deviceName = obj.optString("device_name", ""),
                        platform = obj.optString("platform", "linux"),
                        tier = DeviceTier.fromWire(obj.optString("tier", "desktop")),
                        capabilities = parseStringArray(obj.optJSONArray("capabilities")),
                        fingerprint = obj.optString("fingerprint", ""),
                        connected = obj.optBoolean("connected", false),
                        ip = if (obj.isNull("ip")) null else obj.optString("ip", "").takeIf { it.isNotEmpty() },
                        tlsPort = obj.optInt("tls_port", LinkContract.DEFAULT_TLS_PORT),
                        rttMs = if (obj.isNull("rtt_ms")) null else obj.optLong("rtt_ms", 0L),
                        lastSeenMs = if (obj.isNull("last_seen_ms")) null else obj.optLong("last_seen_ms", 0L),
                        clipboardEnabled = obj.optBoolean("clipboard_enabled", true),
                        allowRootShell = obj.optBoolean("allow_root_shell", false),
                    ),
                )
            }
        }
    }

    private fun parsePendingPairs(arr: JSONArray?): List<PendingPairView> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(parsePendingPair(obj))
            }
        }
    }

    private fun parsePendingPair(obj: JSONObject): PendingPairView = PendingPairView(
        sessionId = obj.optString("session_id", ""),
        peerId = obj.optString("peer_id", ""),
        peerName = obj.optString("peer_name", ""),
        peerPlatform = obj.optString("peer_platform", "linux"),
        peerTier = DeviceTier.fromWire(obj.optString("peer_tier", "desktop")),
        peerIp = obj.optString("peer_ip", ""),
        peerTlsPort = obj.optInt("peer_tls_port", LinkContract.DEFAULT_TLS_PORT),
        peerFingerprint = obj.optString("peer_fingerprint", ""),
        sasCode = obj.optString("sas_code", "------"),
        isInitiator = obj.optBoolean("is_initiator", false),
        state = obj.optString("state", "pending"),
    )

    private fun parsePendingClipboard(obj: JSONObject): PendingRemoteClipboard = PendingRemoteClipboard(
        messageId = obj.optString("message_id", ""),
        peerId = obj.optString("peer_id", ""),
        peerName = obj.optString("peer_name", ""),
        kind = obj.optString("kind", "text"),
        mime = obj.optString("mime", "text/plain;charset=utf-8"),
        text = if (obj.isNull("text")) null else obj.optString("text", ""),
        imagePath = if (obj.isNull("image_path")) null else obj.optString("image_path", ""),
        size = obj.optInt("size", 0),
        timestampMs = obj.optLong("timestamp_ms", 0L),
    )

    private fun parseClipboardSummary(obj: JSONObject): ClipboardSummary = ClipboardSummary(
        direction = TransferDirection.fromWire(obj.optString("direction", "receive")),
        peerName = obj.optString("peer_name", ""),
        kind = obj.optString("kind", "text"),
        size = obj.optInt("size", 0),
        timestampMs = obj.optLong("timestamp_ms", 0L),
    )

    private fun parseTransfers(arr: JSONArray?): List<TransferRecord> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                add(parseTransfer(obj))
            }
        }
    }

    private fun parseTransfer(obj: JSONObject): TransferRecord = TransferRecord(
        id = obj.optString("id", ""),
        peerId = obj.optString("peer_id", ""),
        peerName = obj.optString("peer_name", ""),
        direction = TransferDirection.fromWire(obj.optString("direction", "send")),
        summary = obj.optString("summary", ""),
        fileCount = obj.optInt("file_count", 1),
        bytesTransferred = obj.optLong("bytes_transferred", 0L),
        totalBytes = obj.optLong("total_bytes", 0L),
        state = TransferState.fromWire(obj.optString("state", "transferring")),
        errorMessage = if (obj.isNull("error_message")) null else obj.optString("error_message", "").takeIf { it.isNotEmpty() },
        destPath = if (obj.isNull("dest_path")) null else obj.optString("dest_path", "").takeIf { it.isNotEmpty() },
        updatedAtMs = obj.optLong("updated_at_ms", 0L),
    )
}
