package com.musicplayer.app.data.repository

import com.musicplayer.app.BuildConfig
import com.musicplayer.app.data.remote.api.GeniusApi
import com.musicplayer.app.data.remote.api.LastFmApi
import com.musicplayer.app.data.remote.model.LastFmTag
import com.musicplayer.app.data.remote.model.LastFmSimilarTrack
import com.musicplayer.app.data.remote.model.LastFmArtistInfo
import com.musicplayer.app.data.remote.model.LastFmTrackInfo
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select

@Singleton
class MetadataRepository @Inject constructor(
    private val lastFmApi: LastFmApi,
    private val geniusApi: GeniusApi,
    private val okHttpClient: OkHttpClient
) {
    private val lastFmApiKey = BuildConfig.LAST_FM_API_KEY
    private val geniusAccessToken = "Bearer ${BuildConfig.GENIUS_ACCESS_TOKEN}"
    
    // In-memory cache to prevent redundant network calls during the same session
    private val coverCache = LruCache<String, String>(100)
    private val artistCache = LruCache<String, String>(50)
    private val tagCache = LruCache<String, Set<String>>(200)
    private val relatedArtistCache = LruCache<String, List<String>>(100)
    private val trackGenreCache = LruCache<String, Set<String>>(200)

    suspend fun getTrackInfo(artist: String, track: String) = 
        lastFmApi.getTrackInfo(artist, track, lastFmApiKey)

    suspend fun getArtistInfo(artist: String): LastFmArtistInfo? {
        return try {
            val response = lastFmApi.getArtistInfo(artist, lastFmApiKey)
            response.artist
        } catch (e: Exception) {
            null
        }
    }

    suspend fun getSimilarTracks(artist: String, track: String): List<LastFmSimilarTrack> {
        return try {
            val response = lastFmApi.getSimilarTracks(artist, track, lastFmApiKey)
            val tracks = response.similartracks.track
            Log.d("MetadataRepo", "getSimilarTracks($artist, $track): ${tracks.size} results")
            tracks
        } catch (e: Exception) {
            Log.w("MetadataRepo", "getSimilarTracks FAILED for '$artist' - '$track'", e)
            emptyList()
        }
    }

    suspend fun getTrackTags(artist: String, track: String): List<LastFmTag> {
        return try {
            val response = lastFmApi.getTrackInfo(artist, track, lastFmApiKey)
            val tags = response.track?.toptags?.tag ?: emptyList()
            Log.d("MetadataRepo", "getTrackTags($artist, $track): ${tags.size} tags")
            tags
        } catch (e: Exception) {
            Log.w("MetadataRepo", "getTrackTags FAILED for '$artist' - '$track'", e)
            emptyList()
        }
    }

    suspend fun getArtistTopTags(artist: String): List<LastFmTag> {
        return try {
            val response = lastFmApi.getArtistTopTags(artist, lastFmApiKey)
            val tags = response.toptags?.tag ?: emptyList()
            Log.d("MetadataRepo", "getArtistTopTags($artist): ${tags.size} tags")
            tags
        } catch (e: Exception) {
            Log.w("MetadataRepo", "getArtistTopTags FAILED for '$artist'", e)
            emptyList()
        }
    }

    suspend fun getSimilarArtists(artist: String): List<LastFmArtistInfo> {
        return try {
            val response = lastFmApi.getSimilarArtists(artist, lastFmApiKey)
            val artists = response.similarartists.artist
            Log.d("MetadataRepo", "getSimilarArtists($artist): ${artists.size} results")
            artists
        } catch (e: Exception) {
            Log.w("MetadataRepo", "getSimilarArtists FAILED for '$artist'", e)
            emptyList()
        }
    }

    suspend fun getTopTracksByTag(tag: String): List<LastFmTrackInfo> {
        return try {
            val response = lastFmApi.getTopTracksByTag(tag, lastFmApiKey)
            val tracks = response.tracks.track
            Log.d("MetadataRepo", "getTopTracksByTag($tag): ${tracks.size} results")
            tracks
        } catch (e: Exception) {
            Log.w("MetadataRepo", "getTopTracksByTag FAILED for '$tag'", e)
            emptyList()
        }
    }

    /**
     * Artist tags for similarity scoring. Last.fm's tag endpoints are Pro-gated now, so this
     * reads MusicBrainz's community tags (free, no key, strong coverage for Indian artists
     * too: "bollywood", "filmi", "indian pop", "gaana", ...).
     */
    suspend fun getArtistTags(artist: String): Set<String> = withContext(Dispatchers.IO) {
        val key = artist.lowercase().trim()
        if (key.isBlank()) return@withContext emptySet()
        tagCache.get(key)?.let { return@withContext it }

        val tags = mutableSetOf<String>()
        try {
            // Quoted artist match first; names with punctuation ("A.R. Rahman") miss the
            // quoted Lucene match, so fall back to an unquoted query.
            var first: JSONObject? = fetchMusicBrainzArtist("artist:\"$artist\"")
            if (first?.optJSONArray("tags") == null) {
                delay(1100) // MusicBrainz allows ~1 request/second
                first = fetchMusicBrainzArtist("artist:$artist")
            }
            val tagArray = first?.optJSONArray("tags")
            if (tagArray != null) {
                for (i in 0 until tagArray.length()) {
                    val name = tagArray.optJSONObject(i)?.optString("name").orEmpty().lowercase()
                    if (name.isNotBlank()) tags.add(name)
                }
            }
            first?.optString("country")?.takeIf { it.isNotBlank() }?.let { tags.add(it.lowercase()) }
            first?.optString("type")?.takeIf { it.isNotBlank() }?.let { tags.add(it.lowercase()) }
        } catch (e: Exception) {
            Log.w("MetadataRepo", "MusicBrainz tags failed for '$artist': ${e.message}")
        }

        tagCache.put(key, tags)
        tags
    }

    private suspend fun fetchMusicBrainzArtist(query: String): JSONObject? = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val request = Request.Builder()
            .url("https://musicbrainz.org/ws/2/artist/?query=$encoded&fmt=json&limit=1")
            .header("User-Agent", "Msuci/1.0 ( musicplayer@example.com )")
            .header("Accept", "application/json")
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) null
            else runCatching { JSONObject(response.body?.string().orEmpty()).optJSONArray("artists")?.optJSONObject(0) }.getOrNull()
        }
    }

    /**
     * Related artists from Deezer's public API (no key required). This replaces Last.fm's
     * similar-artist graph and is the "connection" signal that keeps the queue on-vibe.
     */
    suspend fun getRelatedArtists(artist: String): List<String> = withContext(Dispatchers.IO) {
        val key = artist.lowercase().trim()
        if (key.isBlank()) return@withContext emptyList()
        relatedArtistCache.get(key)?.let { return@withContext it }

        val result = mutableListOf<String>()
        try {
            val searchUrl = "https://api.deezer.com/search/artist?q=" +
                URLEncoder.encode(artist, "UTF-8") + "&limit=1"
            val artistId = httpGetJson(searchUrl)
                ?.optJSONArray("data")?.optJSONObject(0)?.optLong("id") ?: 0L

            if (artistId > 0L) {
                val related = httpGetJson("https://api.deezer.com/artist/$artistId/related?limit=12")
                val data = related?.optJSONArray("data")
                if (data != null) {
                    for (i in 0 until data.length()) {
                        data.optJSONObject(i)?.optString("name")
                            ?.takeIf { it.isNotBlank() }
                            ?.let { result.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("MetadataRepo", "Deezer related artists failed for '$artist': ${e.message}")
        }

        relatedArtistCache.put(key, result)
        result
    }

    /**
     * Genre tags for a specific track (iTunes catalog). Used to tag the seed song, so the
     * tag vector has something concrete to compare candidates against.
     */
    suspend fun getTrackGenreTags(artist: String, title: String): Set<String> = withContext(Dispatchers.IO) {
        val key = "$artist-$title".lowercase()
        trackGenreCache.get(key)?.let { return@withContext it }

        val tags = mutableSetOf<String>()
        try {
            val term = URLEncoder.encode("$artist $title", "UTF-8")
            val body = httpGetRaw("https://itunes.apple.com/search?term=$term&media=music&entity=song&limit=3")
            val results = JSONObject(body).optJSONArray("results")
            if (results != null) {
                for (i in 0 until results.length()) {
                    val genre = results.optJSONObject(i)?.optString("primaryGenreName").orEmpty()
                    if (genre.isNotBlank()) tags.add(genre.lowercase())
                }
            }
        } catch (e: Exception) {
            Log.w("MetadataRepo", "iTunes genre failed for '$artist - $title': ${e.message}")
        }

        trackGenreCache.put(key, tags)
        tags
    }

    private fun httpGetRaw(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Msuci/1.0")
            .build()
        return okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) "" else response.body?.string().orEmpty()
        }
    }

    private fun httpGetJson(url: String): JSONObject? {
        val body = httpGetRaw(url)
        return if (body.isBlank()) null else runCatching { JSONObject(body) }.getOrNull()
    }

    /**
     * Attempts to find a high-quality album cover from multiple sources in parallel.
     */
    suspend fun getAlbumCover(artist: String, title: String): String? = withContext(Dispatchers.IO) {
        val cacheKey = "$artist-$title".lowercase()
        coverCache.get(cacheKey)?.let { return@withContext it }

        // Start all searches in parallel for maximum speed
        val iTunesJob = async { try { iTunesSearch("$artist $title") ?: iTunesSearch(title) } catch (e: Exception) { null } }
        val lastFmJob = async {
            try {
                val response = lastFmApi.getTrackInfo(artist, title, lastFmApiKey)
                val img = response.track?.album?.image?.find { it.size == "mega" }?.url
                    ?: response.track?.album?.image?.find { it.size == "extralarge" }?.url
                if (!img.isNullOrBlank() && isRealImage(img)) img else null
            } catch (e: Exception) { null }
        }
        val geniusJob = async {
            try {
                val response = geniusApi.search("$artist $title", geniusAccessToken)
                val hit = response.response?.hits?.firstOrNull { 
                    val songTitle = it.result?.title ?: ""
                    songTitle.contains(title, ignoreCase = true) || title.contains(songTitle, ignoreCase = true)
                }
                val img = hit?.result?.songArtThumbnailUrl ?: hit?.result?.primaryArtist?.headerImageUrl
                if (!img.isNullOrBlank() && isRealImage(img)) img else null
            } catch (e: Exception) { null }
        }

        // Race them! Use select to return the FIRST one that finds a valid result
        val result = select<String?> {
            iTunesJob.onAwait { it }
            lastFmJob.onAwait { it }
            geniusJob.onAwait { it }
        } ?: iTunesJob.await() ?: lastFmJob.await() ?: geniusJob.await()

        if (result != null) {
            coverCache.put(cacheKey, result)
        }
        result
    }

    private fun iTunesSearch(query: String): String? {
        try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = "https://itunes.apple.com/search?term=$encodedQuery&media=music&limit=1"
            val request = Request.Builder().url(url).build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body?.string() ?: ""
                    val json = JSONObject(body)
                    val results = json.optJSONArray("results")
                    if (results != null && results.length() > 0) {
                        val result = results.getJSONObject(0)
                        val artwork = result.optString("artworkUrl100", "")
                        if (artwork.isNotBlank()) {
                            return artwork.replace("100x100", "1000x1000")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("MetadataRepo", "iTunes cover fetch failed for $query")
        }
        return null
    }

    private fun isRealImage(url: String): Boolean {
        val placeholders = listOf(
            "default_album",
            "default_cover",
            "2a96cbd8b46e442fc41c2b86b821562f", // Last.fm star
            "noimage",
            "blank"
        )
        return placeholders.none { url.contains(it) }
    }

    suspend fun getArtistImage(artist: String): String? = withContext(Dispatchers.IO) {
        val cacheKey = artist.lowercase().trim()
        if (cacheKey.isBlank()) return@withContext null
        artistCache.get(cacheKey)?.let { return@withContext it }

        // Deezer artist artwork (free, no key). Last.fm/Genius are Pro/403-gated now, so
        // try Deezer first and only fall back to them when it has no match.
        val deezerImg = try {
            val url = "https://api.deezer.com/search/artist?q=" +
                URLEncoder.encode(artist, "UTF-8") + "&limit=5"
            val data = httpGetJson(url)?.optJSONArray("data")
            var chosen: JSONObject? = null
            if (data != null) {
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    if (item.optString("name").equals(artist, ignoreCase = true)) {
                        chosen = item
                        break
                    }
                }
                if (chosen == null && data.length() > 0) {
                    val first = data.optJSONObject(0)
                    val firstLower = first?.optString("name").orEmpty().lowercase()
                    val artistLower = artist.lowercase()
                    if (firstLower.isNotBlank() &&
                        (firstLower.contains(artistLower) || artistLower.contains(firstLower))) {
                        chosen = first
                    }
                }
            }
            chosen?.optString("picture_big")?.takeIf { it.isNotBlank() && isRealImage(it) }
                ?: chosen?.optString("picture_medium")?.takeIf { it.isNotBlank() && isRealImage(it) }
        } catch (e: Exception) { null }

        if (!deezerImg.isNullOrBlank()) {
            artistCache.put(cacheKey, deezerImg)
            return@withContext deezerImg
        }

        val lastFmJob = async {
            try {
                val response = lastFmApi.getArtistInfo(artist, lastFmApiKey)
                val img = response.artist?.image?.find { it.size == "extralarge" }?.url
                    ?: response.artist?.image?.find { it.size == "large" }?.url
                    ?: response.artist?.image?.firstOrNull { it.url.isNotBlank() }?.url
                if (!img.isNullOrBlank() && isRealImage(img)) img else null
            } catch (e: Exception) { null }
        }

        val geniusJob = async {
            try {
                val response = geniusApi.search(artist, geniusAccessToken)
                val hit = response.response?.hits?.firstOrNull { 
                    it.result?.primaryArtist?.name?.equals(artist, ignoreCase = true) == true 
                } ?: response.response?.hits?.firstOrNull {
                    it.result?.primaryArtist?.name?.contains(artist, ignoreCase = true) == true
                }
                val img = hit?.result?.primaryArtist?.imageUrl
                if (!img.isNullOrBlank() && isRealImage(img)) img else null
            } catch (e: Exception) { null }
        }

        val result = select<String?> {
            lastFmJob.onAwait { it }
            geniusJob.onAwait { it }
        } ?: lastFmJob.await() ?: geniusJob.await()

        if (result != null) {
            artistCache.put(cacheKey, result)
        }
        result
    }
}
