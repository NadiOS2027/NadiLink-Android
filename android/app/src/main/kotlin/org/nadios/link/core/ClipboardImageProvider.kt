package org.nadios.link.core

import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale
import java.util.UUID

/**
 * Local ContentProvider serving pulled remote clipboard images to Android's system clipboard
 * via `content://org.nadios.link.clipprovider/image/<name>`.
 */
class ClipboardImageProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceAllowedWriter()
        if (method != METHOD_PREPARE) {
            return Bundle()
        }
        val ctx = context ?: return Bundle()
        val mime = normalizeMime(extras?.getString(KEY_MIME))
        val ext = extensionForMime(mime)
        val dir = cacheRootDir(ctx)
        dir.mkdirs()
        pruneOldImages(dir, MAX_CACHED_IMAGES - 1)
        val fileName = "clip_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.$ext"
        val file = File(dir, fileName)
        if (!file.exists()) {
            file.createNewFile()
        }
        val contentUri = Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath(PATH_SEGMENT_IMAGE)
            .appendPath(fileName)
            .build()
        return Bundle().apply {
            putString("filePath", file.absolutePath)
            putString("contentUri", contentUri.toString())
            putString("mimeType", mime)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val file = resolveImageFile(uri) ?: return null
        if (!file.exists()) return null
        val mime = getType(uri) ?: "image/png"
        val cols = projection ?: arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            COL_MIME_TYPE,
            COL_WIDTH,
            COL_HEIGHT,
            COL_DATA,
        )
        val (w, h) = readImageBounds(file)
        val cursor = MatrixCursor(cols, 1)
        val row = cursor.newRow()
        for (col in cols) {
            when (col) {
                OpenableColumns.DISPLAY_NAME -> row.add(file.name)
                OpenableColumns.SIZE -> row.add(file.length())
                COL_MIME_TYPE -> row.add(mime)
                COL_WIDTH -> row.add(w)
                COL_HEIGHT -> row.add(h)
                COL_DATA -> row.add(file.absolutePath)
                else -> row.add(null)
            }
        }
        return cursor
    }

    override fun getType(uri: Uri): String? {
        val fileName = parseValidImageFileName(uri.path) ?: return null
        return mimeForFileName(fileName)
    }

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? {
        val mime = getType(uri) ?: return null
        return if (ClipDescription.compareMimeTypes(mime, mimeTypeFilter)) {
            arrayOf(mime)
        } else {
            null
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = resolveImageFile(uri)
            ?: throw FileNotFoundException("Invalid clipboard image URI: $uri")
        val normalized = mode.lowercase(Locale.ROOT)
        if (normalized.contains("w")) {
            enforceAllowedWriter()
            file.parentFile?.mkdirs()
            return ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or
                    ParcelFileDescriptor.MODE_READ_WRITE,
            )
        }
        if (!file.exists()) {
            throw FileNotFoundException("Clipboard image not found: $uri")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
        val pfd = openFile(uri, mode)
        if (mode.lowercase(Locale.ROOT).contains("w")) {
            return AssetFileDescriptor(pfd, 0L, AssetFileDescriptor.UNKNOWN_LENGTH)
        }
        val file = resolveImageFile(uri)
            ?: throw FileNotFoundException("Invalid clipboard image URI: $uri")
        return AssetFileDescriptor(pfd, 0L, file.length())
    }

    override fun openTypedAssetFile(
        uri: Uri,
        mimeTypeFilter: String,
        opts: Bundle?,
    ): AssetFileDescriptor {
        val mime = getType(uri) ?: throw FileNotFoundException("Unknown image URI: $uri")
        if (!ClipDescription.compareMimeTypes(mime, mimeTypeFilter)) {
            throw FileNotFoundException("MIME filter $mimeTypeFilter does not match $mime")
        }
        return openAssetFile(uri, "r")
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private fun resolveImageFile(uri: Uri): File? {
        val ctx = context ?: return null
        val fileName = parseValidImageFileName(uri.path) ?: return null
        return File(cacheRootDir(ctx), fileName)
    }

    private fun enforceAllowedWriter() {
        val uid = Binder.getCallingUid()
        if (uid != Process.myUid() && uid != Process.ROOT_UID && uid != Process.SYSTEM_UID) {
            throw SecurityException("Unauthorized clipboard image writer uid=$uid")
        }
    }

    private fun cacheRootDir(ctx: Context): File {
        val storageCtx = ctx.createDeviceProtectedStorageContext() ?: ctx
        return File(storageCtx.cacheDir, CACHE_SUBDIR)
    }

    private fun pruneOldImages(dir: File, keepCount: Int) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size <= keepCount) return
        files.drop(keepCount).forEach { it.delete() }
    }

    private fun readImageBounds(file: File): Pair<Int, Int> {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
        } catch (_: Throwable) {
            0 to 0
        }
    }

    companion object {
        const val AUTHORITY = "org.nadios.link.clipprovider"
        const val METHOD_PREPARE = "prepare"
        const val KEY_MIME = "mime"
        private const val CACHE_SUBDIR = "clip_images"
        private const val PATH_SEGMENT_IMAGE = "image"
        private const val MAX_CACHED_IMAGES = 8
        private const val COL_MIME_TYPE = "mime_type"
        private const val COL_WIDTH = "width"
        private const val COL_HEIGHT = "height"
        private const val COL_DATA = "_data"

        private val SAFE_IMAGE_NAME_REGEX =
            Regex("^[A-Za-z0-9._-]+\\.(png|jpe?g|webp|gif)$", RegexOption.IGNORE_CASE)

        fun createUriForBytes(context: Context, mime: String, bytes: ByteArray): Uri? {
            val contentUri = Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .build()
            val prepared = context.contentResolver.call(
                contentUri,
                METHOD_PREPARE,
                null,
                Bundle().apply { putString(KEY_MIME, mime) },
            ) ?: return null
            val uriStr = prepared.getString("contentUri") ?: return null
            val targetUri = Uri.parse(uriStr)
            context.contentResolver.openOutputStream(targetUri)?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: return null
            return targetUri
        }

        fun parseValidImageFileName(uriPath: String?): String? {
            if (uriPath.isNullOrBlank()) return null
            val prefix = "/$PATH_SEGMENT_IMAGE/"
            if (!uriPath.startsWith(prefix)) return null
            val fileName = uriPath.removePrefix(prefix)
            if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
                return null
            }
            return if (SAFE_IMAGE_NAME_REGEX.matches(fileName)) fileName else null
        }

        fun mimeForFileName(fileName: String): String {
            val lower = fileName.lowercase(Locale.ROOT)
            return when {
                lower.endsWith(".png") -> "image/png"
                lower.endsWith(".webp") -> "image/webp"
                lower.endsWith(".gif") -> "image/gif"
                else -> "image/jpeg"
            }
        }

        private fun normalizeMime(mime: String?): String {
            return when (mime?.lowercase(Locale.ROOT)?.trim()) {
                "image/png" -> "image/png"
                "image/webp" -> "image/webp"
                "image/gif" -> "image/gif"
                else -> "image/jpeg"
            }
        }

        private fun extensionForMime(mime: String): String {
            return when (mime) {
                "image/png" -> "png"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                else -> "jpg"
            }
        }
    }
}
