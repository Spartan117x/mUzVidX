package com.muzvidx.app.extractor

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.muzvidx.app.model.ResultType
import com.muzvidx.app.model.SearchMode
import com.muzvidx.app.model.SearchResult
import com.muzvidx.app.model.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class VideoFormatOption(
    val itag: Int,
    val qualityLabel: String,     // e.g. "1080p", "720p", "480p", "360p", "240p"
    val videoUrl: String,
    val audioUrl: String? = null,
    val sizeBytes: Long = 0L,
    val isProgressive: Boolean = false
)

data class VideoStreamsBundle(
    val videoId: String,
    val hlsManifestUrl: String?,
    val audioUrl: String?,
    val formats: List<VideoFormatOption>,
    val defaultStreamUrl: String
)

data class HlsStreamsInfo(
    val audioPlaylistUrl: String?,
    val videoPlaylistsByQuality: Map<String, String>
)

data class SearchPage(
    val results: List<SearchResult>,
    val continuation: String?
)

class YouTubeService {

    companion object {
        private const val TAG = "YouTubeService"
        private const val MUSIC_SEARCH_URL = "https://music.youtube.com/youtubei/v1/search"
        private const val WEB_SEARCH_URL = "https://www.youtube.com/youtubei/v1/search"
        private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player"
        private const val USER_AGENT_WEB =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private const val USER_AGENT_IOS =
            "com.google.ios.youtube/20.11.6 (iPhone10,4; U; CPU iOS 16_7_7 like Mac OS X)"
        private const val USER_AGENT_ANDROID =
            "com.google.android.youtube/21.03.36(Linux; U; Android 16; en_US; SM-S908E Build/TP1A.220624.014) gzip"
        const val USER_AGENT_VISIONOS =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"

        @Volatile
        private var cachedVisitorData: String? = null
        private var visitorDataExpiryMs: Long = 0L

        // Params oficiales de YouTube Music
        private const val PARAMS_MUSIC_SONGS = "EgWKAQIIAWoQEAMQBBAJEAoQBRAREBAQFQ%3D%3D"
        private const val PARAMS_MUSIC_VIDEOS = "EgWKAQIQAWoQEAMQBBAJEAoQBRAREBAQFQ%3D%3D"

        private val FAN_BLACKLIST = listOf(
            "lyrics", "lyric", "letra", "letras",
            "subtitulad", "subtitulado", "subtitulada", "sub. español", "sub espanol", "sub esp", "sub eng",
            "traducida", "traducido", "traducción", "traduccion", "tradução", "traducao",
            "legendado", "legendada", "legendas", "clipe legendado",
            "karaoke", "instrumental", "acapella", "a capella", "backing track",
            "cover", "tributo", "tribute", "parodia", "parody",
            "reacción", "reaccion", "reaction",
            "tutorial", "how to play", "guitar lesson", "piano tutorial", "drum cover", "drumless",
            "slowed", "reverb", "nightcore", "bass boosted", "8d audio", "sped up",
            "status", "whatsapp status", "tiktok", "short", "shorts",
            "making of", "behind the scenes", "detrás de cámaras", "detras de camaras", "teaser"
        )

        private val LIVE_KEYWORDS = listOf(
            "live", "en vivo", "en directo", "ao vivo", "concierto", "festival",
            "glastonbury", "tour", "acoustic session", "tiny desk"
        )

        private val MAJOR_LABELS = listOf(
            "warner", "sony music", "universal music", "atlantic records", "spinnin",
            "hybe", "smtown", "jyp", "interscope", "columbia", "rca", "def jam",
            "capitol records", "epic records", "republic records", "virgin records",
            "fueled by ramen", "ultra records"
        )

        fun cleanVideoId(rawUrlOrId: String): String {
            var s = rawUrlOrId.trim()
            if (s.contains("v=")) {
                s = s.substringAfter("v=").substringBefore("&")
            } else if (s.contains("youtu.be/")) {
                s = s.substringAfter("youtu.be/").substringBefore("?").substringBefore("&")
            } else if (s.contains("/shorts/")) {
                s = s.substringAfter("/shorts/").substringBefore("?").substringBefore("&")
            } else if (s.contains("/embed/")) {
                s = s.substringAfter("/embed/").substringBefore("?").substringBefore("&")
            }
            return s.removePrefix("yt_").removePrefix("yt_vid_")
        }
    }

    suspend fun search(query: String, mode: SearchMode, limit: Int = 60): List<SearchResult> =
        searchPaginated(query, mode, continuation = null, targetMinResults = limit).results

    /**
     * Búsqueda paginada en catálogo completo: obtiene múltiples páginas automáticamente
     * en la búsqueda inicial (~60+ resultados) y entrega token de continuación para seguir
     * cargando toda la discografía del artista al hacer scroll.
     */
    suspend fun searchPaginated(
        query: String,
        mode: SearchMode,
        continuation: String? = null,
        targetMinResults: Int = 60
    ): SearchPage =
        withContext(Dispatchers.IO) {
            try {
                when (mode) {
                    SearchMode.LIBRARY -> searchYouTubeMusicPaginated(query, isVideoFilter = false, continuation, targetMinResults)
                    SearchMode.VIDEOS -> searchYouTubeMusicPaginated(query, isVideoFilter = true, continuation, targetMinResults)
                    SearchMode.FREE -> searchYouTubeWebPaginated(query, continuation, targetMinResults)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Search failed for mode $mode", e)
                SearchPage(emptyList(), null)
            }
        }

    private fun extractMusicContinuation(container: JsonObject?): String? {
        val conts = container?.getAsJsonArray("continuations") ?: return null
        for (c in conts) {
            val token = c.asJsonObject.getAsJsonObject("nextContinuationData")?.get("continuation")?.asString
            if (!token.isNullOrEmpty()) return token
        }
        return null
    }

    private fun searchYouTubeMusicPaginated(
        query: String,
        isVideoFilter: Boolean,
        continuation: String?,
        targetMinResults: Int
    ): SearchPage {
        val results = mutableListOf<SearchResult>()
        val seenIds = mutableSetOf<String>()
        var nextCont: String? = null

        if (continuation == null) {
            val filterParam = if (isVideoFilter) PARAMS_MUSIC_VIDEOS else PARAMS_MUSIC_SONGS
            val payload = """
                {
                    "query": "${jsonEscape(query)}",
                    "params": "$filterParam",
                    "context": {
                        "client": {
                            "clientName": "WEB_REMIX",
                            "clientVersion": "1.20240101.01.00",
                            "hl": "es",
                            "gl": "US"
                        }
                    }
                }
            """.trimIndent()

            val json = post(MUSIC_SEARCH_URL, payload, USER_AGENT_WEB) ?: return SearchPage(emptyList(), null)

            try {
                val tabs = json.getAsJsonObject("contents")
                    ?.getAsJsonObject("tabbedSearchResultsRenderer")
                    ?.getAsJsonArray("tabs") ?: return SearchPage(emptyList(), null)

                if (tabs.size() == 0) return SearchPage(emptyList(), null)

                val sections = tabs.get(0).asJsonObject
                    .getAsJsonObject("tabRenderer")
                    ?.getAsJsonObject("content")
                    ?.getAsJsonObject("sectionListRenderer")
                    ?.getAsJsonArray("contents") ?: return SearchPage(emptyList(), null)

                for (secElement in sections) {
                    val sec = secElement.asJsonObject

                    val shelf = sec.getAsJsonObject("musicShelfRenderer")
                    if (shelf != null) {
                        val items = shelf.getAsJsonArray("contents")
                        if (items != null) {
                            parseMusicShelfItems(items, isVideoFilter, results, seenIds)
                        }
                        if (nextCont == null) {
                            nextCont = extractMusicContinuation(shelf)
                        }
                    }

                    if (!isVideoFilter) {
                        val card = sec.getAsJsonObject("musicCardShelfRenderer")
                        if (card != null) {
                            val titleRuns = card.getAsJsonObject("title")?.getAsJsonArray("runs")
                            val title = runsToText(titleRuns)
                            val subtitleRuns = card.getAsJsonObject("subtitle")?.getAsJsonArray("runs")
                            val subtitle = runsToText(subtitleRuns)
                            var videoId = ""

                            if (titleRuns != null && titleRuns.size() > 0) {
                                videoId = titleRuns.get(0).asJsonObject
                                    .getAsJsonObject("navigationEndpoint")
                                    ?.getAsJsonObject("watchEndpoint")
                                    ?.get("videoId")?.asString ?: ""
                            }

                            val thumb = extractThumb(
                                card.getAsJsonObject("thumbnail")
                                    ?.getAsJsonObject("musicThumbnailRenderer")
                                    ?.getAsJsonObject("thumbnail")
                                    ?.getAsJsonArray("thumbnails"),
                                videoId
                            )

                            if (videoId.isNotEmpty() && title.isNotEmpty() && seenIds.add(videoId)) {
                                results.add(
                                    0,
                                    SearchResult(
                                        id = "yt_$videoId",
                                        title = title,
                                        artist = subtitle.ifEmpty { "Canal Oficial" },
                                        source = Source.YOUTUBE,
                                        type = ResultType.TRACK,
                                        durationSec = 0,
                                        thumbUrl = thumb,
                                        audioUrl = "https://www.youtube.com/watch?v=$videoId",
                                        videoUrl = "https://www.youtube.com/watch?v=$videoId",
                                        isOfficial = true,
                                        officialChannel = subtitle,
                                        isCommunity = false
                                    )
                                )
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing YouTube Music results", e)
            }

            // Cargar páginas adicionales automáticamente hasta alcanzar targetMinResults (~60 canciones)
            var extraPages = 0
            while (nextCont != null && results.size < targetMinResults && extraPages < 3) {
                val nextPage = fetchYouTubeMusicContinuation(nextCont!!, isVideoFilter, seenIds)
                if (nextPage.results.isEmpty()) break
                results.addAll(nextPage.results)
                nextCont = nextPage.continuation
                extraPages++
            }
        } else {
            val nextPage = fetchYouTubeMusicContinuation(continuation, isVideoFilter, seenIds)
            results.addAll(nextPage.results)
            nextCont = nextPage.continuation
        }

        return SearchPage(results, nextCont)
    }

    private fun fetchYouTubeMusicContinuation(
        token: String,
        isVideoFilter: Boolean,
        seenIds: MutableSet<String>
    ): SearchPage {
        val payload = """
            {
                "context": {
                    "client": {
                        "clientName": "WEB_REMIX",
                        "clientVersion": "1.20240101.01.00",
                        "hl": "es",
                        "gl": "US"
                    }
                }
            }
        """.trimIndent()
        val encodedToken = java.net.URLEncoder.encode(token, "UTF-8")
        val url = "$MUSIC_SEARCH_URL?continuation=$encodedToken&type=next"
        val json = post(url, payload, USER_AGENT_WEB) ?: return SearchPage(emptyList(), null)

        val results = mutableListOf<SearchResult>()
        var nextCont: String? = null
        try {
            val shelfCont = json.getAsJsonObject("continuationContents")
                ?.getAsJsonObject("musicShelfContinuation")
            if (shelfCont != null) {
                val items = shelfCont.getAsJsonArray("contents")
                if (items != null) {
                    parseMusicShelfItems(items, isVideoFilter, results, seenIds)
                }
                nextCont = extractMusicContinuation(shelfCont)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error parsing YouTube Music continuation: ${e.message}")
        }
        return SearchPage(results, nextCont)
    }

    private fun parseMusicShelfItems(
        items: JsonArray,
        isVideoFilter: Boolean,
        results: MutableList<SearchResult>,
        seenIds: MutableSet<String>
    ) {
        for (itemElement in items) {
            val item = itemElement.asJsonObject.getAsJsonObject("musicResponsiveListItemRenderer")
                ?: continue

            val cols = item.getAsJsonArray("flexColumns") ?: continue
            if (cols.size() == 0) continue

            val titleRuns = cols.get(0).asJsonObject
                .getAsJsonObject("musicResponsiveListItemFlexColumnRenderer")
                ?.getAsJsonObject("text")
                ?.getAsJsonArray("runs")
            val title = runsToText(titleRuns)

            var artist = ""
            var durationSec = 0L

            if (cols.size() > 1) {
                val infoRuns = cols.get(1).asJsonObject
                    .getAsJsonObject("musicResponsiveListItemFlexColumnRenderer")
                    ?.getAsJsonObject("text")
                    ?.getAsJsonArray("runs")

                if (infoRuns != null && infoRuns.size() > 0) {
                    for (r in infoRuns) {
                        val t = r.asJsonObject.get("text")?.asString?.trim() ?: ""
                        if (t.isEmpty() || t == "•" || t == "·" || t == "|") continue
                        if (t.contains(":") && t.length in 3..8) {
                            durationSec = parseDuration(t)
                            continue
                        }
                        val lower = t.lowercase()
                        if (lower == "canción" || lower == "song" || lower == "video" ||
                            lower == "pista" || lower == "track" || lower == "álbum" || lower == "album" ||
                            lower.contains("visualizaciones") || lower.contains("views") ||
                            lower.contains("reproducciones")) {
                            continue
                        }
                        if (artist.isEmpty()) {
                            artist = t
                        }
                    }
                }
            }

            val isItemOfficial = if (!isVideoFilter) {
                true
            } else {
                var mvt = ""
                try {
                    if (titleRuns != null) {
                        for (r in titleRuns) {
                            val type = r.asJsonObject.getAsJsonObject("navigationEndpoint")
                                ?.getAsJsonObject("watchEndpoint")
                                ?.getAsJsonObject("watchEndpointMusicSupportedConfigs")
                                ?.getAsJsonObject("watchEndpointMusicConfig")
                                ?.get("musicVideoType")?.asString ?: ""
                            if (type.isNotEmpty()) {
                                mvt = type
                                break
                            }
                        }
                    }
                } catch (_: Exception) {}

                if (mvt.isEmpty()) {
                    try {
                        mvt = item.getAsJsonObject("overlay")
                            ?.getAsJsonObject("musicItemThumbnailOverlayRenderer")
                            ?.getAsJsonObject("content")
                            ?.getAsJsonObject("musicPlayButtonRenderer")
                            ?.getAsJsonObject("playNavigationEndpoint")
                            ?.getAsJsonObject("watchEndpoint")
                            ?.getAsJsonObject("watchEndpointMusicSupportedConfigs")
                            ?.getAsJsonObject("watchEndpointMusicConfig")
                            ?.get("musicVideoType")?.asString ?: ""
                    } catch (_: Exception) {}
                }

                var pageType = ""
                if (cols.size() > 1) {
                    val infoRuns = cols.get(1).asJsonObject
                        .getAsJsonObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.getAsJsonObject("text")
                        ?.getAsJsonArray("runs")
                    if (infoRuns != null) {
                        for (r in infoRuns) {
                            val pt = r.asJsonObject
                                .getAsJsonObject("navigationEndpoint")
                                ?.getAsJsonObject("browseEndpoint")
                                ?.getAsJsonObject("browseEndpointContextSupportedConfigs")
                                ?.getAsJsonObject("browseEndpointContextMusicConfig")
                                ?.get("pageType")?.asString ?: ""
                            if (pt.isNotEmpty()) {
                                pageType = pt
                                break
                            }
                        }
                    }
                }

                val isOmv = mvt.contains("OMV", ignoreCase = true) || mvt.contains("OFFICIAL", ignoreCase = true)
                val isArtist = pageType.contains("ARTIST", ignoreCase = true)
                val isUgc = mvt.contains("UGC", ignoreCase = true) || pageType.contains("USER_CHANNEL", ignoreCase = true)

                (isOmv || isArtist) && !isUgc
            }

            if (artist.isEmpty()) {
                artist = if (isItemOfficial) "Canal Oficial" else "YouTube"
            }

            var videoId = item.getAsJsonObject("playlistItemData")
                ?.get("videoId")?.asString ?: ""

            if (videoId.isEmpty()) {
                videoId = item.getAsJsonObject("overlay")
                    ?.getAsJsonObject("musicItemThumbnailOverlayRenderer")
                    ?.getAsJsonObject("content")
                    ?.getAsJsonObject("musicPlayButtonRenderer")
                    ?.getAsJsonObject("playNavigationEndpoint")
                    ?.getAsJsonObject("watchEndpoint")
                    ?.get("videoId")?.asString ?: ""
            }

            val thumb = extractThumb(
                item.getAsJsonObject("thumbnail")
                    ?.getAsJsonObject("musicThumbnailRenderer")
                    ?.getAsJsonObject("thumbnail")
                    ?.getAsJsonArray("thumbnails"),
                videoId
            )

            if (videoId.isNotEmpty() && title.isNotEmpty() && seenIds.add(videoId)) {
                results.add(
                    SearchResult(
                        id = "yt_$videoId",
                        title = title,
                        artist = artist,
                        source = Source.YOUTUBE,
                        type = if (isVideoFilter) ResultType.VIDEO else ResultType.TRACK,
                        durationSec = durationSec,
                        thumbUrl = thumb,
                        audioUrl = "https://www.youtube.com/watch?v=$videoId",
                        videoUrl = "https://www.youtube.com/watch?v=$videoId",
                        isOfficial = isItemOfficial,
                        officialChannel = artist,
                        isCommunity = !isItemOfficial
                    )
                )
            }
        }
    }

    /**
     * Búsqueda en YouTube Web Normal (Modo Libre) con paginación
     */
    fun searchYouTubeWeb(query: String, limit: Int = 60): List<SearchResult> =
        searchYouTubeWebPaginated(query, continuation = null, targetMinResults = limit).results

    fun searchYouTubeWebPaginated(
        query: String,
        continuation: String? = null,
        targetMinResults: Int = 60
    ): SearchPage {
        val results = mutableListOf<SearchResult>()
        val seenIds = mutableSetOf<String>()
        var nextCont = continuation
        var pages = 0
        val maxPages = if (continuation == null) 3 else 1

        while ((pages == 0 || (nextCont != null && results.size < targetMinResults)) && pages < maxPages) {
            val payload = if (nextCont == null) {
                """
                {
                    "query": "${jsonEscape(query)}",
                    "context": {
                        "client": {
                            "clientName": "WEB",
                            "clientVersion": "2.20240101.01.00",
                            "hl": "es",
                            "gl": "US"
                        }
                    }
                }
                """.trimIndent()
            } else {
                """
                {
                    "continuation": "${jsonEscape(nextCont!!)}",
                    "context": {
                        "client": {
                            "clientName": "WEB",
                            "clientVersion": "2.20240101.01.00",
                            "hl": "es",
                            "gl": "US"
                        }
                    }
                }
                """.trimIndent()
            }

            val json = post(WEB_SEARCH_URL, payload, USER_AGENT_WEB) ?: break
            var foundToken: String? = null

            try {
                val sections = if (nextCont == null) {
                    json.getAsJsonObject("contents")
                        ?.getAsJsonObject("twoColumnSearchResultsRenderer")
                        ?.getAsJsonObject("primaryContents")
                        ?.getAsJsonObject("sectionListRenderer")
                        ?.getAsJsonArray("contents")
                } else {
                    json.getAsJsonArray("onResponseReceivedCommands")
                        ?.get(0)?.asJsonObject
                        ?.getAsJsonObject("appendContinuationItemsAction")
                        ?.getAsJsonArray("continuationItems")
                } ?: break

                for (secElement in sections) {
                    val secObj = secElement.asJsonObject
                    val contRenderer = secObj.getAsJsonObject("continuationItemRenderer")
                    if (contRenderer != null) {
                        val t = contRenderer.getAsJsonObject("continuationEndpoint")
                            ?.getAsJsonObject("continuationCommand")
                            ?.get("token")?.asString
                        if (!t.isNullOrEmpty()) foundToken = t
                        continue
                    }

                    val itemSec = secObj.getAsJsonObject("itemSectionRenderer") ?: continue
                    val items = itemSec.getAsJsonArray("contents") ?: continue

                    for (itemElement in items) {
                        val vr = itemElement.asJsonObject.getAsJsonObject("videoRenderer") ?: continue
                        val videoId = vr.get("videoId")?.asString ?: continue
                        if (!seenIds.add(videoId)) continue

                        val title = runsToText(vr.getAsJsonObject("title")?.getAsJsonArray("runs"))
                        val channel = runsToText(vr.getAsJsonObject("ownerText")?.getAsJsonArray("runs"))
                        val durText = vr.getAsJsonObject("lengthText")?.get("simpleText")?.asString ?: "0:00"
                        val durationSec = parseDuration(durText)

                        val thumb = extractThumb(
                            vr.getAsJsonObject("thumbnail")?.getAsJsonArray("thumbnails"),
                            videoId
                        )

                        var isVerified = false
                        val badges = vr.getAsJsonArray("ownerBadges")
                        if (badges != null) {
                            for (b in badges) {
                                val mb = b.asJsonObject.getAsJsonObject("metadataBadgeRenderer") ?: continue
                                val style = mb.get("style")?.asString ?: ""
                                val iconType = mb.getAsJsonObject("icon")?.get("iconType")?.asString ?: ""
                                if (style.contains("VERIFIED", ignoreCase = true) ||
                                    iconType.contains("OFFICIAL", ignoreCase = true) ||
                                    iconType.contains("VERIFIED", ignoreCase = true)
                                ) {
                                    isVerified = true
                                    break
                                }
                            }
                        }

                        results.add(
                            SearchResult(
                                id = "yt_$videoId",
                                title = title,
                                artist = channel.ifEmpty { "YouTube" },
                                source = Source.YOUTUBE,
                                type = ResultType.VIDEO,
                                durationSec = durationSec,
                                thumbUrl = thumb,
                                audioUrl = "https://www.youtube.com/watch?v=$videoId",
                                videoUrl = "https://www.youtube.com/watch?v=$videoId",
                                isOfficial = isVerified,
                                officialChannel = channel,
                                isCommunity = !isVerified
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error parsing YouTube Web results", e)
                break
            }

            nextCont = foundToken
            pages++
            if (nextCont == null) break
        }

        return SearchPage(results, nextCont)
    }

    /**
     * Resuelve el videoclip oficial real (no la carátula fija) a partir del título, artista y duración.
     * Aplica validación estricta y algoritmo de scoring para seleccionar el videoclip oficial auténtico,
     * descartando estrictamente videos de fans, letras/lyrics, subtitulados, covers, karaokes o canales ajenos.
     * Si ningún candidato pasa la verificación, devuelve null para que el llamador use la canción exacta.
     */
    suspend fun findOfficialVideo(title: String, artist: String, durationSec: Long = 0L): SearchResult? =
        withContext(Dispatchers.IO) {
            try {
                val cleanTitle = cleanTargetTitle(title)
                val cleanArtist = cleanTargetArtist(artist)

                var bestCandidate: SearchResult? = null
                var bestScore = 0

                // 1. Primero intentar en YouTube Music con filtro de videos oficiales (hasta 10 candidatos)
                val musicVideoResults = searchYouTubeMusicPaginated("$cleanArtist $cleanTitle", isVideoFilter = true, continuation = null, targetMinResults = 10).results
                for (candidate in musicVideoResults) {
                    val (score, reason) = scoreCandidate(candidate, cleanTitle, cleanArtist, durationSec)
                    Log.d(TAG, "YT Music candidate: '${candidate.title}' by '${candidate.officialChannel}' score=$score ($reason)")
                    if (score > bestScore) {
                        bestScore = score
                        bestCandidate = candidate
                    }
                }

                // Si encontramos un candidato con puntuación muy alta (>= 150) en YT Music, retornarlo de inmediato
                if (bestCandidate != null && bestScore >= 150) {
                    Log.i(TAG, "Video oficial seleccionado en YT Music: '${bestCandidate.title}' por '${bestCandidate.officialChannel}' (score=$bestScore)")
                    return@withContext bestCandidate
                }

                // 2. Fallback a búsqueda Web para video oficial
                val webQuery = "$cleanArtist $cleanTitle official video".trim()
                val webResults = searchYouTubeWeb(webQuery, limit = 10)
                for (candidate in webResults) {
                    val (score, reason) = scoreCandidate(candidate, cleanTitle, cleanArtist, durationSec)
                    Log.d(TAG, "YT Web candidate: '${candidate.title}' by '${candidate.officialChannel}' score=$score ($reason)")
                    if (score > bestScore) {
                        bestScore = score
                        bestCandidate = candidate
                    }
                }

                if (bestCandidate != null && bestScore >= 80) {
                    Log.i(TAG, "Video oficial seleccionado: '${bestCandidate.title}' por '${bestCandidate.officialChannel}' (score=$bestScore)")
                    return@withContext bestCandidate
                }

                Log.w(TAG, "Ningún video oficial cumplió con la verificación exacta para '$title - $artist' (mejor score=$bestScore). Retornando null.")
            } catch (e: Exception) {
                Log.e(TAG, "Error finding official video for $title", e)
            }
            null
        }

    private fun cleanTargetTitle(rawTitle: String): String {
        return rawTitle
            .replace(Regex("(?i)\\((official|video|audio|lyric|feat|ft|remaster|deluxe|bonus|extended).*?\\)|\\[(official|video|audio|lyric|feat|ft|remaster|deluxe|bonus|extended).*?\\]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun cleanTargetArtist(artist: String): String {
        if (artist.equals("Oficial", ignoreCase = true) ||
            artist.equals("Video Oficial", ignoreCase = true) || artist.isEmpty()
        ) return ""
        return artist
            .replace(Regex("(?i)\\s*-\\s*topic|vevo"), "")
            .trim()
    }

    private fun stripAccents(text: String): String {
        val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        return normalized.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
    }

    private fun normalizeForMatch(text: String): String {
        return stripAccents(text.lowercase())
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun scoreCandidate(
        candidate: SearchResult,
        cleanTargetTitle: String,
        cleanTargetArtist: String,
        targetDurationSec: Long
    ): Pair<Int, String> {
        val normTargetTitle = normalizeForMatch(cleanTargetTitle)
        val normTargetArtist = normalizeForMatch(cleanTargetArtist)
        val normCandTitle = normalizeForMatch(candidate.title)
        val normCandChannel = normalizeForMatch(candidate.officialChannel)
        val normCandArtist = normalizeForMatch(candidate.artist)

        if (normTargetTitle.isEmpty()) return -1000 to "Target title empty"

        // 1. Blacklist check (lyrics, subtitulados, covers, karaokes, etc.)
        for (bad in FAN_BLACKLIST) {
            val normBad = normalizeForMatch(bad)
            if (normCandTitle.contains(normBad) && !normTargetTitle.contains(normBad)) {
                return -1000 to "Blacklisted keyword: $bad"
            }
        }

        // 2. Filtrar remixes no solicitados si la pista objetivo no es remix
        val isTargetRemix = normTargetTitle.contains("remix")
        if (!isTargetRemix && normCandTitle.contains("remix")) {
            return -1000 to "Unwanted remix"
        }

        // 3. El candidato debe contener el título de la pista
        val candTitleWithoutParens = normalizeForMatch(
            candidate.title.replace(Regex("\\(.*?\\)|\\[.*?\\]"), " ")
        )
        val titleMatches = normCandTitle.contains(normTargetTitle) ||
                candTitleWithoutParens.contains(normTargetTitle)

        if (!titleMatches) {
            val coreWords = normTargetTitle.split(" ").filter { it.length >= 3 }
            if (coreWords.isEmpty() || !coreWords.all { normCandTitle.contains(it) }) {
                return -1000 to "Title mismatch"
            }
        }

        // 4. Verificación estricta de Artista y Canal (¡JAMÁS validar el artista solo con el título del video!)
        var artistMatch = false
        var isVevo = false
        var isLabel = false

        if (normTargetArtist.isNotEmpty() && normTargetArtist != "oficial" && normTargetArtist != "video oficial") {
            val artistTokens = normTargetArtist.split(Regex("(?i)\\b(?:feat\\.?|ft\\.?|featuring|with|and|&|y|\\bx\\b)\\b|[,&]"))
            val stopwords = setOf("feat", "ft", "featuring", "with", "and", "the", "los", "las", "del", "por", "y")
            val artistParts = artistTokens.map { normalizeForMatch(it) }
                .filter { it.length >= 2 && it !in stopwords }

            val channelClean = normCandChannel.replace(Regex("\\b(official|oficial|vevo|topic|music|channel|records|tv)\\b"), "").trim()
            val artistClean = normCandArtist.replace(Regex("\\b(official|oficial|vevo|topic|music|channel|records|tv)\\b"), "").trim()

            for (part in artistParts) {
                if (channelClean.contains(part) || part.contains(channelClean) ||
                    artistClean.contains(part) || part.contains(artistClean) ||
                    normCandChannel.contains(part)) {
                    artistMatch = true
                    if (normCandChannel.contains("vevo")) {
                        isVevo = true
                    }
                    break
                }
            }

            if (!artistMatch) {
                // Verificar si es un canal de discográfica oficial (major label)
                for (label in MAJOR_LABELS) {
                    if (normCandChannel.contains(label)) {
                        for (part in artistParts) {
                            if (normCandTitle.contains(part)) {
                                isLabel = true
                                artistMatch = true
                                break
                            }
                        }
                        if (artistMatch) break
                    }
                }
            }

            if (!artistMatch) {
                return -1000 to "Channel mismatch: '${candidate.officialChannel}' not affiliated with '$cleanTargetArtist'"
            }
        }

        var score = 0
        if (isVevo) {
            score += 120
        } else if (normCandChannel == normTargetArtist) {
            score += 120
        } else if (isLabel) {
            score += 80
        } else {
            score += 90
        }

        // Bonificación por título exacto u oficial
        if (normCandTitle == normTargetTitle || candTitleWithoutParens == normTargetTitle) {
            score += 60
        } else if (normCandTitle.contains("official video") || normCandTitle.contains("official music video") || normCandTitle.contains("video oficial")) {
            score += 50
        } else if (normCandTitle.contains("official") || normCandTitle.contains("oficial")) {
            score += 20
        }

        // Penalización por concierto/live cuando el target es versión de estudio
        val isTargetLive = LIVE_KEYWORDS.any { normTargetTitle.contains(it) }
        if (!isTargetLive) {
            if (LIVE_KEYWORDS.any { normCandTitle.contains(it) }) {
                score -= 80
            }
        }

        // Penalización por audio estático si buscamos video musical
        if (normCandTitle.contains("audio") && !normCandTitle.contains("video")) {
            score -= 40
        }

        // Verificación de duración con margen realista para intros/outros cinematográficos de videoclips
        if (targetDurationSec > 0 && candidate.durationSec > 0) {
            val diff = candidate.durationSec - targetDurationSec
            if (diff < -25) {
                return -1000 to "Too short: ${candidate.durationSec}s vs target ${targetDurationSec}s"
            } else if (diff > 240) {
                return -1000 to "Too long: ${candidate.durationSec}s vs target ${targetDurationSec}s"
            } else if (kotlin.math.abs(diff) <= 15) {
                score += 40
            } else if (diff <= 60) {
                score += 30 // Intro de video oficial típica
            } else if (diff <= 120) {
                score += 20
            } else {
                score += 10
            }
        }

        return score to "OK"
    }

    /**
     * Resuelve el stream directo real (audio AAC o video MP4) sin dependencias externas
     */
    suspend fun resolveStreamUrl(videoId: String, isAudioOnly: Boolean): String? =
        resolveNextStreamCandidate(videoId, isAudioOnly, emptySet())?.second

    /**
     * Resuelve el stream usando rotación de estrategias multi-cliente.
     * Para solo audio prioriza VISIONOS_AUDIO_HLS (100% estable, puro AAC, sin 403 ni video),
     * luego ANDROID_PROG (itag 18), luego IOS_AUDIO (itag 140), luego VISIONOS_MASTER_HLS.
     * Si una estrategia falla en reproducción, la siguiente llamada la omite y rota al siguiente cliente.
     */
    suspend fun resolveNextStreamCandidate(
        videoId: String,
        isAudioOnly: Boolean,
        failedStrategies: Set<String>
    ): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            val cleanId = cleanVideoId(videoId)

            val strategyOrder = if (isAudioOnly) {
                listOf("VISIONOS_AUDIO_HLS", "ANDROID_PROG", "IOS_AUDIO", "VISIONOS_MASTER_HLS")
            } else {
                listOf("ANDROID_PROG", "VISIONOS_MASTER_HLS", "IOS_AUDIO")
            }

            for (strategy in strategyOrder) {
                if (strategy in failedStrategies) continue
                try {
                    when (strategy) {
                        "VISIONOS_AUDIO_HLS" -> {
                            val bundle = resolveVideoStreams(cleanId)
                            val hlsUrl = bundle?.hlsManifestUrl
                            if (!hlsUrl.isNullOrEmpty()) {
                                val hlsInfo = parseHlsMasterPlaylist(hlsUrl)
                                val audioPl = hlsInfo?.audioPlaylistUrl
                                if (!audioPl.isNullOrEmpty()) {
                                    Log.i(TAG, "Stream audio puro resuelto (VISIONOS_AUDIO_HLS): $cleanId")
                                    return@withContext "VISIONOS_AUDIO_HLS" to audioPl
                                }
                            }
                        }
                        "ANDROID_PROG" -> {
                            val androidPayload = """
                                {
                                    "videoId": "$cleanId",
                                    "context": {
                                        "client": {
                                            "clientName": "ANDROID",
                                            "clientVersion": "21.03.36",
                                            "androidSdkVersion": 36,
                                            "hl": "es",
                                            "gl": "US"
                                        }
                                    }
                                }
                            """.trimIndent()
                            val json = post(PLAYER_URL, androidPayload, USER_AGENT_ANDROID)
                            val progUrl = extractProgressiveFromPlayerJson(json)
                            if (!progUrl.isNullOrEmpty()) {
                                Log.i(TAG, "Stream progresivo resuelto (ANDROID_PROG itag 18): $cleanId")
                                return@withContext "ANDROID_PROG" to progUrl
                            }
                        }
                        "IOS_AUDIO" -> {
                            val iosPayload = """
                                {
                                    "videoId": "$cleanId",
                                    "context": {
                                        "client": {
                                            "clientName": "IOS",
                                            "clientVersion": "20.11.6",
                                            "deviceModel": "iPhone10,4",
                                            "hl": "es",
                                            "gl": "US"
                                        }
                                    }
                                }
                            """.trimIndent()
                            val iosJson = post(PLAYER_URL, iosPayload, USER_AGENT_IOS)
                            val streamUrl = extractAudioFromPlayerJson(iosJson)
                            if (!streamUrl.isNullOrEmpty()) {
                                Log.i(TAG, "Stream audio resuelto (IOS_AUDIO): $cleanId")
                                return@withContext "IOS_AUDIO" to streamUrl
                            }
                        }
                        "VISIONOS_MASTER_HLS" -> {
                            val bundle = resolveVideoStreams(cleanId)
                            val hlsFallback = bundle?.hlsManifestUrl
                            if (!hlsFallback.isNullOrEmpty()) {
                                Log.i(TAG, "Stream resuelto por respaldo maestro (VISIONOS_MASTER_HLS): $cleanId")
                                return@withContext "VISIONOS_MASTER_HLS" to hlsFallback
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Estrategia $strategy falló para $cleanId: ${e.message}")
                }
            }

            null
        }

    /**
     * Resuelve los streams en múltiples resoluciones disponibles (1080p, 720p, 480p, 360p, 240p)
     * extrayendo tanto el manifiesto HLS como los formatos progresivos y adaptativos con URLs directas HTTP 200.
     */
    suspend fun resolveVideoStreams(videoId: String): VideoStreamsBundle? =
        withContext(Dispatchers.IO) {
            val cleanId = cleanVideoId(videoId)
            try {
                // 1. Obtener manifiesto HLS maestro con cliente VISIONOS + visitorData.
                // Este manifiesto HLS es la solución definitiva: proporciona streams oficiales de GoogleVideo
                // con video HD 1080p y audio AAC estéreo muxed, garantizando reproducción continua 100% fluida
                // sin el límite de 60 segundos y sin bloqueos HTTP 403.
                var visionosHlsUrl: String? = null
                try {
                    val visitorData = getVisitorData()
                    val visionosPayload = """
                        {
                            "context": {
                                "client": {
                                    "clientName": "VISIONOS",
                                    "clientVersion": "1.02",
                                    "deviceMake": "Apple",
                                    "deviceModel": "RealityDevice17,1",
                                    "userAgent": "$USER_AGENT_VISIONOS",
                                    "osName": "visionOS",
                                    "osVersion": "26.5.23O471",
                                    ${if (visitorData.isNotEmpty()) "\"visitorData\": \"$visitorData\"," else ""}
                                    "hl": "es",
                                    "gl": "US"
                                }
                            },
                            "videoId": "$cleanId",
                            "playbackContext": {
                                "contentPlaybackContext": {
                                    "html5Preference": "HTML5_PREF_WANTS",
                                    "signatureTimestamp": 20774
                                }
                            },
                            "contentCheckOk": true,
                            "racyCheckOk": true
                        }
                    """.trimIndent()

                    val extraHeaders = mutableMapOf(
                        "X-Youtube-Client-Name" to "101",
                        "X-Youtube-Client-Version" to "1.02",
                        "Origin" to "https://www.youtube.com"
                    )
                    if (visitorData.isNotEmpty()) {
                        extraHeaders["X-Goog-Visitor-Id"] = visitorData
                    }

                    val visionosJson = post(PLAYER_URL, visionosPayload, USER_AGENT_VISIONOS, extraHeaders)
                    val vStreamingData = visionosJson?.getAsJsonObject("streamingData")
                    val hlsManifestUrl = vStreamingData?.get("hlsManifestUrl")?.asString

                    if (!hlsManifestUrl.isNullOrEmpty()) {
                        Log.i(TAG, "Manifiesto HLS obtenido con éxito (VISIONOS) para $cleanId: ${hlsManifestUrl.take(70)}...")
                        visionosHlsUrl = hlsManifestUrl
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "VISIONOS HLS query failed for $cleanId: ${e.message}")
                }

                // 2. Fallback secundario: Consultar cliente IOS (proporciona URLs adaptativas)
                val iosPayload = """
                    {
                        "videoId": "$cleanId",
                        "context": {
                            "client": {
                                "clientName": "IOS",
                                "clientVersion": "20.11.6",
                                "deviceModel": "iPhone10,4",
                                "hl": "es",
                                "gl": "US"
                            }
                        }
                    }
                """.trimIndent()
                val iosJson = post(PLAYER_URL, iosPayload, USER_AGENT_IOS)
                val streamingData = iosJson?.getAsJsonObject("streamingData")

                val hlsUrl = streamingData?.get("hlsManifestUrl")?.asString
                val adaptive = streamingData?.getAsJsonArray("adaptiveFormats") ?: JsonArray()

                // Extraer el mejor stream de audio AAC/M4A
                var bestAudioUrl: String? = null
                var bestAudioBitrate = 0L
                for (elem in adaptive) {
                    val f = elem.asJsonObject
                    val mime = f.get("mimeType")?.asString ?: ""
                    val url = f.get("url")?.asString ?: continue
                    val bitrate = f.get("bitrate")?.asLong ?: 0L
                    if (mime.contains("audio/mp4")) {
                        if (bitrate > bestAudioBitrate) {
                            bestAudioBitrate = bitrate
                            bestAudioUrl = url
                        }
                    } else if (bestAudioUrl == null && mime.contains("audio")) {
                        bestAudioUrl = url
                    }
                }

                // Extraer streams de video por resolución (1080p, 720p, 480p, 360p, 240p)
                val formatMap = mutableMapOf<String, VideoFormatOption>()
                for (elem in adaptive) {
                    val f = elem.asJsonObject
                    val mime = f.get("mimeType")?.asString ?: ""
                    val url = f.get("url")?.asString ?: continue
                    val ql = f.get("qualityLabel")?.asString ?: continue
                    val itag = f.get("itag")?.asInt ?: 0
                    val size = f.get("contentLength")?.asLong ?: 0L

                    if (mime.contains("video/mp4") || mime.contains("video/webm")) {
                        val baseQl = when {
                            ql.contains("2160p") -> "2160p"
                            ql.contains("1440p") -> "1440p"
                            ql.contains("1080p") -> "1080p"
                            ql.contains("720p") -> "720p"
                            ql.contains("480p") -> "480p"
                            ql.contains("360p") -> "360p"
                            ql.contains("240p") -> "240p"
                            ql.contains("144p") -> "144p"
                            else -> ql.split(" ")[0].trim()
                        }
                        // Priorizar mp4 sobre webm si ya existe la resolución
                        val existing = formatMap[baseQl]
                        if (existing == null || (!existing.videoUrl.contains("mime=video%2Fmp4") && mime.contains("video/mp4"))) {
                            formatMap[baseQl] = VideoFormatOption(
                                itag = itag,
                                qualityLabel = baseQl,
                                videoUrl = url,
                                audioUrl = bestAudioUrl,
                                sizeBytes = size,
                                isProgressive = false
                            )
                        }
                    }
                }

                // 2. Consultar cliente ANDROID para stream progresivo 360p muxed (itag 18)
                var progUrl: String? = null
                try {
                    val androidPayload = """
                        {
                            "videoId": "$cleanId",
                            "context": {
                                "client": {
                                    "clientName": "ANDROID",
                                    "clientVersion": "21.03.36",
                                    "androidSdkVersion": 36,
                                    "hl": "es",
                                    "gl": "US"
                                }
                            }
                        }
                    """.trimIndent()
                    val androidJson = post(PLAYER_URL, androidPayload, USER_AGENT_ANDROID)
                    progUrl = extractProgressiveFromPlayerJson(androidJson)
                    if (!progUrl.isNullOrEmpty()) {
                        formatMap["360p"] = VideoFormatOption(
                            itag = 18,
                            qualityLabel = "360p",
                            videoUrl = progUrl,
                            audioUrl = null,
                            sizeBytes = 0L,
                            isProgressive = true
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error fetching ANDROID progressive format: ${e.message}")
                }

                // Ordenar resoluciones de mayor a menor calidad
                val sortedFormats = formatMap.values.sortedByDescending { opt ->
                    when (opt.qualityLabel) {
                        "2160p" -> 2160
                        "1440p" -> 1440
                        "1080p" -> 1080
                        "720p" -> 720
                        "480p" -> 480
                        "360p" -> 360
                        "240p" -> 240
                        "144p" -> 144
                        else -> 0
                    }
                }

                val defaultUrl = progUrl
                    ?: formatMap["720p"]?.videoUrl
                    ?: formatMap["360p"]?.videoUrl
                    ?: sortedFormats.firstOrNull()?.videoUrl
                    ?: ""

                val finalHlsUrl = visionosHlsUrl ?: hlsUrl
                val finalDefaultUrl = defaultUrl.ifEmpty { finalHlsUrl ?: "" }

                Log.i(TAG, "Streams resueltos para $cleanId: ${sortedFormats.map { it.qualityLabel }} (HLS=${!finalHlsUrl.isNullOrEmpty()})")

                VideoStreamsBundle(
                    videoId = cleanId,
                    hlsManifestUrl = finalHlsUrl,
                    audioUrl = bestAudioUrl,
                    formats = sortedFormats,
                    defaultStreamUrl = finalDefaultUrl
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error resolving video streams for $cleanId: ${e.message}", e)
                null
            }
        }

    /**
     * Descarga y analiza el manifiesto HLS maestro (VISIONOS) para extraer las playlists
     * reales por resolución (1080p, 720p, 480p, 360p, 240p) y el stream de audio AAC puro.
     */
    suspend fun parseHlsMasterPlaylist(hlsManifestUrl: String): HlsStreamsInfo? =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL(hlsManifestUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", USER_AGENT_VISIONOS)
                    connectTimeout = 10000
                    readTimeout = 15000
                }
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    return@withContext null
                }
                val content = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()

                val lines = content.lines()
                var bestAudioUrl: String? = null
                val videoMap = mutableMapOf<String, String>()
                val h264Qualities = mutableSetOf<String>()

                for (i in lines.indices) {
                    val line = lines[i].trim()
                    if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO")) {
                        val uriMatch = Regex("URI=\"([^\"]+)\"").find(line)
                        val uri = uriMatch?.groupValues?.get(1)
                        if (!uri.isNullOrEmpty()) {
                            if (bestAudioUrl == null || line.contains("mp4a.40.2") || line.contains("DEFAULT=YES")) {
                                bestAudioUrl = uri
                            }
                        }
                    } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                        val nextUrl = lines.getOrNull(i + 1)?.trim()
                        if (nextUrl.isNullOrEmpty() || !nextUrl.startsWith("http")) continue

                        val resMatch = Regex("RESOLUTION=\\d+x(\\d+)").find(line)
                        val height = resMatch?.groupValues?.get(1)?.toIntOrNull() ?: continue
                        val qLabel = "${height}p"
                        val isH264 = line.contains("avc1", ignoreCase = true)

                        // Preferir H.264 (avc1) para máxima compatibilidad MP4
                        if (!videoMap.containsKey(qLabel) || (isH264 && !h264Qualities.contains(qLabel))) {
                            videoMap[qLabel] = nextUrl
                            if (isH264) h264Qualities.add(qLabel)
                        }
                    }
                }

                Log.i(TAG, "HLS Master analizado: audio=${!bestAudioUrl.isNullOrEmpty()}, calidades=${videoMap.keys}")
                HlsStreamsInfo(audioPlaylistUrl = bestAudioUrl, videoPlaylistsByQuality = videoMap)
            } catch (e: Exception) {
                Log.w(TAG, "Error parsing HLS master playlist: ${e.message}")
                null
            }
        }

    private fun extractAudioFromPlayerJson(json: JsonObject?): String? {
        if (json == null) return null
        val streamingData = json.getAsJsonObject("streamingData") ?: return null
        val adaptiveFormats = streamingData.getAsJsonArray("adaptiveFormats") ?: return null

        var bestUrl: String? = null
        var bestBitrate = 0L

        for (formatElement in adaptiveFormats) {
            val f = formatElement.asJsonObject
            val mime = f.get("mimeType")?.asString ?: ""
            val url = f.get("url")?.asString ?: continue
            val bitrate = f.get("bitrate")?.asLong ?: 0L

            if (mime.contains("audio")) {
                if (mime.contains("audio/mp4")) {
                    if (bitrate > bestBitrate) {
                        bestBitrate = bitrate
                        bestUrl = url
                    }
                } else if (bestUrl == null) {
                    bestUrl = url
                }
            }
        }
        return bestUrl
    }

    private fun extractProgressiveFromPlayerJson(json: JsonObject?): String? {
        if (json == null) return null
        val streamingData = json.getAsJsonObject("streamingData") ?: return null
        val formats = streamingData.getAsJsonArray("formats") ?: return null

        for (formatElement in formats) {
            val f = formatElement.asJsonObject
            val mime = f.get("mimeType")?.asString ?: ""
            val url = f.get("url")?.asString ?: continue
            if (mime.contains("video/mp4")) {
                return url
            }
        }
        return null
    }

    private fun runsToText(runs: JsonArray?): String {
        if (runs == null) return ""
        val sb = StringBuilder()
        for (r in runs) {
            val t = r.asJsonObject.get("text")?.asString
            if (!t.isNullOrEmpty()) sb.append(t)
        }
        return sb.toString().trim()
    }

    /**
     * Extrae y optimiza la URL de carátula para garantizar Ultra-HD (800x800 o hqdefault).
     * Elimina miniaturas borrosas o de baja resolución.
     */
    private fun extractThumb(thumbnails: JsonArray?, videoId: String = ""): String {
        if (thumbnails == null || thumbnails.size() == 0) {
            return if (videoId.isNotEmpty()) "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" else ""
        }
        val last = thumbnails.get(thumbnails.size() - 1).asJsonObject
        var url = last.get("url")?.asString ?: ""
        if (url.startsWith("//")) {
            url = "https:$url"
        }

        // Mejora a Ultra-HD
        if (url.contains("googleusercontent.com")) {
            url = url.replace(Regex("=w\\d+-h\\d+.*"), "=w800-h800-l90-rj")
            if (url.contains("=s") && !url.contains("=w800")) {
                url = url.replace(Regex("=s\\d+.*"), "=s800-c")
            }
        } else if (url.contains("i.ytimg.com/vi/")) {
            val id = url.substringAfter("i.ytimg.com/vi/").substringBefore("/")
            if (id.isNotEmpty() && id.length == 11) {
                url = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
            }
        }
        return url
    }

    private fun parseDuration(text: String): Long {
        return try {
            val parts = text.split(":").map { it.trim().toLong() }
            if (parts.size == 3) parts[0] * 3600 + parts[1] * 60 + parts[2]
            else if (parts.size == 2) parts[0] * 60 + parts[1]
            else parts[0]
        } catch (e: Exception) {
            0
        }
    }

    private fun getVisitorData(): String {
        val now = System.currentTimeMillis()
        val cached = cachedVisitorData
        if (!cached.isNullOrEmpty() && now < visitorDataExpiryMs) {
            return cached
        }
        return try {
            val conn = (URL("https://www.youtube.com/sw.js_data").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", USER_AGENT_WEB)
            }
            if (conn.responseCode == 200) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val match = Regex("\"([A-Za-z0-9_%-]{60,})\"").find(text)
                val vd = match?.groupValues?.get(1)
                if (!vd.isNullOrEmpty()) {
                    cachedVisitorData = vd
                    visitorDataExpiryMs = now + 6 * 3600 * 1000L
                    return vd
                }
            }
            cached ?: ""
        } catch (e: Exception) {
            Log.w(TAG, "Error fetching visitorData: ${e.message}")
            cached ?: ""
        }
    }

    private fun post(
        urlString: String,
        body: String,
        userAgent: String,
        extraHeaders: Map<String, String>? = null
    ): JsonObject? {
        return try {
            val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = 12000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", userAgent)
                extraHeaders?.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 200) {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use {
                    Gson().fromJson(it.readText(), JsonObject::class.java)
                }
            } else {
                Log.w(TAG, "HTTP ${conn.responseCode} from $urlString")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Request failed to $urlString: ${e.message}")
            null
        }
    }

    private fun jsonEscape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

    /**
     * Obtiene una radio/mix oficial de YouTube Music (RDAMVM<videoId>) mezclando canciones
     * del artista semilla con artistas similares reales, evitando canciones repetidas seguidas.
     */
    suspend fun getArtistMixRadio(
        seedVideoId: String,
        targetArtist: String,
        maxItems: Int = 25
    ): List<SearchResult> = withContext(Dispatchers.IO) {
        val vid = cleanVideoId(seedVideoId)
        if (vid.isEmpty()) return@withContext emptyList()

        val payload = """
            {
                "videoId": "${jsonEscape(vid)}",
                "playlistId": "RDAMVM${jsonEscape(vid)}",
                "isAudioOnly": true,
                "context": {
                    "client": {
                        "clientName": "WEB_REMIX",
                        "clientVersion": "1.20240101.01.00",
                        "hl": "es",
                        "gl": "US"
                    }
                }
            }
        """.trimIndent()

        val json = post("https://music.youtube.com/youtubei/v1/next", payload, USER_AGENT_WEB)
            ?: return@withContext emptyList()

        val rawItems = mutableListOf<SearchResult>()
        val seenIds = mutableSetOf<String>()
        try {
            val tabs = json.getAsJsonObject("contents")
                ?.getAsJsonObject("singleColumnMusicWatchNextResultsRenderer")
                ?.getAsJsonObject("tabbedRenderer")
                ?.getAsJsonObject("watchNextTabbedResultsRenderer")
                ?.getAsJsonArray("tabs") ?: return@withContext emptyList()

            val firstTab = tabs.get(0)?.asJsonObject?.getAsJsonObject("tabRenderer")
            val contents = firstTab?.getAsJsonObject("content")
                ?.getAsJsonObject("musicQueueRenderer")
                ?.getAsJsonObject("content")
                ?.getAsJsonObject("playlistPanelRenderer")
                ?.getAsJsonArray("contents") ?: return@withContext emptyList()

            for (el in contents) {
                val r = el.asJsonObject.getAsJsonObject("playlistPanelVideoRenderer") ?: continue
                val id = r.get("videoId")?.asString ?: continue
                if (!seenIds.add(id)) continue

                val title = runsToText(r.getAsJsonObject("title")?.getAsJsonArray("runs")).trim()
                if (title.isEmpty()) continue

                val bylineRuns = r.getAsJsonObject("longBylineText")?.getAsJsonArray("runs")
                    ?: r.getAsJsonObject("shortBylineText")?.getAsJsonArray("runs")
                val artist = bylineRuns?.firstOrNull()?.asJsonObject?.get("text")?.asString?.trim()
                    ?: targetArtist.ifBlank { "Artista" }
                val durText = runsToText(r.getAsJsonObject("lengthText")?.getAsJsonArray("runs"))
                val durationSec = parseDuration(durText)
                val thumb = extractThumb(
                    r.getAsJsonObject("thumbnail")?.getAsJsonArray("thumbnails"),
                    id
                )

                rawItems.add(
                    SearchResult(
                        id = "yt_$id",
                        title = title,
                        artist = artist,
                        source = Source.YOUTUBE,
                        type = ResultType.TRACK,
                        durationSec = durationSec,
                        thumbUrl = thumb,
                        audioUrl = "https://www.youtube.com/watch?v=$id",
                        videoUrl = "https://www.youtube.com/watch?v=$id",
                        isOfficial = true
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing artist mix radio: ${e.message}")
        }

        if (rawItems.isEmpty()) return@withContext emptyList()

        // Intercalar canciones del artista objetivo y artistas similares sin repetir artista seguido
        val normTarget = normalizeForMatch(targetArtist)
        val sameArtist = rawItems.filter {
            normTarget.isNotEmpty() && normalizeForMatch(it.artist).contains(normTarget)
        }.toMutableList()
        val others = rawItems.filterNot {
            normTarget.isNotEmpty() && normalizeForMatch(it.artist).contains(normTarget)
        }.toMutableList()

        val mixed = mutableListOf<SearchResult>()
        var lastArtistNorm = ""
        var takeTargetTurn = true

        while (mixed.size < maxItems && (sameArtist.isNotEmpty() || others.isNotEmpty())) {
            val pick: SearchResult? = if (takeTargetTurn && sameArtist.isNotEmpty()) {
                sameArtist.removeAt(0)
            } else if (others.isNotEmpty()) {
                val diffIdx = others.indexOfFirst { normalizeForMatch(it.artist) != lastArtistNorm }
                others.removeAt(if (diffIdx >= 0) diffIdx else 0)
            } else if (sameArtist.isNotEmpty()) {
                sameArtist.removeAt(0)
            } else {
                null
            }
            if (pick != null) {
                mixed.add(pick)
                lastArtistNorm = normalizeForMatch(pick.artist)
            }
            takeTargetTurn = !takeTargetTurn
        }
        mixed
    }

    /**
     * Obtiene letra oficial en texto plano desde YouTube Music (next -> tab Letra -> browse).
     * Retorna Pair(texto, atribucion) o null.
     */
    suspend fun getYouTubeMusicLyrics(videoId: String): Pair<String, String>? = withContext(Dispatchers.IO) {
        val vid = cleanVideoId(videoId)
        if (vid.isEmpty()) return@withContext null

        val nextPayload = """
            {
                "videoId": "${jsonEscape(vid)}",
                "isAudioOnly": true,
                "context": {
                    "client": {
                        "clientName": "WEB_REMIX",
                        "clientVersion": "1.20240101.01.00",
                        "hl": "es",
                        "gl": "US"
                    }
                }
            }
        """.trimIndent()

        val nextJson = post("https://music.youtube.com/youtubei/v1/next", nextPayload, USER_AGENT_WEB)
            ?: return@withContext null

        var lyricsBrowseId: String? = null
        try {
            val tabs = nextJson.getAsJsonObject("contents")
                ?.getAsJsonObject("singleColumnMusicWatchNextResultsRenderer")
                ?.getAsJsonObject("tabbedRenderer")
                ?.getAsJsonObject("watchNextTabbedResultsRenderer")
                ?.getAsJsonArray("tabs") ?: return@withContext null

            for (t in tabs) {
                val tr = t.asJsonObject.getAsJsonObject("tabRenderer") ?: continue
                val bid = tr.getAsJsonObject("endpoint")
                    ?.getAsJsonObject("browseEndpoint")
                    ?.get("browseId")?.asString
                if (bid != null && bid.startsWith("MPLYt")) {
                    lyricsBrowseId = bid
                    break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error finding YTM lyrics browseId: ${e.message}")
        }

        val browseId = lyricsBrowseId ?: return@withContext null
        val browsePayload = """
            {
                "browseId": "${jsonEscape(browseId)}",
                "context": {
                    "client": {
                        "clientName": "WEB_REMIX",
                        "clientVersion": "1.20240101.01.00",
                        "hl": "es",
                        "gl": "US"
                    }
                }
            }
        """.trimIndent()

        val browseJson = post("https://music.youtube.com/youtubei/v1/browse", browsePayload, USER_AGENT_WEB)
            ?: return@withContext null

        try {
            val shelf = browseJson.getAsJsonObject("contents")
                ?.getAsJsonObject("sectionListRenderer")
                ?.getAsJsonArray("contents")
                ?.firstOrNull()?.asJsonObject
                ?.getAsJsonObject("musicDescriptionShelfRenderer") ?: return@withContext null

            val text = runsToText(shelf.getAsJsonObject("description")?.getAsJsonArray("runs")).trim()
            val attr = runsToText(shelf.getAsJsonObject("footer")?.getAsJsonArray("runs")).trim()
            if (text.isNotEmpty()) Pair(text, attr) else null
        } catch (e: Exception) {
            Log.w(TAG, "Error parsing YTM lyrics browse: ${e.message}")
            null
        }
    }

    /**
     * Obtiene letra desde captionTracks del player de YouTube (prefiere manuales sobre ASR).
     */
    suspend fun getCaptionLyrics(videoId: String): String? = withContext(Dispatchers.IO) {
        val vid = cleanVideoId(videoId)
        if (vid.isEmpty()) return@withContext null

        val playerPayload = """
            {
                "videoId": "${jsonEscape(vid)}",
                "context": {
                    "client": {
                        "clientName": "ANDROID",
                        "clientVersion": "21.03.36",
                        "androidSdkVersion": 36,
                        "hl": "es",
                        "gl": "US"
                    }
                }
            }
        """.trimIndent()

        val playerJson = post(PLAYER_URL, playerPayload, USER_AGENT_ANDROID)
            ?: return@withContext null

        try {
            val tracks = playerJson.getAsJsonObject("captions")
                ?.getAsJsonObject("playerCaptionsTracklistRenderer")
                ?.getAsJsonArray("captionTracks") ?: return@withContext null
            if (tracks.size() == 0) return@withContext null

            var chosenUrl: String? = null
            // Preferir subtítulos manuales (sin kind == "asr")
            for (el in tracks) {
                val obj = el.asJsonObject
                val kind = obj.get("kind")?.asString ?: ""
                val url = obj.get("baseUrl")?.asString ?: continue
                if (kind != "asr") {
                    chosenUrl = url
                    break
                }
                if (chosenUrl == null) chosenUrl = url
            }

            val captionUrl = chosenUrl ?: return@withContext null
            val json3Url = if (captionUrl.contains("fmt=")) captionUrl else "$captionUrl&fmt=json3"

            val conn = (URL(json3Url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT_ANDROID)
            }
            if (conn.responseCode != 200) return@withContext null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = Gson().fromJson(body, JsonObject::class.java) ?: return@withContext null
            val events = json.getAsJsonArray("events") ?: return@withContext null

            val lines = mutableListOf<String>()
            for (ev in events) {
                val segs = ev.asJsonObject.getAsJsonArray("segs") ?: continue
                val line = buildString {
                    for (s in segs) {
                        append(s.asJsonObject.get("utf8")?.asString ?: "")
                    }
                }.replace("\n", " ").replace(Regex("\\s+"), " ").trim()
                if (line.isNotEmpty() && !line.startsWith("[") && line != lines.lastOrNull()) {
                    lines.add(line)
                }
            }
            if (lines.size >= 3) lines.joinToString("\n") else null
        } catch (e: Exception) {
            Log.w(TAG, "Error fetching captions for $vid: ${e.message}")
            null
        }
    }
}
