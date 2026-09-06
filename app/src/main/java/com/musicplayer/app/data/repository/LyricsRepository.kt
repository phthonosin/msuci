package com.musicplayer.app.data.repository

import android.util.Log
import com.musicplayer.app.BuildConfig
import com.musicplayer.app.data.remote.api.GeniusApi
import com.musicplayer.app.data.remote.api.LrcLibApi
import com.musicplayer.app.data.remote.model.LrcLibResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LyricsRepository @Inject constructor(
    private val geniusApi: GeniusApi,
    private val lrcLibApi: LrcLibApi,
    private val okHttpClient: OkHttpClient
) {
    private val geniusToken = if (BuildConfig.GENIUS_ACCESS_TOKEN.isNotBlank()) "Bearer ${BuildConfig.GENIUS_ACCESS_TOKEN}" else ""
    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    companion object {
        private val ARTIST_CLEAN_REGEX = Regex("(?i)- Topic|VEVO|\\b(official|music|video|records|label|interactive|entertainment|channel)\\b")
        private val LYRICS_HEADER_REGEX = Regex("(?s)^.*?\\d+\\s+Contributors.*?Lyrics", RegexOption.IGNORE_CASE)
        private val EMBED_CLEAN_REGEX = Regex("\\d*Embed$")
        private val SECTION_HEADER_REGEX = Regex("\\[(Verse|Chorus|Bridge|Outro|Intro|Pre-Chorus).*?\\]")
        private val WORD_JOIN_REGEX = Regex("(?<=[a-z])(?=[A-Z])")
        private val WHITESPACE_REGEX = Regex("\\n{3,}")
    }

    private fun cleanTitle(title: String): String {
        var t = title
        // Remove brackets/parentheses with metadata keywords
        t = t.replace(Regex("(?i)\\[.*?(official|video|audio|lyric|lyrics|4k|hd|visualizer|full song|mv|remix|prod).*?\\]"), "")
        t = t.replace(Regex("(?i)\\(.*?(official|video|audio|lyric|lyrics|4k|hd|visualizer|full song|mv|remix|prod).*?\\)"), "")
        // Remove trailing metadata phrases
        t = t.replace(Regex("(?i)\\b(official video|official audio|lyric video|lyrical video|full video|full song|official music video|visualizer)\\b"), "")
        t = t.replace(Regex("\\s+"), " ").trim()
        return if (t.isBlank()) title.trim() else t
    }

    private fun cleanArtist(artist: String): String {
        var a = artist.replace(ARTIST_CLEAN_REGEX, "")
        a = a.replace(Regex("\\s+"), " ").trim()
        return if (a.isBlank()) artist.trim() else a
    }

    suspend fun getLyrics(
        songTitle: String,
        artist: String,
        duration: Int? = null,
        originalTitle: String? = null,
        originalArtist: String? = null
    ): String = withContext(Dispatchers.IO) {
        val cleanedTitle = cleanTitle(songTitle)
        val cleanedArtist = cleanArtist(artist)
        val rawTitle = originalTitle ?: songTitle
        val rawArtist = originalArtist ?: artist
        
        Log.d("LyricsRepository", "Fetching lyrics for Title: '$cleanedTitle' (Raw: '$rawTitle'), Artist: '$cleanedArtist' (Raw: '$rawArtist'), Duration: $duration")

        // 1. Try LRCLIB (Synced LRC & Plain lyrics)
        try {
            val lrcLyrics = fetchFromLrcLib(cleanedTitle, cleanedArtist, duration, rawTitle, rawArtist)
            if (!lrcLyrics.isNullOrBlank()) {
                Log.d("LyricsRepository", "Successfully fetched lyrics from LRCLIB")
                return@withContext lrcLyrics
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("LyricsRepository", "LRCLIB fetch error: ${e.message}")
        }

        // 2. Try Genius
        try {
            val geniusLyrics = fetchFromGenius(cleanedTitle, cleanedArtist)
            if (!geniusLyrics.isNullOrBlank()) {
                Log.d("LyricsRepository", "Successfully fetched lyrics from Genius")
                return@withContext geniusLyrics
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("LyricsRepository", "Genius fetch error: ${e.message}")
        }

        // 3. Fallback: OVH Public Lyrics API
        try {
            val ovhLyrics = fetchFromOvh(cleanedTitle, cleanedArtist)
            if (!ovhLyrics.isNullOrBlank()) {
                Log.d("LyricsRepository", "Successfully fetched lyrics from OVH API")
                return@withContext ovhLyrics
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.w("LyricsRepository", "OVH fetch error: ${e.message}")
        }

        "Lyrics not found."
    }

    private suspend fun fetchFromLrcLib(
        title: String,
        artist: String,
        duration: Int?,
        rawTitle: String,
        rawArtist: String
    ): String? {
        // Try precise GET first with duration
        try {
            val exact = lrcLibApi.getLyrics(artist = artist, title = title, duration = duration)
            val lyrics = exact?.syncedLyrics ?: exact?.plainLyrics
            if (!lyrics.isNullOrBlank()) return lyrics
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }

        // Try precise GET without duration
        try {
            val exactNoDuration = lrcLibApi.getLyrics(artist = artist, title = title)
            val lyrics = exactNoDuration?.syncedLyrics ?: exactNoDuration?.plainLyrics
            if (!lyrics.isNullOrBlank()) return lyrics
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }

        // Try SEARCH queries
        val searchQueries = linkedSetOf(
            "$title $artist",
            title,
            "$rawTitle $rawArtist",
            rawTitle
        )

        var bestCandidate: LrcLibResponse? = null

        for (query in searchQueries) {
            if (query.isBlank()) continue
            val results = try {
                lrcLibApi.search(query)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                emptyList()
            }

            if (results.isNotEmpty()) {
                // Look for synced lyrics first
                val syncedMatch = results.firstOrNull { 
                    !it.syncedLyrics.isNullOrBlank() && (
                        it.trackName?.contains(title, ignoreCase = true) == true ||
                        title.contains(it.trackName ?: "", ignoreCase = true)
                    )
                } ?: results.firstOrNull { !it.syncedLyrics.isNullOrBlank() }

                if (syncedMatch != null) {
                    return syncedMatch.syncedLyrics
                }

                // Keep best plain lyrics candidate if no synced lyrics
                if (bestCandidate == null) {
                    bestCandidate = results.firstOrNull { !it.plainLyrics.isNullOrBlank() }
                }
            }
        }

        return bestCandidate?.syncedLyrics ?: bestCandidate?.plainLyrics
    }

    private suspend fun fetchFromGenius(
        title: String,
        artist: String
    ): String? {
        var lyricsUrl: String? = null

        // Method A: Official Genius API if token is provided
        if (geniusToken.isNotBlank()) {
            try {
                val query = "$title $artist"
                val response = geniusApi.search(query, geniusToken)
                val hits = response.response?.hits ?: emptyList()
                val match = hits.firstOrNull { hit ->
                    val hitTitle = hit.result?.title ?: ""
                    hitTitle.contains(title, ignoreCase = true) || title.contains(hitTitle, ignoreCase = true)
                } ?: hits.firstOrNull()
                lyricsUrl = match?.result?.url
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w("LyricsRepository", "Genius API token search failed: ${e.message}")
            }
        }

        // Method B: Genius Public Multi-Search endpoint
        if (lyricsUrl.isNullOrBlank()) {
            try {
                val encodedQuery = URLEncoder.encode("$title $artist", "UTF-8")
                val searchUrl = "https://genius.com/api/search/multi?q=$encodedQuery"
                val request = Request.Builder()
                    .url(searchUrl)
                    .header("User-Agent", userAgent)
                    .build()
                
                val jsonStr = okHttpClient.newCall(request).execute().use { response ->
                    if (response.isSuccessful) response.body?.string() else null
                }

                if (!jsonStr.isNullOrBlank()) {
                    val jsonObj = JSONObject(jsonStr)
                    val sections = jsonObj.optJSONObject("response")?.optJSONArray("sections")
                    if (sections != null) {
                        for (i in 0 until sections.length()) {
                            val sec = sections.getJSONObject(i)
                            val type = sec.optString("type")
                            if (type == "song" || type == "top_hit") {
                                val hits = sec.optJSONArray("hits")
                                if (hits != null && hits.length() > 0) {
                                    for (h in 0 until hits.length()) {
                                        val hitObj = hits.getJSONObject(h).optJSONObject("result")
                                        val url = hitObj?.optString("url")
                                        if (!url.isNullOrBlank() && url.contains("lyrics")) {
                                            lyricsUrl = url
                                            break
                                        }
                                    }
                                    if (!lyricsUrl.isNullOrBlank()) break
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w("LyricsRepository", "Genius public multi-search failed: ${e.message}")
            }
        }

        if (lyricsUrl.isNullOrBlank()) return null

        // Fetch HTML page from Genius URL and parse lyrics content
        return scrapeGeniusUrl(lyricsUrl)
    }

    private fun scrapeGeniusUrl(lyricsUrl: String): String? {
        try {
            val request = Request.Builder()
                .url(lyricsUrl)
                .header("User-Agent", userAgent)
                .build()

            val doc = okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                Jsoup.parse(response.body?.string() ?: "", lyricsUrl)
            }

            val lyricsElements = doc.select("div[class^=Lyrics__Container], div[data-lyrics-container=true]")
            var rawLyrics = ""

            if (lyricsElements.isNotEmpty()) {
                rawLyrics = lyricsElements.joinToString("\n\n") { element ->
                    element.html()
                        .replace("<br>", "\n")
                        .replace("<br />", "\n")
                        .replace("</div>", "\n")
                        .let { Jsoup.parse(it).text() }
                }
            } else {
                val legacyLyrics = doc.select(".lyrics, #lyrics-root").firstOrNull()
                if (legacyLyrics != null) {
                    rawLyrics = legacyLyrics.text()
                }
            }

            if (rawLyrics.isNotBlank()) {
                val cleaned = rawLyrics
                    .replace(LYRICS_HEADER_REGEX, "")
                    .replace(EMBED_CLEAN_REGEX, "")
                    .replace(SECTION_HEADER_REGEX, "\n\n$0\n")
                    .replace(WORD_JOIN_REGEX, "\n")
                    .replace(WHITESPACE_REGEX, "\n\n")
                    .trim()

                if (cleaned.isNotBlank()) {
                    return cleaned
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("LyricsRepository", "Error scraping Genius URL: $lyricsUrl", e)
        }
        return null
    }

    private fun fetchFromOvh(title: String, artist: String): String? {
        if (title.isBlank() || artist.isBlank()) return null
        try {
            val encodedArtist = URLEncoder.encode(artist, "UTF-8")
            val encodedTitle = URLEncoder.encode(title, "UTF-8")
            val url = "https://api.lyrics.ovh/v1/$encodedArtist/$encodedTitle"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .build()

            val jsonStr = okHttpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            }

            if (!jsonStr.isNullOrBlank()) {
                val jsonObj = JSONObject(jsonStr)
                val lyrics = jsonObj.optString("lyrics")
                if (!lyrics.isNullOrBlank()) {
                    return lyrics.trim()
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        }
        return null
    }
}
