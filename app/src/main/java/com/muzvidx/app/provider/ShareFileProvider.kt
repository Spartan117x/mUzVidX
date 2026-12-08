package com.muzvidx.app.provider

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider

/**
 * FileProvider personalizado que permite:
 * 1) Devolver "application/octet-stream" en getType() cuando se solicita con ?doc=1
 *    (evitando que WhatsApp ignore intent.type y renombre el MP3 a AUD-YYYYMMDD-WAxxxx).
 * 2) Exponer un DISPLAY_NAME limpio (sin sufijos internos _hash) via ?name=...
 */
class ShareFileProvider : FileProvider() {

    override fun getType(uri: Uri): String? {
        if (uri.getQueryParameter("doc") == "1") {
            return "application/octet-stream"
        }
        return super.getType(uri)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val baseCursor = super.query(uri, projection, selection, selectionArgs, sortOrder)
        val customName = uri.getQueryParameter("name")?.takeIf { it.isNotBlank() } ?: return baseCursor

        val cols = baseCursor.columnNames
        val displayIdx = cols.indexOf(OpenableColumns.DISPLAY_NAME)
        if (displayIdx < 0) return baseCursor

        val result = MatrixCursor(cols, baseCursor.count)
        baseCursor.use { c ->
            while (c.moveToNext()) {
                val row = arrayOfNulls<Any>(cols.size)
                for (i in cols.indices) {
                    row[i] = if (i == displayIdx) {
                        customName
                    } else {
                        when (c.getType(i)) {
                            Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                            Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                            Cursor.FIELD_TYPE_BLOB -> c.getBlob(i)
                            Cursor.FIELD_TYPE_STRING -> c.getString(i)
                            else -> null
                        }
                    }
                }
                result.addRow(row)
            }
        }
        return result
    }
}
