package io.github.meow.android.util

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

val Uri.fileName: String?
    get() = lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

fun Uri.resolveFileName(context: Context): String? {
    if (scheme == "content") {
        runCatching {
            context.contentResolver.query(
                this,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val displayName = cursor.getString(idx)
                        if (!displayName.isNullOrBlank()) {
                            return displayName
                        }
                    }
                }
            }
        }
    }
    return fileName
}