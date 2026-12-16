package com.muzvidx.app.ui.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.muzvidx.app.R
import com.muzvidx.app.databinding.FragmentPlaylistsBinding
import com.muzvidx.app.db.DownloadDatabase
import com.muzvidx.app.db.PlaylistEntity
import com.muzvidx.app.db.PlaylistItemEntity
import com.muzvidx.app.model.ResultType
import com.muzvidx.app.model.SearchResult
import com.muzvidx.app.model.Source
import com.muzvidx.app.ui.activities.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PlaylistsFragment : Fragment() {

    private var _binding: FragmentPlaylistsBinding? = null
    private val binding get() = _binding!!

    private var currentPlaylist: PlaylistEntity? = null
    private var playlists: List<PlaylistEntity> = emptyList()
    private var playlistTracks: List<PlaylistItemEntity> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPlaylistsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rvPlaylists.layoutManager = LinearLayoutManager(requireContext())
        binding.rvPlaylistTracks.layoutManager = LinearLayoutManager(requireContext())

        binding.btnNewPlaylist.setOnClickListener { showCreatePlaylistDialog() }
        binding.btnBackToPlaylists.setOnClickListener {
            currentPlaylist = null
            loadPlaylists()
        }
        binding.btnPlayAllPlaylist.setOnClickListener {
            playTracksAt(0)
        }

        loadPlaylists()
    }

    override fun onResume() {
        super.onResume()
        val active = currentPlaylist
        if (active != null) {
            openPlaylistDetail(active)
        } else {
            loadPlaylists()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            val active = currentPlaylist
            if (active != null) {
                openPlaylistDetail(active)
            } else {
                loadPlaylists()
            }
        }
    }

    private fun loadPlaylists() {
        val ctx = context ?: return
        binding.headerList.visibility = View.VISIBLE
        binding.headerDetail.visibility = View.GONE
        binding.rvPlaylists.visibility = View.VISIBLE
        binding.rvPlaylistTracks.visibility = View.GONE

        viewLifecycleOwner.lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                DownloadDatabase.getInstance(ctx).downloadDao().getAllPlaylists()
            }
            if (_binding == null) return@launch
            playlists = list
            binding.tvEmptyPlaylists.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            binding.rvPlaylists.adapter = PlaylistsAdapter(list)
        }
    }

    private fun openPlaylistDetail(playlist: PlaylistEntity) {
        val ctx = context ?: return
        currentPlaylist = playlist
        binding.headerList.visibility = View.GONE
        binding.headerDetail.visibility = View.VISIBLE
        binding.tvPlaylistDetailTitle.text = playlist.name
        binding.rvPlaylists.visibility = View.GONE
        binding.rvPlaylistTracks.visibility = View.VISIBLE

        viewLifecycleOwner.lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                DownloadDatabase.getInstance(ctx).downloadDao().getTracksForPlaylist(playlist.id)
            }
            if (_binding == null) return@launch
            playlistTracks = items
            binding.tvEmptyPlaylists.text = if (items.isEmpty()) {
                "Esta playlist está vacía.\nAgrega canciones desde la búsqueda o el reproductor."
            } else {
                ""
            }
            binding.tvEmptyPlaylists.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            binding.rvPlaylistTracks.adapter = PlaylistTracksAdapter(items)
        }
    }

    private fun playPlaylist(playlist: PlaylistEntity) {
        val ctx = context ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                DownloadDatabase.getInstance(ctx).downloadDao().getTracksForPlaylist(playlist.id)
            }
            if (items.isEmpty()) {
                Toast.makeText(ctx, "La playlist está vacía", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val queue = items.map { it.toSearchResult() }
            MainActivity.openPlayer(ctx, queue, 0)
        }
    }

    private fun playTracksAt(index: Int) {
        val ctx = context ?: return
        if (playlistTracks.isEmpty()) {
            Toast.makeText(ctx, "La playlist está vacía", Toast.LENGTH_SHORT).show()
            return
        }
        val queue = playlistTracks.map { it.toSearchResult() }
        MainActivity.openPlayer(ctx, queue, index.coerceIn(0, queue.lastIndex))
    }

    private fun showCreatePlaylistDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "Nombre de la playlist"
            setPadding(48, 32, 48, 32)
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Nueva Playlist")
            .setView(container)
            .setPositiveButton("Crear") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(ctx, "Ingresa un nombre válido", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DownloadDatabase.getInstance(ctx).downloadDao().createPlaylist(name)
                    }
                    loadPlaylists()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showRenamePlaylistDialog(playlist: PlaylistEntity) {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            setText(playlist.name)
            setSelection(playlist.name.length)
            setPadding(48, 32, 48, 32)
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Renombrar Playlist")
            .setView(container)
            .setPositiveButton("Guardar") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isEmpty()) return@setPositiveButton
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DownloadDatabase.getInstance(ctx).downloadDao().renamePlaylist(playlist.id, newName)
                    }
                    loadPlaylists()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun confirmDeletePlaylist(playlist: PlaylistEntity) {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Eliminar Playlist")
            .setMessage("¿Eliminar \"${playlist.name}\" y todas sus canciones guardadas?")
            .setPositiveButton("Eliminar") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DownloadDatabase.getInstance(ctx).downloadDao().deletePlaylist(playlist.id)
                    }
                    loadPlaylists()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun PlaylistItemEntity.toSearchResult(): SearchResult {
        val url = sourceUrl.ifEmpty { "https://www.youtube.com/watch?v=${trackId.removePrefix("yt_")}" }
        return SearchResult(
            id = trackId,
            title = title,
            artist = artist,
            source = Source.YOUTUBE,
            type = if (type == "VIDEO") ResultType.VIDEO else ResultType.TRACK,
            durationSec = durationSec,
            thumbUrl = thumbUrl,
            audioUrl = url,
            videoUrl = url,
            isOfficial = false
        )
    }

    inner class PlaylistsAdapter(private val items: List<PlaylistEntity>) :
        RecyclerView.Adapter<PlaylistsAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvName: TextView = v.findViewById(R.id.tvPlaylistName)
            val tvCount: TextView = v.findViewById(R.id.tvPlaylistCount)
            val btnPlay: ImageButton = v.findViewById(R.id.btnPlayPlaylist)
            val btnRename: ImageButton = v.findViewById(R.id.btnRenamePlaylist)
            val btnDelete: ImageButton = v.findViewById(R.id.btnDeletePlaylist)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvName.text = item.name
            holder.tvCount.text = if (item.trackCount == 1) "1 canción" else "${item.trackCount} canciones"
            holder.itemView.setOnClickListener { openPlaylistDetail(item) }
            holder.btnPlay.setOnClickListener { playPlaylist(item) }
            holder.btnRename.setOnClickListener { showRenamePlaylistDialog(item) }
            holder.btnDelete.setOnClickListener { confirmDeletePlaylist(item) }
        }

        override fun getItemCount(): Int = items.size
    }

    inner class PlaylistTracksAdapter(private val items: List<PlaylistItemEntity>) :
        RecyclerView.Adapter<PlaylistTracksAdapter.VH>() {

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val ivThumb: ImageView = v.findViewById(R.id.ivTrackThumb)
            val tvTitle: TextView = v.findViewById(R.id.tvTrackTitle)
            val tvArtist: TextView = v.findViewById(R.id.tvTrackArtist)
            val btnUp: TextView = v.findViewById(R.id.btnMoveUp)
            val btnDown: TextView = v.findViewById(R.id.btnMoveDown)
            val btnRemove: ImageButton = v.findViewById(R.id.btnRemoveTrack)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_playlist_track, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.tvArtist.text = item.artist

            if (item.thumbUrl.isNotEmpty()) {
                Glide.with(holder.itemView.context)
                    .load(item.thumbUrl)
                    .diskCacheStrategy(DiskCacheStrategy.ALL)
                    .placeholder(R.drawable.ic_music_note)
                    .into(holder.ivThumb)
            } else {
                holder.ivThumb.setImageResource(R.drawable.ic_music_note)
            }

            holder.itemView.setOnClickListener { playTracksAt(position) }

            holder.btnUp.visibility = if (position > 0) View.VISIBLE else View.INVISIBLE
            holder.btnDown.visibility = if (position < items.lastIndex) View.VISIBLE else View.INVISIBLE

            holder.btnUp.setOnClickListener {
                val pl = currentPlaylist ?: return@setOnClickListener
                val ctx = context ?: return@setOnClickListener
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DownloadDatabase.getInstance(ctx).downloadDao().movePlaylistItem(pl.id, item.id, true)
                    }
                    openPlaylistDetail(pl)
                }
            }
            holder.btnDown.setOnClickListener {
                val pl = currentPlaylist ?: return@setOnClickListener
                val ctx = context ?: return@setOnClickListener
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DownloadDatabase.getInstance(ctx).downloadDao().movePlaylistItem(pl.id, item.id, false)
                    }
                    openPlaylistDetail(pl)
                }
            }
            holder.btnRemove.setOnClickListener {
                val pl = currentPlaylist ?: return@setOnClickListener
                val ctx = context ?: return@setOnClickListener
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DownloadDatabase.getInstance(ctx).downloadDao().removeTrackFromPlaylist(item.id)
                    }
                    openPlaylistDetail(pl)
                }
            }
        }

        override fun getItemCount(): Int = items.size
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
