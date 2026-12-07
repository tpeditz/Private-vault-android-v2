package com.tpeditz.privatevault.v2.ui

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.tpeditz.privatevault.v2.data.MediaKind
import java.io.IOException
import java.io.OutputStream
import java.util.Locale

/**
 * Handles streaming decrypted media and document exports to Android MediaStore (Gallery)
 * and Storage Access Framework (SAF) folders without overwriting existing files or
 * leaving incomplete outputs on cancellation, lock, or storage errors.
 */
object VaultExportHelper {

    private val INVALID_FILENAME_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]")
    private val WHITESPACE_RUN = Regex("\\s+")

    private val MIME_EXTENSION_FALLBACKS = mapOf(
        "image/jpeg" to "jpg",
        "image/jpg" to "jpg",
        "image/png" to "png",
        "image/webp" to "webp",
        "image/gif" to "gif",
        "image/heic" to "heic",
        "image/heif" to "heif",
        "video/mp4" to "mp4",
        "video/3gpp" to "3gp",
        "video/webm" to "webm",
        "video/quicktime" to "mov",
        "video/x-matroska" to "mkv",
        "application/pdf" to "pdf",
        "text/plain" to "txt",
        "text/csv" to "csv",
        "application/json" to "json",
        "application/zip" to "zip"
    )

    fun extensionForMimeType(mimeType: String): String? {
        val normalized = mimeType.substringBefore(';').trim().lowercase(Locale.US)
        if (normalized.isBlank() || normalized == "*/*" || normalized == "application/octet-stream") {
            return null
        }
        MIME_EXTENSION_FALLBACKS[normalized]?.let { return it }
        return runCatching { MimeTypeMap.getSingleton().getExtensionFromMimeType(normalized) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    fun sanitizeExportFilename(rawName: String, fallbackBase: String = "exported_file"): String {
        val replaced = INVALID_FILENAME_CHARS.replace(rawName, "_")
        val collapsed = WHITESPACE_RUN.replace(replaced, " ").trim().trim('.')
            .trim()
        val hasContent = collapsed.any { it != '_' && it != '.' && !it.isWhitespace() }
        return if (hasContent) collapsed else fallbackBase
    }

    fun resolveExportDisplayName(
        originalFileName: String? = null,
        title: String = "",
        mimeType: String = "",
        fallbackBase: String = "exported_file"
    ): String {
        val preferred = originalFileName?.trim()?.takeIf { it.isNotEmpty() }
            ?: title.trim().takeIf { it.isNotEmpty() }
            ?: fallbackBase
        val sanitized = sanitizeExportFilename(preferred, fallbackBase)
        val dotIdx = sanitized.lastIndexOf('.')
        val hasExtension = dotIdx > 0 && dotIdx < sanitized.length - 1
        if (hasExtension) return sanitized
        val ext = extensionForMimeType(mimeType)
        return if (!ext.isNullOrBlank()) "$sanitized.$ext" else sanitized
    }

    fun buildUniqueExportDisplayName(
        requestedName: String,
        existingNames: Set<String>
    ): String {
        val clean = sanitizeExportFilename(requestedName, "exported_file")
        if (!existingNames.contains(clean)) return clean
        val dotIdx = clean.lastIndexOf('.')
        val stem = if (dotIdx > 0) clean.substring(0, dotIdx) else clean
        val ext = if (dotIdx > 0) clean.substring(dotIdx) else ""
        var counter = 1
        while (true) {
            val candidate = "$stem ($counter)$ext"
            if (!existingNames.contains(candidate)) return candidate
            counter++
        }
    }

    fun queryTreeChildNames(context: Context, treeUri: Uri): MutableSet<String> {
        val names = mutableSetOf<String>()
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return names
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        runCatching {
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    if (nameCol != -1) {
                        cursor.getString(nameCol)?.let { names.add(it) }
                    }
                }
            }
        }
        return names
    }

    suspend fun exportToSafTree(
        context: Context,
        treeUri: Uri,
        requestedName: String,
        mimeType: String,
        expectedBytes: Long,
        existingNames: MutableSet<String>,
        writeStream: suspend (OutputStream) -> Long
    ): Boolean {
        val resolver = context.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val dirUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val uniqueName = buildUniqueExportDisplayName(requestedName, existingNames)
        val safeMime = mimeType.ifBlank { "application/octet-stream" }
        val createdUri = DocumentsContract.createDocument(resolver, dirUri, safeMime, uniqueName)
            ?: throw IOException("Could not create destination file.")

        var completed = false
        try {
            val os = resolver.openOutputStream(createdUri)
                ?: throw IOException("Could not open destination file for writing.")
            val written = os.use { stream -> writeStream(stream) }
            if (expectedBytes > 0L && written != expectedBytes) {
                throw IOException("Incomplete export: expected $expectedBytes bytes, wrote $written.")
            }
            completed = true
            existingNames.add(uniqueName)
            return true
        } finally {
            if (!completed) {
                cleanupIncompleteDocumentExport(exportCompleted = false) {
                    DocumentsContract.deleteDocument(resolver, createdUri)
                }
            }
        }
    }

    suspend fun exportMediaToGallery(
        context: Context,
        displayName: String,
        mimeType: String,
        mediaKind: MediaKind,
        expectedBytes: Long,
        writeStream: suspend (OutputStream) -> Long
    ): Boolean {
        val resolver = context.contentResolver
        val isVideo = mediaKind == MediaKind.VIDEO || mimeType.startsWith("video/", ignoreCase = true)
        val collection = if (isVideo) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName.trim().ifBlank {
                if (isVideo) "vault_video.mp4" else "vault_photo.jpg"
            })
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType.ifBlank {
                if (isVideo) "video/mp4" else "image/jpeg"
            })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val baseDir = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$baseDir/Private Vault")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }

        val itemUri = resolver.insert(collection, values)
            ?: throw IOException("Could not create gallery entry.")

        var completed = false
        try {
            val os = resolver.openOutputStream(itemUri)
                ?: throw IOException("Could not open gallery output stream.")
            val written = os.use { stream -> writeStream(stream) }
            if (expectedBytes > 0L && written != expectedBytes) {
                throw IOException("Incomplete gallery export: expected $expectedBytes bytes, wrote $written.")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(itemUri, doneValues, null, null)
            }
            completed = true
            return true
        } finally {
            if (!completed) {
                runCatching { resolver.delete(itemUri, null, null) }
            }
        }
    }
}
