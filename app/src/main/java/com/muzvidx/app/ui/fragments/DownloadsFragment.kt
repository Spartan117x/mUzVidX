package com.muzvidx.app.ui.fragments

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.tabs.TabLayout
import com.muzvidx.app.converter.Mp3Converter
import com.muzvidx.app.databinding.FragmentDownloadsBinding
import com.muzvidx.app.db.DownloadDatabase
import com.muzvidx.app.db.DownloadEntity
import com.muzvidx.app.downloader.DownloadQueueManager
import com.muzvidx.app.model.ResultType
import com.muzvidx.app.model.SearchResult
import com.muzvidx.app.model.Source
import com.muzvidx.app.ui.activities.MainActivity
import com.muzvidx.app.ui.adapters.DownloadsAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class DownloadsFragment : Fragment() {

    private var _binding: FragmentDownloadsBinding? = null
    private val binding get() = _binding!!

    private var audioAdapter: DownloadsAdapter? = null
    private var videoAdapter: DownloadsAdapter? = null
    private var pollJob: Job? = null
    private var currentTab = 0
    private var currentAudioList: List<DownloadEntity> = emptyList()
    private var currentVideoList: List<DownloadEntity> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDownloadsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val ctx = requireContext()
        val prefs = ctx.getSharedPreferences("muzvidx_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("v103_autoconvert_init", false)) {
            prefs.edit()
                .putBoolean("auto_convert_mp3", true)
                .putBoolean("v103_autoconvert_init", true)
                .apply()
        }
        val db = DownloadDatabase.getInstance(ctx)

        binding.switchAutoConvert.isChecked = prefs.getBoolean("auto_convert_mp3", true)
        binding.switchAutoConvert.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("auto_convert_mp3", isChecked).apply()
            val msg = if (isChecked) "Auto-conversión a MP3 activada" else "Auto-conversión desactivada"
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }

        audioAdapter = DownloadsAdapter(
            onPlay = { entity -> playEntity(entity) },
            onDelete = { entity -> deleteEntity(db, entity) },
            onConvert = { entity -> manualConvert(db, entity) },
            onShare = { entity -> shareEntity(entity) }
        )
        videoAdapter = DownloadsAdapter(
            onPlay = { entity -> playEntity(entity) },
            onDelete = { entity -> deleteEntity(db, entity) },
            onConvert = {},
            onShare = { entity -> shareEntity(entity) }
        )

        binding.rvAudio.layoutManager = LinearLayoutManager(ctx)
        binding.rvVideo.layoutManager = LinearLayoutManager(ctx)
        binding.rvAudio.adapter = audioAdapter
        binding.rvVideo.adapter = videoAdapter

        binding.tabLayoutDownloads.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                currentTab = tab.position
                updateTabVisibility()
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        loadDownloads(db)
        startPolling(db)

        // Foco inicial en las pestañas para Smart TV
        binding.tabLayoutDownloads.post {
            binding.tabLayoutDownloads.getTabAt(currentTab)?.view?.requestFocus()
        }
    }

    private fun startPolling(db: DownloadDatabase) {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (true) {
                loadDownloads(db)
                delay(1200)
            }
        }
    }

    private fun loadDownloads(db: DownloadDatabase) {
        lifecycleScope.launch {
            val all: List<DownloadEntity> = withContext(Dispatchers.IO) {
                db.downloadDao().getAll()
            }
            if (_binding == null) return@launch
            val audio = all.filter { it.type == "AUDIO" }
            val video = all.filter { it.type == "VIDEO" }
            currentAudioList = audio
            currentVideoList = video
            audioAdapter?.updateList(audio)
            videoAdapter?.updateList(video)

            updateEmptyState(audio.size, video.size)
        }
    }

    private fun updateTabVisibility() {
        if (_binding == null) return
        binding.rvAudio.visibility = if (currentTab == 0) View.VISIBLE else View.GONE
        binding.rvVideo.visibility = if (currentTab == 1) View.VISIBLE else View.GONE
        val db = DownloadDatabase.getInstance(requireContext())
        loadDownloads(db)
    }

    private fun updateEmptyState(audioCount: Int, videoCount: Int) {
        if (_binding == null) return
        if (currentTab == 0) {
            if (audioCount == 0) {
                binding.tvEmptyDownloads.text = "No hay canciones descargadas todavía"
                binding.tvEmptyDownloads.visibility = View.VISIBLE
            } else {
                binding.tvEmptyDownloads.visibility = View.GONE
            }
        } else {
            if (videoCount == 0) {
                binding.tvEmptyDownloads.text = "No hay videos descargados todavía"
                binding.tvEmptyDownloads.visibility = View.VISIBLE
            } else {
                binding.tvEmptyDownloads.visibility = View.GONE
            }
        }
    }

    private fun deleteEntity(db: DownloadDatabase, entity: DownloadEntity) {
        val ctx = context?.applicationContext
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                listOfNotNull(entity.originalPath.takeIf { it.isNotEmpty() }, entity.mp3Path).distinct().forEach { path ->
                    try {
                        if (path.startsWith("content://")) {
                            ctx?.contentResolver?.delete(android.net.Uri.parse(path), null, null)
                        } else {
                            File(path).delete()
                        }
                    } catch (_: Exception) {}
                }
                db.downloadDao().delete(entity)
            }
            loadDownloads(db)
        }
    }

    private fun manualConvert(db: DownloadDatabase, entity: DownloadEntity) {
        val appCtx = context?.applicationContext ?: return
        Toast.makeText(appCtx, "Iniciando conversión a MP3: ${entity.title}", Toast.LENGTH_SHORT).show()
        DownloadQueueManager.convertManual(appCtx, entity) {
            loadDownloads(db)
        }
        loadDownloads(db)
    }

    private fun shareEntity(entity: DownloadEntity) {
        val ctx = context ?: return
        val filePath = if (entity.type == "VIDEO") entity.originalPath else (entity.mp3Path ?: entity.originalPath)
        val uri: android.net.Uri = if (filePath.startsWith("content://")) {
            android.net.Uri.parse(filePath)
        } else {
            val f = File(filePath)
            if (!f.exists() || f.length() < 1000) {
                Toast.makeText(ctx, "El archivo no está disponible para compartir", Toast.LENGTH_SHORT).show()
                return
            }
            androidx.core.content.FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                f
            )
        }

        val cleanArtist = entity.artist.trim().replace(Regex("(?i)\\s*-\\s*topic|vevo"), "").trim()
        val displayTitle = if (cleanArtist.isNotEmpty() && !cleanArtist.equals("Oficial", true) &&
            !cleanArtist.equals("Video Oficial", true) && !entity.title.contains(cleanArtist, ignoreCase = true)
        ) {
            "${entity.title} - $cleanArtist"
        } else {
            entity.title
        }

        val isVideo = entity.type == "VIDEO" || filePath.endsWith(".mp4", ignoreCase = true)
        val isMp3 = entity.mp3Path != null || filePath.endsWith(".mp3", ignoreCase = true)
        val mimeMedia = when {
            isVideo -> "video/mp4"
            isMp3 -> "audio/mpeg"
            else -> "audio/mp4"
        }
        val ext = when {
            isVideo -> "mp4"
            isMp3 -> "mp3"
            else -> "m4a"
        }
        val cleanFileName = "${displayTitle.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()}.$ext"

        val options = if (isVideo) {
            arrayOf(
                "Compartir Video (WhatsApp, Telegram, etc.)",
                "Transmitir en TV (Chromecast)"
            )
        } else {
            arrayOf(
                "Compartir con título (WhatsApp / Documento)",
                "Compartir como Audio (Telegram, Bluetooth, etc.)",
                "Transmitir en TV (Chromecast)"
            )
        }

        fun launchShare(mimeType: String, asDocument: Boolean = false) {
            try {
                val shareUri = if (!filePath.startsWith("content://")) {
                    val builder = uri.buildUpon().appendQueryParameter("name", cleanFileName)
                    if (asDocument) builder.appendQueryParameter("doc", "1")
                    builder.build()
                } else {
                    uri
                }
                val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = mimeType
                    putExtra(android.content.Intent.EXTRA_STREAM, shareUri)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, displayTitle)
                    putExtra(android.content.Intent.EXTRA_TITLE, displayTitle)
                    putExtra(android.content.Intent.EXTRA_TEXT, displayTitle)
                    clipData = android.content.ClipData.newUri(ctx.contentResolver, cleanFileName, shareUri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(android.content.Intent.createChooser(shareIntent, "Compartir $displayTitle"))
            } catch (e: Exception) {
                Toast.makeText(ctx, "No se pudo compartir: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        fun launchCast() {
            val castTrack = SearchResult(
                id = entity.id,
                title = entity.title,
                artist = cleanArtist.ifEmpty { "mUzVidX" },
                source = Source.YOUTUBE,
                type = if (entity.type == "VIDEO") ResultType.VIDEO else ResultType.TRACK,
                durationSec = 0,
                thumbUrl = "",
                audioUrl = filePath,
                videoUrl = filePath,
                isOfficial = false
            )
            com.muzvidx.app.cast.CastManager.init(ctx)
            if (com.muzvidx.app.cast.CastManager.isCasting()) {
                com.muzvidx.app.cast.CastManager.castTrack(ctx, castTrack, 0L)
            } else {
                com.muzvidx.app.cast.CastManager.onSessionStartedRequestCast = {
                    com.muzvidx.app.cast.CastManager.castTrack(ctx, castTrack, 0L)
                }
                try {
                    val dlg = androidx.mediarouter.app.MediaRouteChooserDialog(ctx)
                    dlg.routeSelector = com.google.android.gms.cast.framework.CastContext.getSharedInstance(ctx).mergedSelector!!
                    dlg.show()
                } catch (e: Exception) {
                    Toast.makeText(ctx, "No se encontraron dispositivos Chromecast disponibles", Toast.LENGTH_SHORT).show()
                }
            }
        }

        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle(displayTitle)
            .setItems(options) { _, which ->
                if (isVideo) {
                    if (which == 0) launchShare(mimeMedia) else launchCast()
                } else {
                    when (which) {
                        0 -> launchShare("application/octet-stream", asDocument = true) // Evita que FileProvider y WhatsApp lo traten como AUD-
                        1 -> launchShare(mimeMedia, asDocument = false)
                        else -> launchCast()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun playEntity(entity: DownloadEntity) {
        val ctx = context ?: return
        val fileUrl = if (entity.type == "VIDEO") entity.originalPath else (entity.mp3Path ?: entity.originalPath)
        val valid = if (fileUrl.startsWith("content://")) {
            true
        } else {
            val f = File(fileUrl)
            f.exists() && f.length() >= 1000
        }
        if (!valid) {
            Toast.makeText(ctx, "El archivo descargado no existe o está incompleto", Toast.LENGTH_SHORT).show()
            return
        }

        val sourceList = if (entity.type == "VIDEO") currentVideoList else currentAudioList
        val readyQueue = sourceList.mapNotNull { item ->
            val path = if (item.type == "VIDEO") item.originalPath else (item.mp3Path ?: item.originalPath)
            val isOk = if (path.startsWith("content://")) {
                item.status == "READY"
            } else {
                val file = File(path)
                file.exists() && file.length() >= 1000
            }
            if (isOk) {
                SearchResult(
                    id = item.id,
                    title = item.title,
                    artist = item.artist,
                    source = Source.YOUTUBE,
                    type = if (item.type == "VIDEO") ResultType.VIDEO else ResultType.TRACK,
                    durationSec = 0,
                    thumbUrl = "",
                    audioUrl = path,
                    videoUrl = path,
                    isOfficial = false
                )
            } else {
                null
            }
        }

        val startIndex = readyQueue.indexOfFirst { it.id == entity.id }.coerceAtLeast(0)
        val queueToPlay = if (readyQueue.isNotEmpty()) {
            readyQueue
        } else {
            listOf(
                SearchResult(
                    id = entity.id,
                    title = entity.title,
                    artist = entity.artist,
                    source = Source.YOUTUBE,
                    type = if (entity.type == "VIDEO") ResultType.VIDEO else ResultType.TRACK,
                    durationSec = 0,
                    thumbUrl = "",
                    audioUrl = fileUrl,
                    videoUrl = fileUrl,
                    isOfficial = false
                )
            )
        }

        MainActivity.openPlayer(ctx, queueToPlay, startIndex)
    }

    override fun onResume() {
        super.onResume()
        if (context != null) {
            val ctx = requireContext()
            DownloadQueueManager.recoverStuckDownloads(ctx)
            val db = DownloadDatabase.getInstance(ctx)
            loadDownloads(db)
            startPolling(db)
        }
    }

    override fun onPause() {
        super.onPause()
        pollJob?.cancel()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        pollJob?.cancel()
        _binding = null
    }
}
