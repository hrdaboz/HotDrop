package com.hotdrop.android.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.hotdrop.android.core.HttpProtocolUtils
import java.io.File
import java.io.FileNotFoundException

/**
 * Dependency-free ContentProvider serving completed incoming files from `filesDir/received/`
 * for ACTION_VIEW and ACTION_SEND intents without needing AndroidX FileProvider.
 */
class HotDropFileProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.hotdrop.android.fileprovider"

        fun getUriForReceivedFile(context: Context, file: File): Uri? {
            val receivedRoot = File(context.filesDir, "received").canonicalFile
            val canonical = file.canonicalFile
            val rootPath = receivedRoot.path
            val filePath = canonical.path
            if (!filePath.startsWith(rootPath + File.separator)) return null
            val rel = filePath.substring(rootPath.length + 1).replace(File.separatorChar, '/')
            return Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .path("received/$rel")
                .build()
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val file = resolveFile(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { idx ->
            when (cols[idx]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun getType(uri: Uri): String {
        val file = resolveFile(uri) ?: return "application/octet-stream"
        return HttpProtocolUtils.guessMimeType(file.name).substringBefore(';')
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode.contains('w', ignoreCase = true)) {
            throw SecurityException("HotDropFileProvider is read-only")
        }
        val file = resolveFile(uri) ?: throw FileNotFoundException("File not found for $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read-only provider")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read-only provider")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("Read-only provider")

    private fun resolveFile(uri: Uri): File? {
        val ctx = context ?: return null
        val segments = uri.pathSegments
        if (segments.size < 2 || segments[0] != "received") return null
        val root = File(ctx.filesDir, "received").canonicalFile
        var target = root
        for (i in 1 until segments.size) {
            val seg = segments[i]
            if (seg == ".." || seg == "." || seg.contains('/') || seg.contains('\\')) return null
            target = File(target, seg)
        }
        val canonical = target.canonicalFile
        if (!canonical.path.startsWith(root.path + File.separator)) return null
        return if (canonical.exists() && canonical.isFile) canonical else null
    }
}
