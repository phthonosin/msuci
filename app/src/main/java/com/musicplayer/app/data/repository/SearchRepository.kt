package com.musicplayer.app.data.repository

import com.musicplayer.app.data.remote.api.YouTubeMusicApiService
import com.musicplayer.app.data.remote.api.YouTubeSearchRequestBody
import com.musicplayer.app.data.remote.api.YouTubeBrowseRequestBody
import com.musicplayer.app.data.remote.api.YouTubeNextRequestBody
import com.musicplayer.app.data.remote.api.YouTubeMusicRenderer
import com.musicplayer.app.data.remote.api.YouTubeSearchResponse
import com.musicplayer.app.data.model.Song
import com.musicplayer.app.util.YoutubeDlUtil
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import javax.inject.Inject
import javax.inject.Singleton
import android.util.Log
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull

@Singleton
class SearchRepository @Inject constructor(
    private val metadataRepository: MetadataRepository,
    private val youtubeMusicApi: YouTubeMusicApiService
) {
    private val TAG = "SearchRepository"

    companion object {
        private val CLEAN_METADATA_REGEX = Regex("""(?i)\(\s*official.*?\s*\)|\[\s*official.*?\s*\]|\(\s*video.*?\s*\)|\[\s*video.*?\s*\]|\(\s*lyrics.*?\s*\)|\[\s*lyrics.*?\s*\]|\(\s*audio.*?\s*\)|\[\s*audio.*?\s*\]|\(\s*hd.*?\s*\)|\[\s*hd.*?\s*\]|\(\s*4k.*?\s*\)|\[\s*4k.*?\s*\]|official|video|music|lyrics|audio|hd|4k|ft\..+|feat\..+""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
    
    suspend fun searchSongs(query: String): List<Song> = searchSongsFlow(query).lastOrNull() ?: emptyList()

    /**
     * Fast, metadata-free InnerTube search. No enrichment, no yt-dlp fallback.
     * Used for recommendation/discovery fan-out where only an id + title is needed and
     * spawning a yt-dlp process per query would dominate latency.
     */
    suspend fun quickSearch(query: String, limit: Int = 8): List<Song> = withContext(Dispatchers.IO) {
        try {
            withTimeoutOrNull(3500) {
                searchInnerTube(query).take(limit)
            } ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "quickSearch failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * Optimized search flow that emits raw results instantly, then enriched ones.
     */
    fun searchSongsFlow(query: String): Flow<List<Song>> = flow {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) {
            emit(emptyList())
            return@flow
        }
        
        Log.d(TAG, "Searching for: $cleanQuery")
        
        // Step 1: Try Fast InnerTube Search (Songs Filter + General Search)
        val ytMusicResults = try {
            withTimeoutOrNull(6000) {
                searchInnerTube(cleanQuery)
            }
        } catch (e: Exception) {
            Log.e(TAG, "InnerTube search failed", e)
            null
        }

        if (!ytMusicResults.isNullOrEmpty()) {
            emit(ytMusicResults)
            // Enrichment with high-res metadata
            val enriched = enrichMetadata(ytMusicResults, cleanQuery)
            if (enriched.isNotEmpty()) {
                emit(enriched)
            }
            return@flow
        }

        // Step 2: Fallback to YoutubeDlUtil (YT-DLP Search)
        try {
            val rawResults = withTimeoutOrNull(20000) {
                YoutubeDlUtil.search(null, cleanQuery)
            } ?: emptyList()

            if (rawResults.isNotEmpty()) {
                emit(rawResults)
                val enrichedResults = enrichMetadata(rawResults, cleanQuery)
                if (enrichedResults.isNotEmpty()) {
                    emit(enrichedResults)
                }
            } else {
                emit(emptyList())
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Fallback search failed: ${e.message}")
            emit(emptyList())
        }
    }

    private suspend fun searchInnerTube(query: String): List<Song> = withContext(Dispatchers.IO) {
        val songs = mutableListOf<Song>()

        // 1. Try YouTube Music Songs Filter
        try {
            val response = youtubeMusicApi.searchSongs(
                YouTubeSearchRequestBody(
                    query = query,
                    params = "EgWKAQIIAWoKEAoIExIEEAEQCQ==" // Filter for Songs
                )
            )
            extractSongsFromSearchResponse(response, songs)
        } catch (e: Exception) {
            Log.w(TAG, "InnerTube Songs filter search failed: ${e.message}")
        }

        // 2. Fallback to General YouTube Music Search if Songs filter yielded no results
        if (songs.isEmpty()) {
            try {
                val generalResponse = youtubeMusicApi.searchSongs(
                    YouTubeSearchRequestBody(query = query)
                )
                extractSongsFromSearchResponse(generalResponse, songs)
            } catch (e: Exception) {
                Log.w(TAG, "InnerTube general search failed: ${e.message}")
            }
        }

        songs.distinctBy { it.id }
    }

    private fun extractSongsFromSearchResponse(response: YouTubeSearchResponse, outSongs: MutableList<Song>) {
        response.contents?.tabbedSearchResults?.tabs?.firstOrNull()
            ?.tabRenderer?.content?.sectionList?.contents?.forEach { section ->
                // "Songs" filter results come back as a musicShelfRenderer...
                section.musicShelf?.contents?.forEach { item ->
                    extractSongFromRenderer(item.musicResponsiveListItemRenderer)?.let { outSongs.add(it) }
                }
                // ...while a general/unfiltered search returns itemSectionRenderer entries.
                section.itemSectionRenderer?.contents?.forEach { item ->
                    extractSongFromRenderer(item.musicResponsiveListItemRenderer)?.let { outSongs.add(it) }
                }
            }
    }

    suspend fun getAlbumSongs(albumId: String): List<Song> = withContext(Dispatchers.IO) {
        try {
            val response = youtubeMusicApi.getBrowse(YouTubeBrowseRequestBody(browseId = albumId))
            val songs = mutableListOf<Song>()
            
            response.contents?.singleColumnBrowseResults?.tabs?.firstOrNull()
                ?.tabRenderer?.content?.sectionList?.contents?.forEach { section ->
                    section.musicShelf?.contents?.forEach { item ->
                        extractSongFromRenderer(item.musicResponsiveListItemRenderer)?.let { songs.add(it) }
                    }
                }
            songs
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get album songs", e)
            emptyList()
        }
    }

    suspend fun getArtistSongs(artistId: String): List<Song> = withContext(Dispatchers.IO) {
        try {
            val response = youtubeMusicApi.getBrowse(YouTubeBrowseRequestBody(browseId = artistId))
            val songs = mutableListOf<Song>()

            response.contents?.singleColumnBrowseResults?.tabs?.forEach { tab ->
                tab.tabRenderer?.content?.sectionList?.contents?.forEach { section ->
                    section.musicShelf?.contents?.forEach { item ->
                        extractSongFromRenderer(item.musicResponsiveListItemRenderer)?.let { songs.add(it) }
                    }
                }
            }

            if (songs.isEmpty()) {
                response.contents?.sectionListRenderer?.contents?.forEach { section ->
                    section.musicShelf?.contents?.forEach { item ->
                        extractSongFromRenderer(item.musicResponsiveListItemRenderer)?.let { songs.add(it) }
                    }
                }
            }

            songs
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get artist songs", e)
            emptyList()
        }
    }

    suspend fun getRecommendations(videoId: String): List<Song> = withContext(Dispatchers.IO) {
        try {
            // The watch-next queue alone only returns the seed plus one item. Asking for the
            // track's auto-mix radio (RDAMVM<videoId>) returns the full ~50 track mix, which
            // is what discovery needs.
            val response = youtubeMusicApi.getNext(
                YouTubeNextRequestBody(videoId = videoId, playlistId = "RDAMVM$videoId")
            )
            val songs = mutableListOf<Song>()

            val tabs = response.contents?.singleColumnMusicWatchNextResults?.tabbedRenderer
                ?.watchNextTabbedResults?.tabs.orEmpty()

            // The YouTube Music "up next" queue lives inside the musicQueueRenderer tab.
            tabs.forEach { tab ->
                tab.tabRenderer?.content?.musicQueueRenderer?.content?.playlistPanelRenderer
                    ?.contents?.forEach { item ->
                        val renderer = item.playlistPanelVideoRenderer ?: return@forEach
                        val id = renderer.videoId ?: return@forEach
                        if (songs.any { it.id == id }) return@forEach

                        val title = renderer.title?.runs?.joinToString("") { it.text ?: "" } ?: "Unknown"
                        val bylineRuns = renderer.longBylineText?.runs ?: emptyList()
                        val artist = bylineRuns.firstOrNull()?.text?.trim() ?: "Unknown Artist"

                        val thumbnails = renderer.thumbnail?.musicThumbnailRenderer?.thumbnail?.thumbnails
                        val rawThumb = thumbnails?.maxByOrNull { (it.width ?: 0) * (it.height ?: 0) }?.url
                        val thumbnailUrl = when {
                            rawThumb == null -> "https://i.ytimg.com/vi/$id/hqdefault.jpg"
                            rawThumb.contains("googleusercontent.com") ->
                                rawThumb.replace(Regex("=w\\d+-h\\d+.*"), "=w1200-h1200-l90-rj")
                            rawThumb.contains("ytimg.com") -> "https://i.ytimg.com/vi/$id/maxresdefault.jpg"
                            else -> rawThumb
                        }

                        songs.add(
                            Song(
                                id = id,
                                title = title.trim(),
                                artist = artist,
                                album = "YouTube",
                                duration = parseClockDuration(renderer.lengthText?.runs?.joinToString("") { it.text ?: "" }),
                                thumbnailUrl = thumbnailUrl,
                                streamUrl = "https://www.youtube.com/watch?v=$id"
                            )
                        )
                    }
            }

            songs
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get recommendations", e)
            emptyList()
        }
    }

    /** Parses "3:34" / "1:02:03" style durations into milliseconds. */
    private fun parseClockDuration(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        val parts = text.trim().split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000
            2 -> (parts[0] * 60 + parts[1]) * 1000
            1 -> parts[0] * 1000
            else -> 0L
        }
    }

    suspend fun getLyrics(videoId: String): String = withContext(Dispatchers.IO) {
        try {
            val nextResponse = youtubeMusicApi.getNext(YouTubeNextRequestBody(videoId = videoId))
            val lyricsBrowseId = nextResponse.contents?.singleColumnMusicWatchNextResults?.tabbedRenderer
                ?.watchNextTabbedResults?.tabs?.find { tab ->
                    tab.tabRenderer?.title?.runs?.any { it.text == "LYRICS" } == true
                }?.tabRenderer?.endpoint?.browseEndpoint?.browseId ?: return@withContext ""

            val lyricsResponse = youtubeMusicApi.getBrowse(YouTubeBrowseRequestBody(browseId = lyricsBrowseId))
            val lyricsRawLines = mutableListOf<String>()
            
            lyricsResponse.contents?.sectionListRenderer?.contents?.forEach { section ->
                section.musicDescriptionShelf?.description?.runs?.forEach { run ->
                    run.text?.let { text ->
                        lyricsRawLines.add(text)
                    }
                }
            }
            
            lyricsRawLines.joinToString("\n")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get lyrics for $videoId", e)
            ""
        }
    }

    private fun extractSongFromRenderer(renderer: YouTubeMusicRenderer?): Song? {
        if (renderer == null) return null
        
        val videoId = renderer.playlistItemData?.videoId 
            ?: renderer.navigationEndpoint?.watchEndpoint?.videoId
            ?: renderer.flexColumns?.firstOrNull()?.musicResponsiveListItemFlexColumnRenderer?.text?.runs?.firstOrNull()?.navigationEndpoint?.watchEndpoint?.videoId
            ?: return null
        
        val title = renderer.flexColumns?.getOrNull(0)
            ?.musicResponsiveListItemFlexColumnRenderer?.text?.runs
            ?.joinToString("") { it.text ?: "" } ?: "Unknown"
            
        val artistRowRuns = renderer.flexColumns?.getOrNull(1)
            ?.musicResponsiveListItemFlexColumnRenderer?.text?.runs ?: emptyList()
        
        var artist = "Unknown Artist"
        var album = "YouTube"
        var durationMs = 0L
        
        val artistRowText = artistRowRuns.joinToString("") { it.text ?: "" }
        val parts = artistRowText.split(" • ")
        
        if (parts.isNotEmpty()) {
            artist = parts[0].trim()
            if (parts.size > 1) {
                if (!parts[1].contains(":")) {
                    album = parts[1].trim()
                }
            }
        }
        
        val durationText = parts.lastOrNull() ?: ""
        if (durationText.contains(":")) {
            val timeParts = durationText.split(":").mapNotNull { it.trim().toLongOrNull() }
            durationMs = when (timeParts.size) {
                2 -> (timeParts[0] * 60 + timeParts[1]) * 1000
                3 -> (timeParts[0] * 3600 + timeParts[1] * 60 + timeParts[2]) * 1000
                else -> 0L
            }
        }

        val thumbnails = renderer.thumbnail?.musicThumbnailRenderer?.thumbnail?.thumbnails
        val bestProvided = thumbnails?.maxByOrNull { (it.width ?: 0) * (it.height ?: 0) }?.url
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            
        val thumbnailUrl = when {
            bestProvided.contains("googleusercontent.com") -> {
                bestProvided.replace(Regex("=w\\d+-h\\d+.*"), "=w1200-h1200-l90-rj")
            }
            bestProvided.contains("ytimg.com") -> {
                "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"
            }
            else -> bestProvided
        }

        return Song(
            id = videoId,
            title = title.trim(),
            artist = artist,
            album = album,
            duration = durationMs,
            thumbnailUrl = thumbnailUrl,
            streamUrl = "https://www.youtube.com/watch?v=$videoId"
        )
    }

    private fun isSongValid(song: Song): Boolean {
        val titleLower = song.title.lowercase()
        val artistLower = song.artist.lowercase()
        val combined = "$titleLower $artistLower"

        if (artistLower.contains("d4vd")) return false

        // Filter out non-song long loops / podcasts
        val junkBlacklist = listOf("10 hours", "10 hour", "podcast", "gameplay", "tutorial", "unboxing")
        return junkBlacklist.none { combined.contains(it) }
    }

    private suspend fun enrichMetadata(songs: List<Song>, query: String = ""): List<Song> = coroutineScope {
        val validSongs = songs.filter { isSongValid(it) }
        val pool = if (validSongs.isNotEmpty()) validSongs else songs
        
        pool.map { song ->
            async {
                withTimeoutOrNull(2000) {
                    val (realArtist, realTitle) = extractArtistAndTitle(song.artist, song.title)
                    val albumCover = metadataRepository.getAlbumCover(realArtist, realTitle)
                    if (!albumCover.isNullOrBlank()) {
                        song.copy(thumbnailUrl = albumCover, artist = realArtist, title = realTitle)
                    } else {
                        song
                    }
                } ?: song
            }
        }.awaitAll()
    }

    private fun extractArtistAndTitle(artist: String, title: String): Pair<String, String> {
        val separators = listOf(" - ", " – ", " — ", " | ", ": ", " ~ ")
        val artistLower = artist.lowercase()
        
        for (sep in separators) {
            if (title.contains(sep)) {
                val parts = title.split(sep, limit = 2)
                val part1 = parts[0].trim()
                val part2 = parts[1].trim()
                
                if (part1.isEmpty() || part2.isEmpty()) continue

                val part1Lower = part1.lowercase()
                val part2Lower = part2.lowercase()

                val p1MatchesArtist = part1Lower.contains(artistLower) || artistLower.contains(part1Lower)
                val p2MatchesArtist = part2Lower.contains(artistLower) || artistLower.contains(part2Lower)

                if (p1MatchesArtist && !p2MatchesArtist) {
                    return Pair(part1, cleanMetadata(part2))
                } else if (p2MatchesArtist && !p1MatchesArtist) {
                    return Pair(part2, cleanMetadata(part1))
                }

                val cleanP1 = cleanMetadata(part1)
                val cleanP2 = cleanMetadata(part2)

                if (cleanP1.isNotBlank() && cleanP2.isNotBlank()) {
                    return Pair(cleanP1, cleanP2)
                }
            }
        }
        return Pair(artist, cleanMetadata(title))
    }

    private fun cleanMetadata(text: String): String {
        return text.replace(CLEAN_METADATA_REGEX, "")
            .trim()
            .replace(WHITESPACE_REGEX, " ")
    }
}
