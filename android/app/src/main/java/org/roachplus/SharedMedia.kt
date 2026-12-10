package org.roachplus

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException

internal class SharedMedia(context: Context) {
    private val resolver = context.contentResolver

    private val collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
    private val mediaSelection = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)"
    private val mediaTypes = arrayOf(
        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(),
        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString()
    )

    fun folders(): JSONArray {
        val paths = sortedSetOf<String>()
        val pathColumn = MediaStore.Files.FileColumns.RELATIVE_PATH
        resolver.query(collection, arrayOf(pathColumn), mediaSelection, mediaTypes, null)?.use { cursor ->
            while (cursor.moveToNext()) paths.add(cursor.getString(0).orEmpty().trimEnd('/'))
        }
        return JSONArray(paths)
    }

    fun list(page: Int, selectedFolder: String?): JSONObject {
        val id = MediaStore.Files.FileColumns._ID
        val volume = MediaStore.Files.FileColumns.VOLUME_NAME
        val name = MediaStore.Files.FileColumns.DISPLAY_NAME
        val folder = MediaStore.Files.FileColumns.RELATIVE_PATH
        val type = MediaStore.Files.FileColumns.MEDIA_TYPE
        val modified = MediaStore.Files.FileColumns.DATE_MODIFIED
        val pageSize = 48
        val videos = MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
        val folderFilter = when (selectedFolder) {
            null -> ""
            "" -> " AND ($folder IS NULL OR $folder IN ('', '/'))"
            else -> " AND $folder IN (?, ?)"
        }
        val selectionArgs = if (selectedFolder.isNullOrEmpty()) mediaTypes
            else mediaTypes + arrayOf(selectedFolder, "$selectedFolder/")
        val query = Bundle().apply {
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, mediaSelection + folderFilter)
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
            putStringArray(android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(modified, id, volume))
            putInt(android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION,
                android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, pageSize + 1)
            putInt(android.content.ContentResolver.QUERY_ARG_OFFSET, page * pageSize)
        }
        val items = JSONArray()
        val more = resolver.query(collection, arrayOf(id, volume, name, folder, type, modified), query, null)
            ?.use { cursor ->
                while (items.length() < pageSize && cursor.moveToNext()) {
                    items.put(JSONObject()
                        .put("id", cursor.getString(1) + ":" + cursor.getLong(0))
                        .put("name", cursor.getString(2) ?: "Media")
                        .put("folder", cursor.getString(3).orEmpty().trimEnd('/'))
                        .put("video", cursor.getInt(4) == videos))
                }
                cursor.moveToNext()
            } ?: false
        return JSONObject().put("items", items).put("more", more).put("folderIndex", true)
    }

    data class File(val uri: Uri, val name: String, val length: Long)

    fun file(item: String): File {
        val parts = item.split(':', limit = 2)
        require(parts.size == 2 && parts[0].matches(Regex("[a-zA-Z0-9_-]+")))
        val uri = ContentUris.withAppendedId(MediaStore.Files.getContentUri(parts[0]), parts[1].toLong())
        val name = MediaStore.Files.FileColumns.DISPLAY_NAME
        val size = MediaStore.Files.FileColumns.SIZE
        val type = MediaStore.Files.FileColumns.MEDIA_TYPE
        return resolver.query(uri, arrayOf(name, size, type), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw FileNotFoundException()
            val kind = cursor.getInt(2)
            if (kind != MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE &&
                kind != MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
            ) throw FileNotFoundException()
            val collection = if (kind == MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE) {
                MediaStore.Images.Media.getContentUri(parts[0])
            } else {
                MediaStore.Video.Media.getContentUri(parts[0])
            }
            File(ContentUris.withAppendedId(collection, parts[1].toLong()),
                cursor.getString(0) ?: "Media", cursor.getLong(1))
        } ?: throw FileNotFoundException()
    }

    fun thumbnail(file: File): ByteArray {
        val bitmap = resolver.loadThumbnail(file.uri, Size(240, 160), null)
        return try {
            ByteArrayOutputStream().use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 72, output)) {
                    throw FileNotFoundException()
                }
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
