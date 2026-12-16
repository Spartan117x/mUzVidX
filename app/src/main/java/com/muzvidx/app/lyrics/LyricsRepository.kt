package com.muzvidx.app.lyrics

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.muzvidx.app.db.DownloadDatabase
import com.muzvidx.app.db.LyricsEntity
import com.muzvidx.app.extractor.YouTubeService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

data class LrcLine(
    val timeMs: Long,
    val text: String
)

data class LyricsResult(
    val videoId: String,
    val source: String,
    val plainLyrics: String,
    val syncedLines: List<LrcLine>,
    val attribution: String = ""
)

object LyricsRepository {

    private const val TAG = "LyricsRepository"
    private const val USER_AGENT = "mUzVidX/1.0.6 (https://github.com/Spartan117x/mUzVidX)"

    suspend fun getLyrics(
        context: Context,
        rawVideoIdOrUrl: String,
        rawTitle: String,
        rawArtist: String,
        durationSec: Long
    ): LyricsResult? = withContext(Dispatchers.IO) {
        val videoId = YouTubeService.cleanVideoId(rawVideoIdOrUrl).ifEmpty { rawVideoIdOrUrl }
        if (videoId.isEmpty()) return@withContext null

        val dao = DownloadDatabase.getInstance(context).downloadDao()

        // 1) Caché local en SQLite (siempre primero, funciona offline y respeta manual)
        dao.getLyrics(videoId)?.let { cached ->
            if (cached.plainLyrics.isNotBlank() || cached.syncedLyrics.isNotBlank()) {
                return@withContext LyricsResult(
                    videoId = cached.videoId,
                    source = cached.source,
                    plainLyrics = cached.plainLyrics,
                    syncedLines = parseLrc(cached.syncedLyrics),
                    attribution = cached.attribution
                )
            }
        }

        // 2) LRCLIB (/api/get y fallback /api/search)
        val (cleanTitle, cleanArtist) = cleanQueryPair(rawTitle, rawArtist)
        val lrclib = fetchFromLrclib(cleanTitle, cleanArtist, durationSec)
        if (lrclib != null) {
            saveIfNotManual(dao, videoId, lrclib)
            return@withContext lrclib
        }

        // 3) YouTube Music (next -> tab Letra -> browse)
        val ytService = YouTubeService()
        val ytm = ytService.getYouTubeMusicLyrics(videoId)
        if (ytm != null && ytm.first.isNotBlank()) {
            val res = LyricsResult(
                videoId = videoId,
                source = "ytmusic",
                plainLyrics = ytm.first,
                syncedLines = emptyList(),
                attribution = ytm.second
            )
            saveIfNotManual(dao, videoId, res)
            return@withContext res
        }

        // 4) Subtítulos del video (captionTracks)
        val captions = ytService.getCaptionLyrics(videoId)
        if (!captions.isNullOrBlank()) {
            val res = LyricsResult(
                videoId = videoId,
                source = "captions",
                plainLyrics = captions,
                syncedLines = emptyList(),
                attribution = "Subtítulos del video"
            )
            saveIfNotManual(dao, videoId, res)
            return@withContext res
        }

        null
    }

    suspend fun saveManualLyrics(
        context: Context,
        rawVideoIdOrUrl: String,
        rawText: String
    ): LyricsResult = withContext(Dispatchers.IO) {
        val videoId = YouTubeService.cleanVideoId(rawVideoIdOrUrl).ifEmpty { rawVideoIdOrUrl }
        val trimmed = rawText.trim()
        val synced = parseLrc(trimmed)
        val plain = if (synced.isNotEmpty()) {
            synced.joinToString("\n") { it.text }
        } else {
            trimmed
        }
        val entity = LyricsEntity(
            videoId = videoId,
            source = "manual",
            plainLyrics = plain,
            syncedLyrics = if (synced.isNotEmpty()) trimmed else "",
            attribution = "Letra agregada manualmente",
            updatedAt = System.currentTimeMillis()
        )
        DownloadDatabase.getInstance(context).downloadDao().saveLyrics(entity)
        LyricsResult(
            videoId = videoId,
            source = "manual",
            plainLyrics = plain,
            syncedLines = synced,
            attribution = entity.attribution
        )
    }

    private fun saveIfNotManual(
        dao: com.muzvidx.app.db.DownloadDao,
        videoId: String,
        result: LyricsResult
    ) {
        val existing = dao.getLyrics(videoId)
        if (existing?.source == "manual") return
        val syncedRaw = if (result.syncedLines.isNotEmpty()) {
            result.syncedLines.joinToString("\n") { line ->
                val min = (line.timeMs / 60000)
                val sec = (line.timeMs % 60000) / 1000
                val cs = (line.timeMs % 1000) / 10
                "[%02d:%02d.%02d]%s".format(min, sec, cs, line.text)
            }
        } else {
            ""
        }
        dao.saveLyrics(
            LyricsEntity(
                videoId = videoId,
                source = result.source,
                plainLyrics = result.plainLyrics,
                syncedLyrics = syncedRaw,
                attribution = result.attribution,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    private fun fetchFromLrclib(
        title: String,
        artist: String,
        durationSec: Long
    ): LyricsResult? {
        if (title.isBlank()) return null
        try {
            val encTitle = URLEncoder.encode(title, "UTF-8")
            val encArtist = URLEncoder.encode(artist, "UTF-8")
            val urlBuilder = StringBuilder("https://lrclib.net/api/get?track_name=$encTitle")
            if (artist.isNotBlank()) urlBuilder.append("&artist_name=$encArtist")
            if (durationSec > 0) urlBuilder.append("&duration=$durationSec")

            val getBody = httpGet(urlBuilder.toString())
            if (getBody != null) {
                val obj = Gson().fromJson(getBody, JsonObject::class.java)
                parseLrclibObject(obj)?.let { return it }
            }

            // Fallback /api/search
            val query = if (artist.isNotBlank()) "$artist $title" else title
            val searchBody = httpGet("https://lrclib.net/api/search?q=${URLEncoder.encode(query, "UTF-8")}")
                ?: return null
            val arr = Gson().fromJson(searchBody, JsonArray::class.java) ?: return null
            if (arr.size() == 0) return null

            var bestObj: JsonObject? = null
            var bestScore = Int.MIN_VALUE

            for (el in arr) {
                val obj = el.asJsonObject ?: continue
                val synced = obj.get("syncedLyrics")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                val plain = obj.get("plainLyrics")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                if (synced.isBlank() && plain.isBlank()) continue

                val candDur = obj.get("duration")?.takeIf { !it.isJsonNull }?.asDouble?.toLong() ?: 0L
                val durDiff = if (durationSec > 0 && candDur > 0) abs(candDur - durationSec) else 0L
                if (durationSec > 0 && candDur > 0 && durDiff > 18L) continue

                var score = 0
                if (synced.isNotBlank()) score += 50
                if (durDiff in 0..4) score += 30 else if (durDiff <= 10) score += 15
                val candTrack = obj.get("trackName")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                if (candTrack.equals(title, ignoreCase = true)) score += 25
                if (score > bestScore) {
                    bestScore = score
                    bestObj = obj
                }
            }
            return bestObj?.let { parseLrclibObject(it) }
        } catch (e: Exception) {
            Log.w(TAG, "LRCLIB error: ${e.message}")
            return null
        }
    }

    private fun parseLrclibObject(obj: JsonObject?): LyricsResult? {
        if (obj == null) return null
        val syncedRaw = obj.get("syncedLyrics")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        val plainRaw = obj.get("plainLyrics")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (syncedRaw.isBlank() && plainRaw.isBlank()) return null

        val synced = parseLrc(syncedRaw)
        val plain = if (plainRaw.isNotBlank()) {
            plainRaw
        } else {
            synced.joinToString("\n") { it.text }
        }
        return LyricsResult(
            videoId = "",
            source = "lrclib",
            plainLyrics = plain,
            syncedLines = synced,
            attribution = "LRCLIB"
        )
    }

    private fun httpGet(urlString: String): String? {
        return try {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun cleanQueryPair(rawTitle: String, rawArtist: String): Pair<String, String> {
        var title = rawTitle
        var artist = rawArtist
            .replace(Regex("(?i)\\s*-\\s*topic$"), "")
            .replace(Regex("(?i)\\bvevo\\b"), "")
            .trim()

        // Quitar corchetes y paréntesis de ruido
        val noiseRegex = Regex(
            "(?i)\\s*[\\[(][^\\])]*(slowed|sped\\s*up|reverb|official\\s*(video|audio|music\\s*video|lyric)|" +
                "lyrics?|letra|hd|4k|8k|visualizer|remaster(ed)?|live|en\\s*vivo|explicit|audio)[^\\])]*[\\])]"
        )
        title = title.replace(noiseRegex, " ")
        title = title.replace(Regex("\\s*\\[[^]]*]"), " ")
        title = title.replace(
            Regex("(?i)\\b(official\\s*(video|audio)|lyrics?|hd|4k|slowed\\s*\\+?\\s*reverb|sped\\s*up)\\b"),
            " "
        )
        title = title.replace(Regex("\\s+"), " ").trim(' ', '-', '|', '/')

        if (title.contains(" - ")) {
            val parts = title.split(" - ", limit = 2)
            if (artist.isBlank() || artist.equals("Oficial", true) || artist.equals("Artista", true)) {
                artist = parts[0].trim()
                title = parts[1].trim()
            } else if (parts[0].trim().equals(artist, ignoreCase = true)) {
                title = parts[1].trim()
            }
        }
        return Pair(title, artist)
    }

    fun parseLrc(lrc: String): List<LrcLine> {
        if (lrc.isBlank()) return emptyList()
        val regex = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?]")
        val lines = mutableListOf<LrcLine>()
        for (rawLine in lrc.lines()) {
            val matches = regex.findAll(rawLine).toList()
            if (matches.isEmpty()) continue
            val text = rawLine.replace(regex, "").trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val fracStr = m.groupValues[3]
                val ms = when (fracStr.length) {
                    0 -> 0L
                    1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                    else -> fracStr.take(3).toLongOrNull() ?: 0L
                }
                lines.add(LrcLine(min * 60_000L + sec * 1000L + ms, text))
            }
        }
        return lines.sortedBy { it.timeMs }
    }
}
