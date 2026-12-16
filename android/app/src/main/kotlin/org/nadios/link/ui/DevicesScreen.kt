package org.nadios.link.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AddLink
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.nadios.link.model.DeviceTier
import org.nadios.link.model.DiscoveredPeer
import org.nadios.link.model.LinkContract
import org.nadios.link.model.LinkUiState
import org.nadios.link.model.PairedPeerStatus
import org.nadios.link.model.PendingPairView

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DevicesScreen(
    state: LinkUiState,
    onRescan: () -> Unit,
    onScanQr: () -> Unit,
    onPairDiscovered: (String) -> Unit,
    onPairDirect: (String, Int) -> Unit,
    onApprovePair: (String) -> Unit,
    onRejectPair: (String) -> Unit,
    onSendFilesToPeer: (String) -> Unit,
    onSetPeerClipboard: (String, Boolean) -> Unit,
    onUnpair: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val snap = state.snapshot
    var showDirectDialog by remember { mutableStateOf(false) }
    var showMyQrDialog by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = snap.deviceName.ifBlank { "Android Device" },
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if (snap.lanIps.isNotEmpty()) {
                                "LAN: ${snap.lanIps.joinToString(", ")}:${snap.tlsPort}"
                            } else {
                                "Port ${snap.tlsPort} · ${if (state.engineStarted) "Active" else "Starting..."}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                        )
                        AssistChip(
                            onClick = {},
                            label = {
                                Text(
                                    text = tierDisplayName(state.effectiveTier),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            },
                        )
                    }

                    Spacer(Modifier.height(12.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Button(
                            onClick = onScanQr,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Scan QR", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        FilledTonalButton(
                            onClick = { showDirectDialog = true },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.AddLink, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("IP Pair", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { showMyQrDialog = true },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Icon(Icons.Rounded.QrCode2, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("My QR", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }

        if (snap.pendingPairs.isNotEmpty()) {
            item {
                Text(
                    text = "Pairing Requests",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            items(snap.pendingPairs, key = { it.sessionId }) { pair ->
                PendingPairCard(
                    pair = pair,
                    onApprove = { onApprovePair(pair.sessionId) },
                    onReject = { onRejectPair(pair.sessionId) },
                )
            }
        }

        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
            ) {
                Text(
                    text = "Paired Nadi OS PCs (${snap.pairedPeers.size})",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onRescan) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Rescan")
                }
            }
        }

        if (snap.pairedPeers.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "No paired devices yet. Scan the QR code shown in Nadi OS Settings -> Link to Nadi OS.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(snap.pairedPeers, key = { it.deviceId }) { peer ->
                PairedPeerCard(
                    peer = peer,
                    onSendFiles = { onSendFilesToPeer(peer.deviceId) },
                    onToggleClipboard = { enabled -> onSetPeerClipboard(peer.deviceId, enabled) },
                    onUnpair = { onUnpair(peer.deviceId) },
                )
            }
        }

        item {
            Text(
                text = "Nearby Discovered (${snap.discoveredPeers.size})",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 6.dp),
            )
        }

        if (snap.discoveredPeers.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Listening on LAN UDP ${LinkContract.DEFAULT_DISCOVERY_PORT}. Tap Scan QR or IP Pair if multicast is filtered.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(snap.discoveredPeers, key = { it.deviceId }) { peer ->
                DiscoveredPeerCard(
                    peer = peer,
                    onPair = { onPairDiscovered(peer.deviceId) },
                )
            }
        }
    }

    if (showDirectDialog) {
        var ipText by remember { mutableStateOf("") }
        var portText by remember { mutableStateOf(LinkContract.DEFAULT_TLS_PORT.toString()) }
        AlertDialog(
            onDismissRequest = { showDirectDialog = false },
            title = { Text("Direct IP Pairing") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = ipText,
                        onValueChange = { ipText = it },
                        label = { Text("Nadi PC IP (e.g. 192.168.1.42)") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it },
                        label = { Text("TLS Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = ipText.isNotBlank(),
                    onClick = {
                        val port = portText.toIntOrNull() ?: LinkContract.DEFAULT_TLS_PORT
                        onPairDirect(ipText.trim(), port)
                        showDirectDialog = false
                    },
                ) {
                    Text("Pair")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDirectDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showMyQrDialog) {
        AlertDialog(
            onDismissRequest = { showMyQrDialog = false },
            title = { Text("Device Pairing QR") },
            text = {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (snap.qrSize > 0 && snap.qrModules.size >= snap.qrSize * snap.qrSize) {
                        Box(
                            modifier = Modifier
                                .size(220.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color.White)
                                .padding(12.dp),
                        ) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val n = snap.qrSize
                                val cell = minOf(size.width, size.height) / n.toFloat()
                                val ox = (size.width - cell * n) / 2f
                                val oy = (size.height - cell * n) / 2f
                                for (r in 0 until n) {
                                    for (c in 0 until n) {
                                        if (snap.qrModules[r * n + c] > 0) {
                                            drawRect(
                                                color = Color(0xFF111111),
                                                topLeft = Offset(ox + c * cell, oy + r * cell),
                                                size = Size(cell, cell),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        Text("QR unavailable while engine is offline.")
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = snap.fingerprint.take(24),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showMyQrDialog = false }) {
                    Text("Close")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PendingPairCard(
    pair: PendingPairView,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.VerifiedUser, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = pair.peerName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${pair.peerIp}:${pair.peerTlsPort}",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.primary)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = pair.sasCode,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontWeight = FontWeight.Bold,
                        softWrap = false,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(onClick = onReject) {
                    Text("Reject", maxLines = 1, softWrap = false)
                }
                Button(onClick = onApprove) {
                    Text("Approve", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun PairedPeerCard(
    peer: PairedPeerStatus,
    onSendFiles: () -> Unit,
    onToggleClipboard: (Boolean) -> Unit,
    onUnpair: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (peer.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                )
                Spacer(Modifier.width(10.dp))
                Icon(Icons.Rounded.Computer, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = peer.deviceName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val latency = peer.rttMs?.let { " · ${it}ms" }.orEmpty()
                    Text(
                        text = if (peer.connected) "Online$latency · ${peer.ip.orEmpty()}" else "Offline",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (peer.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                IconButton(onClick = onUnpair) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Unpair")
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Allow clipboard sync with this PC",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = peer.clipboardEnabled,
                    onCheckedChange = onToggleClipboard,
                )
            }

            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(
                    enabled = peer.connected,
                    onClick = onSendFiles,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Send Files", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun DiscoveredPeerCard(
    peer: DiscoveredPeer,
    onPair: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
        ) {
            Icon(Icons.Rounded.Computer, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = peer.deviceName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${tierDisplayName(peer.tier)} · ${peer.ip}:${peer.tlsPort}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(8.dp))
            FilledTonalButton(onClick = onPair) {
                Text("Pair", maxLines = 1, softWrap = false)
            }
        }
    }
}

private fun tierDisplayName(tier: DeviceTier): String = when (tier) {
    DeviceTier.DESKTOP -> "Nadi Desktop"
    DeviceTier.STANDARD -> "Standard Android"
    DeviceTier.ROOT -> "Rooted Android"
    DeviceTier.COLOR_OS -> "ColorOS Resilience"
}
