package org.nadios.link.ui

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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.nadios.link.model.LinkUiState
import org.nadios.link.model.TransferDirection
import org.nadios.link.model.TransferRecord
import org.nadios.link.model.TransferState

@Composable
fun TransfersScreen(
    state: LinkUiState,
    onCancelTransfer: (String) -> Unit,
    onClearHistory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val transfers = state.snapshot.transfers

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier.fillMaxSize(),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "File Transfers (${transfers.size})",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (transfers.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onClearHistory) {
                        Text("Clear History", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        if (transfers.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "No file transfers yet. Received files save to Downloads/Nadi Link.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(transfers, key = { it.id }) { rec ->
                TransferCard(rec = rec, onCancel = { onCancelTransfer(rec.id) })
            }
        }
    }
}

@Composable
private fun TransferCard(
    rec: TransferRecord,
    onCancel: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (rec.direction == TransferDirection.SEND) {
                        Icons.Rounded.Upload
                    } else {
                        Icons.Rounded.Download
                    },
                    contentDescription = null,
                    tint = if (rec.state == TransferState.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = rec.summary,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val dirLabel = if (rec.direction == TransferDirection.SEND) "To" else "From"
                    Text(
                        text = "$dirLabel ${rec.peerName} · ${rec.state.name} · ${formatSize(rec.bytesTransferred)} / ${formatSize(rec.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (rec.state == TransferState.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (rec.state == TransferState.TRANSFERRING) {
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onCancel) { Text("Cancel", maxLines = 1, softWrap = false) }
                }
            }

            if (rec.state == TransferState.TRANSFERRING) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { rec.progressFraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    if (bytes < 1024L * 1024L) return "${"%.1f".format(bytes / 1024.0)} KB"
    if (bytes < 1024L * 1024L * 1024L) return "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
    return "${"%.2f".format(bytes / (1024.0 * 1024.0 * 1024.0))} GB"
}
