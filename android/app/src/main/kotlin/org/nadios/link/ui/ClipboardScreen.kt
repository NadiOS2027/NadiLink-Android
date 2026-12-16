package org.nadios.link.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AddToHomeScreen
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.nadios.link.R
import org.nadios.link.model.LinkUiState
import org.nadios.link.tiles.ClipboardActionActivity
import org.nadios.link.tiles.PullClipboardTileService
import org.nadios.link.tiles.PushClipboardTileService

@Composable
fun ClipboardScreen(
    state: LinkUiState,
    onApplyPendingNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val snap = state.snapshot
    val pending = snap.pendingRemoteClipboard
    val onlineCount = snap.pairedPeers.count { it.connected && it.clipboardEnabled }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Manual Bidirectional Clipboard Sync",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "On Universal Non-Root Android, clipboard updates are never read or overwritten silently in the background. Use the Quick Settings tiles or buttons below whenever you want to send or pull.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(14.dp))
                    AdaptiveTwoButtons(
                        breakpointDp = 310.dp,
                        first = { btnModifier ->
                            Button(
                                enabled = onlineCount > 0,
                                onClick = {
                                    context.startActivity(
                                        ClipboardActionActivity.createIntent(context, ClipboardActionActivity.ACTION_PUSH),
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                modifier = btnModifier,
                            ) {
                                Icon(Icons.Rounded.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Send Clipboard", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        },
                        second = { btnModifier ->
                            FilledTonalButton(
                                enabled = onlineCount > 0 || pending != null,
                                onClick = {
                                    context.startActivity(
                                        ClipboardActionActivity.createIntent(context, ClipboardActionActivity.ACTION_PULL),
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                modifier = btnModifier,
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Pull from PC", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                            }
                        },
                    )
                }
            }
        }

        if (pending != null) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Buffered from ${pending.peerName} (${pending.kind})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = pending.text ?: "Image (${pending.size / 1024} KiB, ${pending.mime})",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = onApplyPendingNow) {
                            Text("Copy into Android Clipboard", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Quick Settings Tiles",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (Build.VERSION.SDK_INT >= 33) {
                            "Pin both 'Send Clipboard' and 'Pull Clipboard' tiles directly to your Quick Settings panel."
                        } else {
                            "Open Android Quick Settings edit mode to drag 'Send Clipboard' and 'Pull Clipboard' into your tiles."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (Build.VERSION.SDK_INT >= 33) {
                        Spacer(Modifier.height(12.dp))
                        AdaptiveTwoButtons(
                            breakpointDp = 300.dp,
                            first = { btnModifier ->
                                OutlinedButton(
                                    onClick = {
                                        val sbm = context.getSystemService(StatusBarManager::class.java)
                                        sbm?.requestAddTileService(
                                            ComponentName(context, PushClipboardTileService::class.java),
                                            context.getString(R.string.tile_push_clipboard),
                                            Icon.createWithResource(context, R.drawable.ic_tile_push_clip),
                                            context.mainExecutor,
                                        ) {}
                                    },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                    modifier = btnModifier,
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.AddToHomeScreen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Add Send Tile", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            },
                            second = { btnModifier ->
                                OutlinedButton(
                                    onClick = {
                                        val sbm = context.getSystemService(StatusBarManager::class.java)
                                        sbm?.requestAddTileService(
                                            ComponentName(context, PullClipboardTileService::class.java),
                                            context.getString(R.string.tile_pull_clipboard),
                                            Icon.createWithResource(context, R.drawable.ic_tile_pull_clip),
                                            context.mainExecutor,
                                        ) {}
                                    },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                    modifier = btnModifier,
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.AddToHomeScreen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Add Pull Tile", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AdaptiveTwoButtons(
    breakpointDp: Dp,
    first: @Composable (Modifier) -> Unit,
    second: @Composable (Modifier) -> Unit,
) {
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        if (maxWidth < breakpointDp * fontScale) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                first(Modifier.fillMaxWidth())
                second(Modifier.fillMaxWidth())
            }
        } else {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        }
    }
}
