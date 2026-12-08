package com.muzvidx.app.provider

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider

/**
 * FileProvider personalizado para compartir descargas.
 *
 * Comportamiento verificado en WhatsApp:
 * - Si getType() devuelve "audio/mpeg", WhatsApp lo procesa como nota/archivo de audio
 *   y lo renombra a AUD-YYYYMMDD-WAxxxx.mp3.
 * - Si getType() devuelve "application/octet-stream", WhatsApp lo envía como documento
 *   pero MimeTypeMap.getExtensionFromMimeType("application/octet-stream") devuelve "bin",
 *   etiquetando el mensaje como BIN.
 * - Si getType() devuelve "application/mp3" (o "application/mp4" para m4a) cuando lleva ?doc=1,
 *   no empieza por "audio/" (evita AUD-) y MimeTypeMap no lo mapea a "bin", por lo que
 *   WhatsApp toma la extensión de OpenableColumns.DISPLAY_NAME (?name=...) y muestra
 *   el título real + etiqueta "MP3".
 */
class ShareFileProvider : FileProvider() {

    override fun getType(uri: Uri): String? {
        if (uri.getQueryParameter("doc") == "1") {
            val lower = (uri.getQueryParameter("name") ?: uri.path.orEmpty()).lowercase()
            return if (lower.endsWith(".m4a")) "application/mp4" else "application/mp3"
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
