package com.muzvidx.app.cast

import android.content.Context
import android.net.Uri
import android.util.Log
import android.widget.Toast
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.common.images.WebImage
import com.muzvidx.app.extractor.YouTubeService
import com.muzvidx.app.model.ResultType
import com.muzvidx.app.model.SearchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * Gestor de transmisión Chromecast / Google Cast para mUzVidX.
 * Soporta tanto pistas en línea como archivos locales (MP3/M4A/MP4) mediante un servidor HTTP
 * local embebido en la red Wi-Fi.
 */
object CastManager {

    private const val TAG = "CastManager"
    private const val LOCAL_PORT = 8765

    private var castContext: CastContext? = null
    private var sessionListenerRegistered = false
    private val scope = CoroutineScope(Dispatchers.Main)

    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    @Volatile
    private var currentHostedPath: String? = null
    @Volatile
    private var currentHostedMime: String = "audio/mpeg"
    private var appContext: Context? = null

    var onCastSessionChanged: ((Boolean) -> Unit)? = null
    var onSessionStartedRequestCast: (() -> Unit)? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        if (castContext != null) return
        try {
            castContext = CastContext.getSharedInstance(context.applicationContext)
            if (!sessionListenerRegistered) {
                sessionListenerRegistered = true
                castContext?.sessionManager?.addSessionManagerListener(
                    object : SessionManagerListener<CastSession> {
                        override fun onSessionStarting(session: CastSession) {}
                        override fun onSessionStarted(session: CastSession, sessionId: String) {
                            onCastSessionChanged?.invoke(true)
                            onSessionStartedRequestCast?.invoke()
                        }
                        override fun onSessionStartFailed(session: CastSession, error: Int) {
                            onCastSessionChanged?.invoke(false)
                        }
                        override fun onSessionEnding(session: CastSession) {}
                        override fun onSessionEnded(session: CastSession, error: Int) {
                            onCastSessionChanged?.invoke(false)
                        }
                        override fun onSessionResuming(session: CastSession, sessionId: String) {}
                        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
                            onCastSessionChanged?.invoke(true)
                        }
                        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
                        override fun onSessionSuspended(session: CastSession, reason: Int) {}
                    },
                    CastSession::class.java
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "CastContext no disponible en este dispositivo: ${e.message}")
        }
    }

    fun getCurrentSession(): CastSession? {
        return try {
            castContext?.sessionManager?.currentCastSession
        } catch (_: Exception) {
            null
        }
    }

    fun isCasting(): Boolean = getCurrentSession()?.isConnected == true

    fun isRemotePlaying(): Boolean {
        return getCurrentSession()?.remoteMediaClient?.isPlaying == true
    }

    fun getRemotePositionMs(): Long {
        return getCurrentSession()?.remoteMediaClient?.approximateStreamPosition ?: 0L
    }

    fun getRemoteDurationMs(): Long {
        return getCurrentSession()?.remoteMediaClient?.streamDuration ?: 0L
    }

    fun togglePlayPause() {
        val rmc = getCurrentSession()?.remoteMediaClient ?: return
        if (rmc.isPlaying) rmc.pause() else rmc.play()
    }

    fun seekTo(posMs: Long) {
        getCurrentSession()?.remoteMediaClient?.seek(posMs)
    }

    fun castTrack(context: Context, track: SearchResult, startPosMs: Long = 0L) {
        init(context)
        val session = getCurrentSession()
        if (session == null || !session.isConnected) {
            Toast.makeText(context, "Selecciona un dispositivo Chromecast primero", Toast.LENGTH_SHORT).show()
            return
        }

        val rawUrl = if (track.type == ResultType.VIDEO) {
            track.videoUrl.ifEmpty { track.audioUrl }
        } else {
            track.audioUrl.ifEmpty { track.videoUrl }
        }

        scope.launch {
            val isLocal = rawUrl.startsWith("/") || rawUrl.startsWith("file://") || rawUrl.startsWith("content://")
            val isVideo = track.type == ResultType.VIDEO || rawUrl.endsWith(".mp4", ignoreCase = true)

            val castUrl: String? = if (isLocal) {
                val mime = when {
                    isVideo -> "video/mp4"
                    rawUrl.endsWith(".mp3", ignoreCase = true) -> "audio/mpeg"
                    else -> "audio/mp4"
                }
                startLocalHttpServer(rawUrl.removePrefix("file://"), mime)
            } else if (rawUrl.contains("youtube.com") || rawUrl.contains("youtu.be") || rawUrl.startsWith("yt_") || rawUrl.length == 11) {
                withContext(Dispatchers.IO) {
                    val vid = YouTubeService.cleanVideoId(rawUrl)
                    YouTubeService().resolveStreamUrl(vid, isAudioOnly = false)
                }
            } else {
                rawUrl
            }

            if (castUrl.isNullOrEmpty()) {
                Toast.makeText(context, "No se pudo preparar el stream para Chromecast", Toast.LENGTH_SHORT).show()
                return@launch
            }

            val contentType = when {
                castUrl.contains(".m3u8", ignoreCase = true) -> "application/x-mpegURL"
                isVideo -> "video/mp4"
                castUrl.contains(".mp3", ignoreCase = true) || rawUrl.endsWith(".mp3", ignoreCase = true) -> "audio/mpeg"
                else -> "video/mp4"
            }

            val metaType = if (isVideo) MediaMetadata.MEDIA_TYPE_MOVIE else MediaMetadata.MEDIA_TYPE_MUSIC_TRACK
            val metadata = MediaMetadata(metaType).apply {
                putString(MediaMetadata.KEY_TITLE, track.title)
                putString(MediaMetadata.KEY_SUBTITLE, track.artist)
                if (track.thumbUrl.isNotEmpty()) {
                    addImage(WebImage(Uri.parse(track.thumbUrl)))
                }
            }

            val mediaInfo = MediaInfo.Builder(castUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(contentType)
                .setMetadata(metadata)
                .build()

            val loadRequest = MediaLoadRequestData.Builder()
                .setMediaInfo(mediaInfo)
                .setAutoplay(true)
                .setCurrentTime(startPosMs)
                .build()

            session.remoteMediaClient?.load(loadRequest)
            Toast.makeText(context, "Transmitiendo \"${track.title}\" en TV", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startLocalHttpServer(pathOrUri: String, mimeType: String): String? {
        val ip = getLocalWifiIpAddress() ?: return null
        currentHostedPath = pathOrUri
        currentHostedMime = mimeType

        if (serverSocket == null || serverSocket?.isClosed == true) {
            try {
                serverSocket = ServerSocket(LOCAL_PORT)
                serverThread = Thread {
                    while (serverSocket?.isClosed == false) {
                        try {
                            val client = serverSocket?.accept() ?: break
                            Thread { handleHttpClient(client) }.start()
                        } catch (_: Exception) {
                            break
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "No se pudo iniciar servidor HTTP local para Cast: ${e.message}")
                return null
            }
        }

        val ext = when {
            mimeType == "video/mp4" -> "mp4"
            mimeType == "audio/mpeg" -> "mp3"
            else -> "m4a"
        }
        return "http://$ip:$LOCAL_PORT/media.$ext"
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.use { s ->
                val reader = s.getInputStream().bufferedReader()
                var rangeHeader: String? = null
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (line.isNullOrEmpty()) break
                    if (line!!.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line!!.substringAfter(":").trim()
                    }
                }

                val path = currentHostedPath ?: return
                val ctx = appContext ?: return
                val totalLength: Long
                val inputStream: InputStream

                if (path.startsWith("content://")) {
                    val uri = Uri.parse(path)
                    val afd = ctx.contentResolver.openAssetFileDescriptor(uri, "r") ?: return
                    totalLength = afd.length
                    inputStream = afd.createInputStream()
                } else {
                    val f = File(path)
                    if (!f.exists()) return
                    totalLength = f.length()
                    inputStream = f.inputStream()
                }

                var startByte = 0L
                var endByte = if (totalLength > 0) totalLength - 1 else 0L
                var isPartial = false

                if (!rangeHeader.isNullOrEmpty() && rangeHeader!!.startsWith("bytes=")) {
                    isPartial = true
                    val spec = rangeHeader!!.removePrefix("bytes=").trim()
                    val parts = spec.split("-")
                    startByte = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                    endByte = parts.getOrNull(1)?.toLongOrNull() ?: endByte
                }

                val contentLen = if (totalLength > 0) (endByte - startByte + 1).coerceAtLeast(0L) else -1L
                val out = s.getOutputStream()
                val headers = buildString {
                    append(if (isPartial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                    append("Content-Type: $currentHostedMime\r\n")
                    append("Accept-Ranges: bytes\r\n")
                    if (contentLen >= 0) append("Content-Length: $contentLen\r\n")
                    if (isPartial && totalLength > 0) {
                        append("Content-Range: bytes $startByte-$endByte/$totalLength\r\n")
                    }
                    append("Connection: close\r\n\r\n")
                }
                out.write(headers.toByteArray())

                inputStream.use { inp ->
                    if (startByte > 0) inp.skip(startByte)
                    val buf = ByteArray(65536)
                    var remaining = if (contentLen >= 0) contentLen else Long.MAX_VALUE
                    while (remaining > 0) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val n = inp.read(buf, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                }
                out.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error sirviendo media a Chromecast: ${e.message}")
        }
    }

    private fun getLocalWifiIpAddress(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrEmpty() && !ip.startsWith("127.")) {
                            return ip
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return null
    }
}
