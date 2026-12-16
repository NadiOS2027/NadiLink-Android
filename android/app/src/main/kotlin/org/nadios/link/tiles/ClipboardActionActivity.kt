package org.nadios.link.tiles

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.nadios.link.core.LinkForegroundService
import org.nadios.link.core.LinkRepository
import org.nadios.link.model.LinkContract

/**
 * Translucent 1px trampoline Activity giving user-triggered Quick Settings Tiles
 * compliant window focus to read/write Android 10+ system clipboard without any background spyware.
 */
class ClipboardActionActivity : Activity() {
    private val handled = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nadi-clip-trampoline").apply { isDaemon = true }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkForegroundService.ensureStarted(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !handled.compareAndSet(false, true)) return

        val action = intent?.action ?: ACTION_PUSH
        val peerId = intent?.getStringExtra(EXTRA_PEER_ID).orEmpty()
        val repo = LinkRepository.getInstance(this)

        if (action == ACTION_PULL) {
            worker.execute {
                repo.startEngineSync()
                val (ok, err) = repo.pullClipboardIntoAndroidSync(peerId)
                runOnUiThread {
                    val msg = if (ok) "Pulled clipboard from Nadi OS" else (err ?: "Pull failed")
                    Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
            return
        }

        val payload = readClipboardPayload()
        if (payload == null) {
            Toast.makeText(applicationContext, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        worker.execute {
            repo.startEngineSync()
            val (ok, err) = when (payload) {
                is ClipboardPayload.Text -> repo.pushClipboardTextSync(peerId, payload.text)
                is ClipboardPayload.Image -> repo.pushClipboardImageSync(peerId, payload.bytes)
            }
            runOnUiThread {
                val msg = if (ok) "Sent clipboard to Nadi OS" else (err ?: "Send failed")
                Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    private sealed interface ClipboardPayload {
        data class Text(val text: String) : ClipboardPayload
        data class Image(val bytes: ByteArray) : ClipboardPayload
    }

    private fun readClipboardPayload(): ClipboardPayload? {
        val cm = getSystemService(ClipboardManager::class.java) ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val item = clip.getItemAt(0)

        val uri: Uri? = item.uri
        if (uri != null) {
            val mime = contentResolver.getType(uri)
            if (mime != null && ClipDescription.compareMimeTypes(mime, "image/*")) {
                val bytes = readCappedBytes(uri, LinkContract.MAX_CLIP_IMAGE_BYTES)
                if (bytes != null && bytes.isNotEmpty()) {
                    return ClipboardPayload.Image(bytes)
                }
            }
        }

        val text = item.coerceToText(this)?.toString()
        if (!text.isNullOrEmpty()) {
            return ClipboardPayload.Text(text)
        }
        return null
    }

    private fun readCappedBytes(uri: Uri, maxBytes: Int): ByteArray? {
        return try {
            contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_PUSH = "org.nadios.link.ACTION_CLIP_PUSH"
        const val ACTION_PULL = "org.nadios.link.ACTION_CLIP_PULL"
        const val EXTRA_PEER_ID = "peer_id"

        fun createIntent(context: Context, action: String, peerId: String = ""): Intent {
            return Intent(context, ClipboardActionActivity::class.java).apply {
                this.action = action
                putExtra(EXTRA_PEER_ID, peerId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }
    }
}
