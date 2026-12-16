package com.muzvidx.app.ui

import android.content.Context
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.muzvidx.app.db.DownloadDatabase
import com.muzvidx.app.db.PlaylistItemEntity
import com.muzvidx.app.model.ResultType
import com.muzvidx.app.model.SearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

object PlaylistHelper {

    fun showAddToPlaylistDialog(
        context: Context,
        track: SearchResult,
        onAdded: ((playlistName: String) -> Unit)? = null
    ) {
        val db = DownloadDatabase.getInstance(context)
        CoroutineScope(Dispatchers.Main).launch {
            val playlists = withContext(Dispatchers.IO) { db.downloadDao().getAllPlaylists() }
            val names = playlists.map { "${it.name} (${it.trackCount})" }.toMutableList()
            names.add("+ Crear nueva playlist")

            MaterialAlertDialogBuilder(context)
                .setTitle("Agregar a Playlist")
                .setItems(names.toTypedArray()) { _, which ->
                    if (which < playlists.size) {
                        val target = playlists[which]
                        saveTrack(context, db, target.id, target.name, track, onAdded)
                    } else {
                        showCreateAndAddDialog(context, db, track, onAdded)
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }
    }

    private fun showCreateAndAddDialog(
        context: Context,
        db: DownloadDatabase,
        track: SearchResult,
        onAdded: ((String) -> Unit)?
    ) {
        val input = EditText(context).apply {
            hint = "Nombre de la playlist"
            setPadding(48, 32, 48, 32)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("Nueva Playlist")
            .setView(container)
            .setPositiveButton("Crear") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(context, "Ingresa un nombre válido", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                CoroutineScope(Dispatchers.Main).launch {
                    val plId = withContext(Dispatchers.IO) { db.downloadDao().createPlaylist(name) }
                    saveTrack(context, db, plId, name, track, onAdded)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun saveTrack(
        context: Context,
        db: DownloadDatabase,
        playlistId: String,
        playlistName: String,
        track: SearchResult,
        onAdded: ((String) -> Unit)?
    ) {
        CoroutineScope(Dispatchers.Main).launch {
            withContext(Dispatchers.IO) {
                db.downloadDao().addTrackToPlaylist(
                    PlaylistItemEntity(
                        id = UUID.randomUUID().toString(),
                        playlistId = playlistId,
                        trackId = track.id,
                        title = track.title,
                        artist = track.artist,
                        thumbUrl = track.thumbUrl,
                        sourceUrl = track.audioUrl.ifEmpty { track.videoUrl },
                        type = if (track.type == ResultType.VIDEO) "VIDEO" else "TRACK",
                        addedAt = System.currentTimeMillis(),
                        durationSec = track.durationSec
                    )
                )
            }
            Toast.makeText(context, "Agregada a \"$playlistName\"", Toast.LENGTH_SHORT).show()
            onAdded?.invoke(playlistName)
        }
    }
}
