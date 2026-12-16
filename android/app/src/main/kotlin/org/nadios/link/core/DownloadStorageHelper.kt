package org.nadios.link.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.util.Locale

/**
 * Moves files received in app-private `staging_dir` into shared `Downloads/Nadi Link`
 * using scoped-storage `MediaStore.Downloads`.
 */
object DownloadStorageHelper {
    private const val RELATIVE_SUBDIR = "Nadi Link"

    fun moveStagedFileToDownloads(context: Context, tempPath: String, displayName: String): Uri? {
        val source = File(tempPath)
        if (!source.exists() || !source.isFile) return null

        val cleanName = displayName.trim().ifEmpty { source.name.ifEmpty { "received_file" } }
        val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, cleanName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/$RELATIVE_SUBDIR",
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return null

        return try {
            resolver.openOutputStream(destUri)?.use { out ->
                FileInputStream(source).use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
                out.flush()
            } ?: error("Failed opening MediaStore output stream")

            val publish = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(destUri, publish, null, null)
            source.delete()
            destUri
        } catch (_: Throwable) {
            resolver.delete(destUri, null, null)
            null
        }
    }
}
