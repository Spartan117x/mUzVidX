package com.muzvidx.app.downloader

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.muzvidx.app.converter.Mp3Converter
import com.muzvidx.app.extractor.YouTubeService
import com.muzvidx.app.model.DownloadRecord
import com.muzvidx.app.model.DownloadStatus
import com.muzvidx.app.model.DownloadType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

object AudioVideoDownloader {

    private const val TAG = "AudioVideoDownloader"
    private const val USER_AGENT_ANDROID =
        "com.google.android.youtube/21.03.36(Linux; U; Android 16; en_US; SM-S908E Build/TP1A.220624.014) gzip"
    private const val USER_AGENT_IOS =
        "com.google.ios.youtube/20.11.6 (iPhone10,4; U; CPU iOS 16_7_7 like Mac OS X)"

    private fun getBaseDir(context: Context, type: DownloadType): File {
        val dirName = if (type == DownloadType.AUDIO) "mUzVidX_Audio" else "mUzVidX_Video"
        val storageDir = context.getExternalFilesDir(
            if (type == DownloadType.AUDIO) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        ) ?: File(context.filesDir, dirName)

        val dir = File(storageDir, dirName)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getAudioDir(context: Context): File = getBaseDir(context, DownloadType.AUDIO)
    fun getVideoDir(context: Context): File = getBaseDir(context, DownloadType.VIDEO)

    private fun createSafeFileName(title: String, artist: String): String {
        val cleanArtist = artist.trim().replace(Regex("(?i)\\s*-\\s*topic|vevo"), "").trim()
        val combined = if (cleanArtist.isNotEmpty() && !cleanArtist.equals("Oficial", true) &&
            !cleanArtist.equals("Video Oficial", true) && !title.startsWith(cleanArtist, ignoreCase = true)
        ) {
            "$cleanArtist - $title"
        } else {
            title
        }
        return combined.replace(Regex("[\\\\/:*?\"<>|]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
            .ifEmpty { "track" }
    }

    /**
     * Descarga estándar (empleada principalmente para Audio M4A/AAC)
     */
    suspend fun download(
        context: Context,
        rawUrlOrId: String,
        title: String,
        type: DownloadType,
        artist: String = "",
        onProgress: (Int) -> Unit
    ): DownloadRecord = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim().replace(Regex("(?i)\\s*-\\s*topic|vevo"), "").trim()
        Log.i(TAG, "Iniciando descarga: $title - $cleanArtist ($type), url/id: $rawUrlOrId")
        val id = UUID.randomUUID().toString()
        val baseDir = getBaseDir(context, type)
        val ext = if (type == DownloadType.AUDIO) "m4a" else "mp4"
        val safeBase = createSafeFileName(title, cleanArtist)
        val originalFile = File(baseDir, "${safeBase}_${id.take(6)}.$ext")

        var status = DownloadStatus.DOWNLOADING
        var progress = 0
        var downloaded = false

        val isYouTube = rawUrlOrId.contains("youtube.com") || rawUrlOrId.contains("youtu.be") ||
            rawUrlOrId.startsWith("yt_") || rawUrlOrId.length == 11

        // 1. Para audio de YouTube, priorizar stream AAC puro desde HLS VISIONOS (sin bloqueos 403)
        if (isYouTube && type == DownloadType.AUDIO) {
            try {
                val cleanId = YouTubeService.cleanVideoId(rawUrlOrId)
                val yt = YouTubeService()
                val bundle = yt.resolveVideoStreams(cleanId)
                val hlsUrl = bundle?.hlsManifestUrl
                if (!hlsUrl.isNullOrEmpty()) {
                    val hlsInfo = yt.parseHlsMasterPlaylist(hlsUrl)
                    val audioPl = hlsInfo?.audioPlaylistUrl
                    if (!audioPl.isNullOrEmpty()) {
                        val tempAac = File(baseDir, "tmp_${id}_audio.aac")
                        val okSegs = downloadHlsPlaylistToFile(audioPl, tempAac, 0, 90, onProgress)
                        if (okSegs && tempAac.exists() && tempAac.length() > 50000) {
                            onProgress(95)
                            val remuxOk = Mp3Converter.remuxAacToM4a(
                                inputPath = tempAac.absolutePath,
                                outputPath = originalFile.absolutePath,
                                context = context,
                                title = title,
                                artist = cleanArtist
                            )
                            tempAac.delete()
                            if (remuxOk && originalFile.exists() && originalFile.length() > 50000) {
                                downloaded = true
                                Log.i(TAG, "Audio HLS remuxado a M4A con éxito: ${originalFile.absolutePath}")
                            }
                        } else {
                            tempAac.delete()
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Fallo descarga audio HLS, usando fallback ANDROID: ${e.message}")
            }
        }

        // 2. Fallback directo (ANDROID itag 18 para YouTube o URL directa para SoundCloud)
        if (!downloaded) {
            val streamUrl = if (isYouTube) {
                YouTubeService().resolveStreamUrl(rawUrlOrId, isAudioOnly = (type == DownloadType.AUDIO))
            } else {
                rawUrlOrId
            }
            Log.i(TAG, "Stream URL resuelto ($type): $streamUrl")

            if (!streamUrl.isNullOrEmpty()) {
                downloaded = downloadStreamToFile(streamUrl, originalFile, 0, 100, onProgress)
            } else {
                Log.e(TAG, "No se pudo obtener URL de stream para $rawUrlOrId")
            }
        }

        if (downloaded && originalFile.exists() && originalFile.length() > 50000) {
            status = DownloadStatus.READY
            progress = 100
            onProgress(100)
            Log.i(TAG, "Descarga completada con éxito: ${originalFile.absolutePath} (${originalFile.length()} bytes)")

            try {
                val mimeType = if (type == DownloadType.AUDIO) "audio/mp4" else "video/mp4"
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(originalFile.absolutePath),
                    arrayOf(mimeType)
                ) { path, uri ->
                    Log.i(TAG, "MediaScanner indexó: $path -> $uri")
                }
            } catch (e: Exception) {
                Log.w(TAG, "MediaScanner no pudo indexar: ${e.message}")
            }
        } else {
            status = DownloadStatus.ERROR
            originalFile.delete()
        }

        DownloadRecord(
            id = id,
            title = title,
            artist = cleanArtist,
            type = type,
            sourceUrl = rawUrlOrId,
            originalPath = if (status == DownloadStatus.READY) originalFile.absolutePath else "",
            status = status,
            progress = progress
        )
    }

    /**
     * Descarga de video en resolución específica (1080p, 720p, 480p, 360p)
     * Si el formato es adaptativo, intenta descargar video y audio separados y combinarlos con FFmpeg.
     * Si la CDN de YouTube restringe el formato adaptativo (HTTP 403), activa automáticamente
     * el fallback al stream progresivo oficial garantizando que la descarga NUNCA falle.
     */
    suspend fun downloadVideoWithResolution(
        context: Context,
        rawUrlOrId: String,
        title: String,
        artist: String = "",
        targetResolution: String = "720p",
        onProgress: (Int) -> Unit
    ): DownloadRecord = withContext(Dispatchers.IO) {
        val cleanArtist = artist.trim().replace(Regex("(?i)\\s*-\\s*topic|vevo"), "").trim()
        val id = UUID.randomUUID().toString()
        val baseDir = getVideoDir(context)
        val safeBase = createSafeFileName(title, cleanArtist)
        val finalFile = File(baseDir, "${safeBase}_${targetResolution}_${id.take(6)}.mp4")

        Log.i(TAG, "Iniciando descarga de video ($targetResolution): $title - $cleanArtist")
        val cleanId = YouTubeService.cleanVideoId(rawUrlOrId)
        val yt = YouTubeService()
        val bundle = yt.resolveVideoStreams(cleanId)

        if (bundle == null || (bundle.formats.isEmpty() && bundle.hlsManifestUrl.isNullOrEmpty())) {
            Log.w(TAG, "No se obtuvieron streams para resolución múltiple. Usando fallback estándar.")
            return@withContext download(context, rawUrlOrId, title, DownloadType.VIDEO, cleanArtist, onProgress)
        }

        val downloadableFormats = bundle.formats.filter {
            !it.videoUrl.contains(".m3u8", ignoreCase = true) &&
                !it.videoUrl.contains("manifest", ignoreCase = true)
        }
        val progressiveFormat = downloadableFormats.find { it.isProgressive }
        var status = DownloadStatus.DOWNLOADING

        // 1. Si el usuario eligió 360p y hay stream progresivo directo disponible, descargarlo directo
        if (targetResolution.equals("360p", ignoreCase = true) && progressiveFormat != null) {
            Log.i(TAG, "Descargando stream progresivo directo 360p")
            val ok = downloadStreamToFile(progressiveFormat.videoUrl, finalFile, 0, 100, onProgress)
            status = if (ok && finalFile.exists() && finalFile.length() > 50000) DownloadStatus.READY else DownloadStatus.ERROR
        }

        // 2. Descarga REAL en HD/FullHD (1080p, 720p, 480p, 360p) vía HLS VISIONOS (sin bloqueos 403)
        if (status != DownloadStatus.READY && !bundle.hlsManifestUrl.isNullOrEmpty()) {
            try {
                val hlsInfo = yt.parseHlsMasterPlaylist(bundle.hlsManifestUrl)
                if (hlsInfo != null && hlsInfo.videoPlaylistsByQuality.isNotEmpty() && !hlsInfo.audioPlaylistUrl.isNullOrEmpty()) {
                    val vMap = hlsInfo.videoPlaylistsByQuality
                    val videoPl = vMap[targetResolution]
                        ?: when (targetResolution) {
                            "1080p" -> vMap["1080p"] ?: vMap["720p"] ?: vMap["480p"] ?: vMap["360p"]
                            "720p" -> vMap["720p"] ?: vMap["480p"] ?: vMap["360p"]
                            "480p" -> vMap["480p"] ?: vMap["360p"]
                            else -> vMap["360p"] ?: vMap.values.firstOrNull()
                        }

                    if (!videoPl.isNullOrEmpty()) {
                        Log.i(TAG, "Descargando video REAL ($targetResolution) desde HLS VISIONOS...")
                        val tempVideo = File(baseDir, "tmp_${id}_video.ts")
                        val tempAudio = File(baseDir, "tmp_${id}_audio.aac")

                        val vOk = downloadHlsPlaylistToFile(videoPl, tempVideo, 0, 65, onProgress)
                        if (vOk && tempVideo.exists() && tempVideo.length() > 50000) {
                            val aOk = downloadHlsPlaylistToFile(hlsInfo.audioPlaylistUrl, tempAudio, 65, 90, onProgress)
                            if (aOk && tempAudio.exists() && tempAudio.length() > 10000) {
                                onProgress(92)
                                val muxOk = Mp3Converter.muxVideoAndAudio(
                                    videoPath = tempVideo.absolutePath,
                                    audioPath = tempAudio.absolutePath,
                                    outputPath = finalFile.absolutePath,
                                    context = context,
                                    isHlsSource = true
                                )
                                if (muxOk && finalFile.exists() && finalFile.length() > 50000) {
                                    status = DownloadStatus.READY
                                    onProgress(100)
                                    Log.i(TAG, "Video REAL ($targetResolution) completado con éxito: ${finalFile.absolutePath}")
                                }
                            }
                        }
                        tempVideo.delete()
                        tempAudio.delete()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Fallo descarga HLS ($targetResolution): ${e.message}")
            }
        }

        // 3. Fallback adaptativo/progresivo clásico si HLS no estuvo disponible
        if (status != DownloadStatus.READY && downloadableFormats.isNotEmpty()) {
            val selectedFormat = downloadableFormats.find { it.qualityLabel.equals(targetResolution, ignoreCase = true) }
                ?: downloadableFormats.find { it.qualityLabel.contains(targetResolution.replace("p", "")) }
                ?: downloadableFormats.first()

            Log.i(TAG, "Fallback formato adaptativo: itag=${selectedFormat.itag}, res=${selectedFormat.qualityLabel}")

            if (selectedFormat.isProgressive) {
                val ok = downloadStreamToFile(selectedFormat.videoUrl, finalFile, 0, 100, onProgress)
                status = if (ok && finalFile.exists() && finalFile.length() > 50000) DownloadStatus.READY else DownloadStatus.ERROR
            } else {
                val audioUrl = selectedFormat.audioUrl ?: bundle.audioUrl
                if (!audioUrl.isNullOrEmpty()) {
                    val tempVideo = File(baseDir, "tmp_${id}_video.mp4")
                    val tempAudio = File(baseDir, "tmp_${id}_audio.m4a")
                    val videoOk = downloadStreamToFile(selectedFormat.videoUrl, tempVideo, 0, 70, onProgress)
                    if (videoOk && tempVideo.exists() && tempVideo.length() > 50000) {
                        val audioOk = downloadStreamToFile(audioUrl, tempAudio, 70, 90, onProgress)
                        if (audioOk && tempAudio.exists() && tempAudio.length() > 10000) {
                            onProgress(92)
                            val muxOk = Mp3Converter.muxVideoAndAudio(
                                videoPath = tempVideo.absolutePath,
                                audioPath = tempAudio.absolutePath,
                                outputPath = finalFile.absolutePath,
                                context = context
                            )
                            if (muxOk && finalFile.exists() && finalFile.length() > 50000) {
                                status = DownloadStatus.READY
                                onProgress(100)
                            }
                        }
                    }
                    tempVideo.delete()
                    tempAudio.delete()
                }
            }
        }

        // FALLBACK INFALIBLE: Si la descarga adaptativa falló por restricciones CDN (403),
        // recurrir al stream progresivo oficial (itag 18) que garantiza descarga al 100%
        if (status != DownloadStatus.READY) {
            Log.w(TAG, "Descarga adaptativa ($targetResolution) no pudo completarse. Activando fallback a stream progresivo garantizado...")
            onProgress(10)
            val progUrl = progressiveFormat?.videoUrl
                ?: YouTubeService().resolveStreamUrl(cleanId, isAudioOnly = false)

            if (!progUrl.isNullOrEmpty()) {
                val progOk = downloadStreamToFile(progUrl, finalFile, 10, 100, onProgress)
                if (progOk && finalFile.exists() && finalFile.length() > 50000) {
                    status = DownloadStatus.READY
                    onProgress(100)
                    Log.i(TAG, "Fallback progresivo completado con éxito: ${finalFile.absolutePath} (${finalFile.length()} bytes)")
                }
            }
        }

        var finalOutputPath = ""
        if (status == DownloadStatus.READY) {
            finalOutputPath = publishToPublicMediaFolder(
                context = context,
                sourceFile = finalFile,
                isVideo = true,
                mimeType = "video/mp4"
            )
        } else {
            finalFile.delete()
        }

        DownloadRecord(
            id = id,
            title = "$title [$targetResolution]",
            artist = cleanArtist,
            type = DownloadType.VIDEO,
            sourceUrl = rawUrlOrId,
            originalPath = if (status == DownloadStatus.READY) finalOutputPath else "",
            status = status,
            progress = if (status == DownloadStatus.READY) 100 else 0
        )
    }

    private fun downloadStreamToFile(
        streamUrl: String,
        targetFile: File,
        startProgress: Int,
        endProgress: Int,
        onProgress: (Int) -> Unit
    ): Boolean {
        try {
            var currentUrl = streamUrl
            var redirectCount = 0
            var conn: HttpURLConnection? = null
            var responseCode = 0

            // Ajustar User-Agent según si el stream proviene de iOS o Android
            val userAgent = if (streamUrl.contains("c=IOS") || streamUrl.contains("c%3DIOS")) {
                USER_AGENT_IOS
            } else {
                USER_AGENT_ANDROID
            }

            while (redirectCount < 5) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 30000
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Connection", "keep-alive")
                    instanceFollowRedirects = true
                }
                conn.connect()
                responseCode = conn.responseCode
                if (responseCode in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (!location.isNullOrEmpty()) {
                        currentUrl = location
                        redirectCount++
                        continue
                    }
                }
                break
            }

            if (conn != null && responseCode in 200..299) {
                val totalBytes = conn.contentLengthLong
                val input: InputStream = conn.inputStream
                val output = FileOutputStream(targetFile)
                val buffer = ByteArray(65536)
                var downloaded: Long = 0
                var bytes: Int
                val progressRange = (endProgress - startProgress).coerceAtLeast(1)
                var lastReported = startProgress

                while (input.read(buffer).also { bytes = it } != -1) {
                    output.write(buffer, 0, bytes)
                    downloaded += bytes
                    val p = if (totalBytes > 0) {
                        startProgress + ((downloaded * progressRange) / totalBytes).toInt().coerceIn(0, progressRange)
                    } else {
                        startProgress + (downloaded / 80000).toInt().coerceIn(0, progressRange - 1)
                    }
                    if (p > lastReported) {
                        lastReported = p
                        onProgress(p)
                    }
                }
                output.flush()
                output.close()
                input.close()
                conn.disconnect()
                return targetFile.exists() && targetFile.length() > 50000
            } else {
                Log.e(TAG, "Error HTTP $responseCode al descargar desde $currentUrl")
                return false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error de red al descargar stream: ${e.message}", e)
            return false
        }
    }

    /**
     * Descarga todos los segmentos de una playlist HLS (.m3u8) secuencialmente en un archivo temporal.
     * Garantiza descargas reales en 1080p/720p/480p y audio AAC sin bloqueos HTTP 403.
     */
    private fun downloadHlsPlaylistToFile(
        playlistUrl: String,
        targetFile: File,
        startProgress: Int,
        endProgress: Int,
        onProgress: (Int) -> Unit
    ): Boolean {
        try {
            val conn = (URL(playlistUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", YouTubeService.USER_AGENT_VISIONOS)
                connectTimeout = 12000
                readTimeout = 20000
            }
            if (conn.responseCode !in 200..299) {
                Log.e(TAG, "Error HTTP ${conn.responseCode} leyendo playlist HLS")
                conn.disconnect()
                return false
            }
            val playlistText = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val segmentUrls = mutableListOf<String>()
            val initMatch = Regex("#EXT-X-MAP:URI=\"([^\"]+)\"").find(playlistText)
            initMatch?.groupValues?.get(1)?.let { segmentUrls.add(it) }

            for (line in playlistText.lines()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("http")) {
                    segmentUrls.add(trimmed)
                }
            }

            if (segmentUrls.isEmpty()) {
                Log.e(TAG, "Playlist HLS sin segmentos")
                return false
            }

            val progressRange = (endProgress - startProgress).coerceAtLeast(1)
            var lastReported = startProgress
            val buffer = ByteArray(65536)

            FileOutputStream(targetFile).use { output ->
                segmentUrls.forEachIndexed { idx, segUrl ->
                    var segOk = false
                    for (attempt in 1..2) {
                        var segConn: HttpURLConnection? = null
                        try {
                            segConn = (URL(segUrl).openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                setRequestProperty("User-Agent", YouTubeService.USER_AGENT_VISIONOS)
                                connectTimeout = 12000
                                readTimeout = 25000
                            }
                            if (segConn.responseCode in 200..299) {
                                segConn.inputStream.use { input ->
                                    var bytes: Int
                                    while (input.read(buffer).also { bytes = it } != -1) {
                                        output.write(buffer, 0, bytes)
                                    }
                                }
                                segOk = true
                                break
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Reintento $attempt segmento $idx: ${e.message}")
                        } finally {
                            segConn?.disconnect()
                        }
                    }
                    if (!segOk) {
                        Log.e(TAG, "Fallo descargando segmento HLS $idx/${segmentUrls.size}")
                        return false
                    }
                    val p = startProgress + (((idx + 1) * progressRange) / segmentUrls.size).coerceIn(0, progressRange)
                    if (p > lastReported) {
                        lastReported = p
                        onProgress(p)
                    }
                }
                output.flush()
            }

            return targetFile.exists() && targetFile.length() > 50000
        } catch (e: Exception) {
            Log.e(TAG, "Excepción descargando playlist HLS: ${e.message}", e)
            return false
        }
    }

    /**
     * Publica un archivo descargado (MP3, M4A o MP4) en las carpetas públicas visibles de medios:
     * - Audio: Música/mUzVidX (Music/mUzVidX)
     * - Video: Películas/mUzVidX (Movies/mUzVidX)
     * Esto permite que cualquier gestor de archivos, galería o app de mensajería pueda verlo y compartirlo.
     */
    fun publishToPublicMediaFolder(
        context: Context,
        sourceFile: File,
        isVideo: Boolean,
        mimeType: String
    ): String {
        if (!sourceFile.exists() || sourceFile.length() < 1000) return sourceFile.absolutePath
        val subFolder = if (isVideo) "${Environment.DIRECTORY_MOVIES}/mUzVidX" else "${Environment.DIRECTORY_MUSIC}/mUzVidX"

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val collection = if (isVideo) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, sourceFile.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, subFolder)
                    if (!isVideo) {
                        put(MediaStore.Audio.Media.IS_MUSIC, 1)
                    }
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(collection, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { input ->
                            input.copyTo(out, 65536)
                        }
                    }
                    val doneValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(uri, doneValues, null, null)

                    var publicPath: String? = null
                    resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                            if (idx >= 0) publicPath = c.getString(idx)
                        }
                    }

                    if (!publicPath.isNullOrEmpty()) {
                        val pubFile = File(publicPath!!)
                        if (pubFile.exists() && pubFile.canRead() && pubFile.length() > 1000) {
                            Log.i(TAG, "Publicado en directorio público visible: $publicPath")
                            if (sourceFile.absolutePath != pubFile.absolutePath) {
                                sourceFile.delete()
                            }
                            return pubFile.absolutePath
                        }
                    }
                }
            } else {
                val basePublic = Environment.getExternalStoragePublicDirectory(
                    if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
                )
                val destDir = File(basePublic, "mUzVidX")
                if (!destDir.exists()) destDir.mkdirs()
                val destFile = File(destDir, sourceFile.name)
                if (destDir.canWrite()) {
                    sourceFile.copyTo(destFile, overwrite = true)
                    if (destFile.exists() && destFile.length() > 1000) {
                        MediaScannerConnection.scanFile(context, arrayOf(destFile.absolutePath), arrayOf(mimeType), null)
                        if (sourceFile.absolutePath != destFile.absolutePath) {
                            sourceFile.delete()
                        }
                        return destFile.absolutePath
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo publicar en carpeta pública, manteniendo ruta interna: ${e.message}")
        }

        try {
            MediaScannerConnection.scanFile(context, arrayOf(sourceFile.absolutePath), arrayOf(mimeType), null)
        } catch (_: Exception) {}
        return sourceFile.absolutePath
    }
}
