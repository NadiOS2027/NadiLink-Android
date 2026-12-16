package org.nadios.link.tier.coloros

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import org.nadios.link.core.LinkForegroundService
import org.nadios.link.core.LinkRepository
import org.nadios.link.model.LinkContract

/**
 * Secured ContentProvider (`org.nadios.link.osharebridge`) allowing the ColorOS OShare hook
 * in `com.coloros.oshare` to query online paired Nadi PCs and stream shared files via Binder
 * `ParcelFileDescriptor`s straight into the in-process Rust-JNI engine.
 */
class OShareBridgeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceAllowedCaller()
        val ctx = context ?: return Bundle().apply { putBoolean("ok", false) }
        val repo = LinkRepository.getInstance(ctx)

        return when (method) {
            METHOD_GET_SNAPSHOT -> {
                runCatching { LinkForegroundService.ensureStarted(ctx) }
                if (!repo.uiState.value.engineStarted) {
                    repo.startEngineSync()
                } else {
                    repo.refreshSnapshotSync()
                }
                Bundle().apply {
                    putBoolean("ok", true)
                    putString("snapshot_json", repo.currentSnapshotJsonFast())
                }
            }
            METHOD_SEND_FILES -> {
                val peerId = extras?.getString("peer_id").orEmpty()
                val names = extras?.getStringArrayList("names")?.toList().orEmpty()
                @Suppress("DEPRECATION")
                val pfds: List<ParcelFileDescriptor> = if (Build.VERSION.SDK_INT >= 33) {
                    extras?.getParcelableArrayList("pfds", ParcelFileDescriptor::class.java).orEmpty()
                } else {
                    extras?.getParcelableArrayList<ParcelFileDescriptor>("pfds").orEmpty()
                }
                val directPaths = extras?.getStringArrayList("paths")?.toList().orEmpty()

                val stagedPaths = if (pfds.isNotEmpty()) {
                    val stageDir = File(ctx.cacheDir, "oshare_staging").apply { mkdirs() }
                    pfds.mapIndexedNotNull { idx, pfd ->
                        val rawName = names.getOrNull(idx) ?: "shared_${System.currentTimeMillis()}_$idx"
                        val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file_$idx" }
                        val dest = File(stageDir, "${UUID.randomUUID().toString().take(8)}_$safeName")
                        runCatching {
                            pfd.use { fd ->
                                ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                                    FileOutputStream(dest).use { out ->
                                        input.copyTo(out, bufferSize = 64 * 1024)
                                    }
                                }
                            }
                            dest.absolutePath
                        }.getOrNull()
                    }
                } else {
                    directPaths
                }

                if (peerId.isBlank() || stagedPaths.isEmpty()) {
                    Bundle().apply {
                        putBoolean("ok", false)
                        putString("error", "Missing peer_id or readable files")
                    }
                } else {
                    val (ok, err) = repo.sendFilesSync(peerId, stagedPaths)
                    stagedPaths.forEach { File(it).delete() }
                    Bundle().apply {
                        putBoolean("ok", ok)
                        if (err != null) putString("error", err)
                    }
                }
            }
            METHOD_CANCEL_TRANSFER -> {
                val batchId = extras?.getString("batch_id").orEmpty()
                if (batchId.isNotBlank()) {
                    repo.cancelTransfer(batchId)
                }
                Bundle().apply { putBoolean("ok", true) }
            }
            else -> Bundle().apply {
                putBoolean("ok", false)
                putString("error", "Unknown OShare bridge method: $method")
            }
        }
    }

    private fun enforceAllowedCaller() {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid() || uid == 0 || uid == Process.SYSTEM_UID) return
        val pkg = callingPackage ?: context?.packageManager?.getPackagesForUid(uid)?.firstOrNull()
        if (pkg == LinkContract.APP_PACKAGE || pkg == LinkContract.OSHARE_PACKAGE) return
        throw SecurityException("Unauthorized OShareBridge caller: pkg=$pkg uid=$uid")
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "org.nadios.link.osharebridge"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY")
        const val METHOD_GET_SNAPSHOT = "get_snapshot"
        const val METHOD_SEND_FILES = "send_files"
        const val METHOD_CANCEL_TRANSFER = "cancel_transfer"
    }
}
