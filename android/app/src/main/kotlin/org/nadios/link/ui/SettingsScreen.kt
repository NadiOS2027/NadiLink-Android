package org.nadios.link.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.nadios.link.BuildConfig
import org.nadios.link.model.LinkUiState

@Composable
fun SettingsScreen(
    state: LinkUiState,
    onSetEnabled: (Boolean) -> Unit,
    onSetSyncPaused: (Boolean) -> Unit,
    onSetDeviceName: (String) -> Unit,
    onSetAllowRootShell: (Boolean) -> Unit,
    onSetOShareWanted: (Boolean) -> Unit,
    onSetFluidCloudWanted: (Boolean) -> Unit,
    onRefreshEnv: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isSystemPrivApp = remember(ctx) {
        (ctx.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
    }
    var ignoringBattery by remember {
        mutableStateOf(
            ctx.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(ctx.packageName) == true,
        )
    }
    DisposableEffect(lifecycleOwner, ctx) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringBattery = ctx.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(ctx.packageName) == true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val snap = state.snapshot
    var nameInput by remember(snap.deviceName) { mutableStateOf(snap.deviceName) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "General Identity & Service",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it },
                            label = { Text("Device name") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(
                            enabled = nameInput.isNotBlank() && nameInput.trim() != snap.deviceName,
                            onClick = { onSetDeviceName(nameInput.trim()) },
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Text("Save", maxLines = 1, softWrap = false)
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    ToggleLine(
                        title = "Enable Link service",
                        subtitle = "Broadcast LAN beacons & accept paired transfers",
                        checked = snap.enabled,
                        onCheckedChange = onSetEnabled,
                    )
                    ToggleLine(
                        title = "Pause remote clipboard buffering",
                        subtitle = "Ignore incoming clipboard updates from PCs",
                        checked = snap.syncPaused,
                        onCheckedChange = onSetSyncPaused,
                    )
                }
            }
        }

        // Tier 0 Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Tier 0 · Universal Android Core",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "In-process Rust mTLS engine (${BuildConfig.VERSION_DISPLAY}). Bidirectional Quick Settings tiles, Share Sheet, and Camera2 QR pairing active on all Android 12+ devices without Root.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Install role: ${if (isSystemPrivApp) "System priv-app" else "User app"} · Background battery: ${if (ignoringBattery) "Unrestricted" else "Battery optimized"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isSystemPrivApp && ignoringBattery) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (!ignoringBattery) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${ctx.packageName}"),
                                        ),
                                    )
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text("Allow unrestricted background", maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // Tier 1 Card (Generic Root)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Tier 1 · Root Extensions",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (state.rootStatus.available) "Root detected" else "Not rooted",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            softWrap = false,
                            color = if (state.rootStatus.available) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outline
                            },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = state.rootStatus.detail.ifBlank { "No su binary detected" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    ToggleLine(
                        title = "Allow paired PCs to run Root Shell",
                        subtitle = "Exposes /v2/root/exec over mTLS with audit notifications",
                        checked = snap.allowRootShell,
                        enabled = state.rootStatus.available,
                        onCheckedChange = onSetAllowRootShell,
                    )
                    if (state.auditLog.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Recent Root Commands (${state.auditLog.size}):",
                            style = MaterialTheme.typography.labelMedium,
                        )
                        for (entry in state.auditLog.take(5)) {
                            Text(
                                text = "• ${entry.command} -> exit ${entry.exitCode} (${entry.durationMs}ms)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        // Tier 2 Card (ColorOS Resilience)
        item {
            val c = state.colorOsStatus
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Tier 2 · ColorOS Resilience",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        FilledTonalButton(
                            onClick = onRefreshEnv,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text("Re-probe", maxLines = 1, softWrap = false)
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = buildString {
                            append("ROM: ")
                            append(if (c.isColorOs) c.romVersion.ifEmpty { "ColorOS / OPlus" } else "Generic Android")
                            append(" · OShare app: ")
                            append(if (c.hasOShareApp) "Installed" else "No")
                            append(" · Xposed OShare hook: ")
                            append(if (c.oshareHookEnabled) "Active" else "Inactive")
                            append(" · Fluid Cloud: ")
                            append(if (c.fluidCloudSupported) "Supported" else "Standard fallback")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    ToggleLine(
                        title = "Enable OShare LAN device injection",
                        subtitle = "Show paired Nadi PCs inside OPPO Share (LSPosed scope: com.coloros.oshare)",
                        checked = state.oshareHookWanted,
                        enabled = c.isColorOs && c.hasOShareApp,
                        onCheckedChange = onSetOShareWanted,
                    )
                    ToggleLine(
                        title = "Fluid Cloud / Live Updates capsules",
                        subtitle = "Show live progress capsules on ColorOS 16+ / Android 16+",
                        checked = state.fluidCloudWanted,
                        enabled = true,
                        onCheckedChange = onSetFluidCloudWanted,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToggleLine(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}
