package org.nadios.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nadios.link.core.ClipboardImageProvider
import org.nadios.link.model.ColorOsStatus
import org.nadios.link.model.DeviceTier
import org.nadios.link.model.LinkContract
import org.nadios.link.model.LinkJson
import org.nadios.link.model.LinkUiState
import org.nadios.link.model.RootStatus
import org.nadios.link.model.TransferDirection
import org.nadios.link.model.TransferState

class LinkModelsTest {

    @Test
    fun snapshotJsonParsesPeersQrAndClipboard() {
        val sampleJson = """
            {
              "enabled": true,
              "sync_paused": false,
              "allow_root_shell": true,
              "device_id": "abc123def456",
              "device_name": "OnePlus Open Ultra",
              "fingerprint": "AA:BB:CC:DD",
              "platform": "android",
              "tier": "color_os",
              "capabilities": ["clipboard", "files", "root_shell", "oshare"],
              "tls_port": 45887,
              "discovery_port": 45886,
              "lan_ips": ["192.168.1.50"],
              "qr_uri": "nadi-link://pair?v=2&id=abc123def456&name=OnePlus&platform=android&tier=color_os&ip=192.168.1.50&port=45887&pk=AAAA",
              "qr_size": 2,
              "qr_modules": [1, 0, 0, 1],
              "discovered_peers": [],
              "paired_peers": [
                {
                  "device_id": "pc001122",
                  "device_name": "Nadi Workstation",
                  "platform": "nadi",
                  "tier": "desktop",
                  "capabilities": ["clipboard", "files"],
                  "fingerprint": "11:22:33",
                  "connected": true,
                  "ip": "192.168.1.133",
                  "tls_port": 45887,
                  "rtt_ms": 4,
                  "last_seen_ms": 1796990000000,
                  "clipboard_enabled": true,
                  "allow_root_shell": false
                }
              ],
              "pending_pairs": [],
              "pending_remote_clipboard": {
                "message_id": "m1",
                "peer_id": "pc001122",
                "peer_name": "Nadi Workstation",
                "kind": "text",
                "mime": "text/plain;charset=utf-8",
                "text": "hello nadi",
                "image_path": null,
                "size": 14,
                "timestamp_ms": 1796990000000
              },
              "transfers": [
                {
                  "id": "t1",
                  "peer_id": "pc001122",
                  "peer_name": "Nadi Workstation",
                  "direction": "send",
                  "summary": "photo.jpg",
                  "file_count": 1,
                  "bytes_transferred": 500,
                  "total_bytes": 1000,
                  "state": "transferring",
                  "error_message": null,
                  "dest_path": null,
                  "updated_at_ms": 1796990000000
                }
              ]
            }
        """.trimIndent()

        val snap = LinkJson.parseSnapshot(sampleJson)
        assertNotNull(snap)
        snap!!
        assertEquals(DeviceTier.COLOR_OS, snap.tier)
        assertEquals("OnePlus Open Ultra", snap.deviceName)
        assertEquals(1, snap.pairedPeers.size)
        assertTrue(snap.pairedPeers.first().connected)
        assertEquals(4L, snap.pairedPeers.first().rttMs)
        assertEquals("hello nadi", snap.pendingRemoteClipboard?.text)
        assertEquals(TransferDirection.SEND, snap.transfers.first().direction)
        assertEquals(TransferState.TRANSFERRING, snap.transfers.first().state)
        assertEquals(0.5f, snap.transfers.first().progressFraction, 0.001f)
    }

    @Test
    fun tierComputationFollowsThreeTierRules() {
        val tier0 = LinkUiState()
        assertEquals(DeviceTier.STANDARD, tier0.effectiveTier)
        assertFalse(tier0.effectiveCapabilities.contains(LinkContract.CAP_ROOT_SHELL))
        assertFalse(tier0.effectiveCapabilities.contains(LinkContract.CAP_OSHARE))

        val tier1 = LinkUiState(rootStatus = RootStatus(available = true, detail = "27001:MAGISK"))
        assertEquals(DeviceTier.ROOT, tier1.effectiveTier)
        assertFalse(tier1.effectiveCapabilities.contains(LinkContract.CAP_ROOT_SHELL))

        val tier2 = LinkUiState(
            rootStatus = RootStatus(available = true),
            colorOsStatus = ColorOsStatus(
                isColorOs = true,
                hasOShareApp = true,
                oshareHookEnabled = true,
                fluidCloudSupported = true,
            ),
        )
        assertEquals(DeviceTier.COLOR_OS, tier2.effectiveTier)
        assertTrue(tier2.effectiveCapabilities.contains(LinkContract.CAP_OSHARE))
        assertTrue(tier2.effectiveCapabilities.contains(LinkContract.CAP_FLUID_CLOUD))
    }

    @Test
    fun oshareMacAndSafeImagePathsValidateCleanly() {
        val mac = LinkContract.oshareVirtualMac("a1b2c3d4e5f6")
        assertEquals("nadi_lan:a1b2c3d4e5f6", mac)
        assertEquals("a1b2c3d4e5f6", LinkContract.parseDeviceIdFromOshareMac(mac))
        assertNull(LinkContract.parseDeviceIdFromOshareMac("00:11:22:33:44:55"))

        assertEquals("clip_1.png", ClipboardImageProvider.parseValidImageFileName("/image/clip_1.png"))
        assertNull(ClipboardImageProvider.parseValidImageFileName("/image/../etc/passwd"))
        assertNull(ClipboardImageProvider.parseValidImageFileName("/image/sub/clip.png"))
        assertTrue(LinkJson.isValidPairQrUri("nadi-link://pair?v=2&id=abc&ip=192.168.1.2&port=45887&pk=XYZ"))
        assertFalse(LinkJson.isValidPairQrUri("https://example.com"))
    }
}
