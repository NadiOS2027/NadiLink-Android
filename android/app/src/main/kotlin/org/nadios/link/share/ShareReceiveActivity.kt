package org.nadios.link.share

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors
import org.nadios.link.R
import org.nadios.link.core.LinkForegroundService
import org.nadios.link.core.LinkRepository
import org.nadios.link.model.PairedPeerStatus
import org.nadios.link.ui.theme.NadiTheme

/**
 * Standard Tier 0 Android Share Sheet handler (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`).
 */
class ShareReceiveActivity : ComponentActivity() {
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nadi-share-stage").apply { isDaemon = true }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkForegroundService.ensureStarted(this)
        val repo = LinkRepository.getInstance(this)
        repo.refreshSnapshotAsync()

        val stagedState = mutableStateOf<List<String>?>(null)
        val stageError = mutableStateOf<String?>(null)

        worker.execute {
            runCatching { stageIncomingIntent(intent) }
                .onSuccess { files -> stagedState.value = files }
                .onFailure { err -> stageError.value = err.message ?: "Failed reading shared content" }
        }

        setContent {
            NadiTheme {
                val uiState by repo.uiState.collectAsStateWithLifecycle()
                val staged = stagedState.value
                val err = stageError.value

                SharePickerDialog(
                    fileCount = staged?.size ?: 0,
                    staging = staged == null && err == null,
                    error = err,
                    peers = uiState.snapshot.pairedPeers,
                    onSelectPeer = { peer ->
                        if (staged != null && staged.isNotEmpty()) {
                            repo.sendFilesAsync(peer.deviceId, staged)
                            finish()
                        }
                    },
                    onDismiss = { finish() },
                )
            }
        }
    }

    private fun stageIncomingIntent(incoming: Intent?): List<String> {
        incoming ?: return emptyList()
        val dir = File(cacheDir, "share_staging").apply { mkdirs() }
        val uris = buildList<Uri> {
            when (incoming.action) {
                Intent.ACTION_SEND -> {
                    @Suppress("DEPRECATION")
                    val u: Uri? = if (Build.VERSION.SDK_INT >= 33) {
                        incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        incoming.getParcelableExtra(Intent.EXTRA_STREAM)
                    }
                    if (u != null) add(u)
                }
                Intent.ACTION_SEND_MULTIPLE -> {
                    @Suppress("DEPRECATION")
                    val list: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33) {
                        incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                    }
                    if (list != null) addAll(list)
                }
            }
        }

        if (uris.isNotEmpty()) {
            return uris.mapNotNull { uri -> copyUriToStaging(dir, uri) }
        }

        val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT)
        if (!sharedText.isNullOrEmpty()) {
            val file = File(dir, "shared_text_${System.currentTimeMillis()}.txt")
            file.writeText(sharedText, StandardCharsets.UTF_8)
            return listOf(file.absolutePath)
        }
        return emptyList()
    }

    private fun copyUriToStaging(dir: File, uri: Uri): String? {
        val rawName = queryDisplayName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "shared_${System.currentTimeMillis()}"
        val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "shared_file" }
        val dest = File(dir, "${UUID.randomUUID().toString().take(8)}_$safeName")
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { out ->
                input.copyTo(out, bufferSize = 64 * 1024)
            }
            return dest.absolutePath
        }
        return null
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
        }.getOrNull()
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun SharePickerDialog(
    fileCount: Int,
    staging: Boolean,
    error: String?,
    peers: List<PairedPeerStatus>,
    onSelectPeer: (PairedPeerStatus) -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(20.dp),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                text = stringResource(R.string.share_target_label),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = when {
                    error != null -> error
                    staging -> "Preparing files..."
                    else -> "$fileCount item(s) ready to send"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            if (staging) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator()
                }
            } else if (peers.isEmpty()) {
                Text(
                    text = "No paired devices found. Open Link to Nadi OS to pair a PC first.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (peer in peers) {
                        var sending by remember { mutableStateOf(false) }
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = peer.connected && !sending && fileCount > 0) {
                                    sending = true
                                    onSelectPeer(peer)
                                },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Computer,
                                    contentDescription = null,
                                    tint = if (peer.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = peer.deviceName,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (peer.connected) "Online · ${peer.ip.orEmpty()}" else "Offline",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (peer.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                    )
                                }
                                FilledTonalButton(
                                    enabled = peer.connected && !sending && fileCount > 0,
                                    onClick = {
                                        sending = true
                                        onSelectPeer(peer)
                                    },
                                ) {
                                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Send")
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    }
}
