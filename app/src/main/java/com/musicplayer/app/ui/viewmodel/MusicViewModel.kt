package com.musicplayer.app.ui.viewmodel

import android.app.Application
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import androidx.media3.common.util.UnstableApi
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.musicplayer.app.data.local.database.StreamUrlCacheDao
import com.musicplayer.app.data.local.database.entity.StreamUrlCacheEntity
import com.musicplayer.app.data.model.Playlist
import com.musicplayer.app.data.model.Song
import com.musicplayer.app.data.model.LyricLine
import com.musicplayer.app.data.model.PlayerState
import com.musicplayer.app.data.repository.LyricsRepository
import com.musicplayer.app.data.repository.MetadataRepository
import com.musicplayer.app.data.repository.PlaylistRepository
import com.musicplayer.app.data.repository.SearchRepository
import com.musicplayer.app.data.repository.SongRepository
import com.musicplayer.app.data.repository.NotificationRepository
import com.musicplayer.app.playback.MusicPlayer
import com.musicplayer.app.util.YoutubeDlUtil
import com.musicplayer.app.util.LyricsParser
import com.musicplayer.app.worker.DownloadScheduler
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import java.util.UUID
import java.io.File
import javax.inject.Inject

@OptIn(UnstableApi::class)
@HiltViewModel
class MusicViewModel @Inject constructor(
    application: Application,
    private val musicPlayer: MusicPlayer,
    private val lyricsRepository: LyricsRepository,
    private val metadataRepository: MetadataRepository,
    private val playlistRepository: PlaylistRepository,
    private val songRepository: SongRepository,
    private val notificationRepository: NotificationRepository,
    private val searchRepository: SearchRepository,
    private val streamUrlCacheDao: StreamUrlCacheDao,
    private val downloadScheduler: DownloadScheduler
) : AndroidViewModel(application) {

    companion object {
        private const val PLAYER_CLIENTS_COUNT = 3
        private val METADATA_CLEAN_REGEX = Regex("""(?i)\(\s*official.*?\s*\)|\[\s*official.*?\s*\]|\(\s*video.*?\s*\)|\[\s*video.*?\s*\]|\(\s*lyrics.*?\s*\)|\[\s*lyrics.*?\s*\]|\(\s*audio.*?\s*\)|\[\s*audio.*?\s*\]|\(\s*hd.*?\s*\)|\[\s*hd.*?\s*\]|\(\s*4k.*?\s*\)|\[\s*4k.*?\s*\]|official|video|music|lyrics|audio|hd|4k|ft\..+|feat\..+""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        
        private val GENERIC_TAGS = setOf(
            "pop", "rock", "dance", "english", "music", "songs", "soundtrack", "ost",
            "all", "favorite", "favourites", "male vocalists", "female vocalists",
            "awesome", "love", "beautiful", "chill", "spotify", "top", "hits", "seen live"
        )

        private val verificationClient = okhttp3.OkHttpClient.Builder()
            .connectTimeout(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            // Probe over IPv4 only, matching the playback path. yt-dlp mints googlevideo
            // URLs bound to the extracting IPv4 address, so an IPv6 probe/playback gets 403.
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String): List<java.net.InetAddress> {
                    val all = okhttp3.Dns.SYSTEM.lookup(hostname)
                    return all.filterIsInstance<java.net.Inet4Address>().ifEmpty { all }
                }
            })
            .build()
    }

    private val instanceId = UUID.randomUUID().toString().take(4)

    private val _activePlaylist = MutableStateFlow<List<Song>?>(null)
    var activePlaylist: List<Song>?
        get() = _activePlaylist.value
        set(value) { _activePlaylist.value = value }

    private var mergedPlaylist: List<Song>? = null
    private var mergedCurrentId: String? = null
    private var mergedBaseQueue: List<Song>? = null
    private var mergedQueue: List<Song>? = null

    val playerState: StateFlow<PlayerState> = combine(
        musicPlayer.playerState,
        _activePlaylist
    ) { baseState, playlist ->
        if (playlist.isNullOrEmpty() || baseState.currentSong == null) {
            baseState
        } else {
            val currentId = baseState.currentSong.id
            // Reuse the merged queue across progress-only ticks (10/sec).
            val cached = mergedQueue
            if (cached != null &&
                mergedPlaylist === playlist &&
                mergedCurrentId == currentId &&
                mergedBaseQueue === baseState.queue
            ) {
                baseState.copy(queue = cached)
            } else {
                val currentIndex = playlist.indexOfFirst { it.id == currentId }
                if (currentIndex != -1) {
                    val remainingPlaylistSongs = playlist.drop(currentIndex + 1)
                    val combinedQueue = (baseState.queue + remainingPlaylistSongs).distinctBy { it.id }
                    mergedPlaylist = playlist
                    mergedCurrentId = currentId
                    mergedBaseQueue = baseState.queue
                    mergedQueue = combinedQueue
                    baseState.copy(queue = combinedQueue)
                } else {
                    baseState
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PlayerState())

    /**
     * Player state without high-frequency progress ticks. Screens collect this so
     * playback progress doesn't recompose entire screen trees 10 times per second.
     */
    val playerUiState: StateFlow<PlayerState> = playerState
        .map { it.copy(progress = 0L, duration = 0L) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PlayerState())

    private val _lyrics = MutableStateFlow<String?>(null)
    val lyrics: StateFlow<String?> = _lyrics.asStateFlow()

    private val _syncedLyrics = MutableStateFlow<List<LyricLine>?>(null)
    val syncedLyrics: StateFlow<List<LyricLine>?> = _syncedLyrics.asStateFlow()

    val currentLyricIndex: StateFlow<Int> = combine(playerState, _syncedLyrics) { state, lines ->
        if (lines.isNullOrEmpty()) -1
        else {
            // Offset progress by 200ms to compensate for UI/Animation lag
            val adjustedProgress = state.progress + 200
            lines.indexOfLast { it.time <= adjustedProgress }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), -1)

    private val _albumCoverUrl = MutableStateFlow<Any?>(null)
    val albumCoverUrl: StateFlow<Any?> = _albumCoverUrl.asStateFlow()

    private val _isFavorite = MutableStateFlow(false)
    val isFavorite: StateFlow<Boolean> = _isFavorite.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    private val _isDownloading = MutableStateFlow<Set<String>>(emptySet())
    val isDownloading: StateFlow<Set<String>> = _isDownloading.asStateFlow()

    private val _downloadMessage = MutableSharedFlow<String>()
    val downloadMessage = _downloadMessage.asSharedFlow()

    private val favoritesPlaylistId = "favorites_playlist"
    private val downloadsPlaylistId = "downloads_playlist"

    private var metadataFetchJob: Job? = null
    private var discoveryJob: Job? = null
    private var playlistLoadingJob: Job? = null
    private var playbackJob: Job? = null
    
    private var lastDiscoverySeedId: String? = null
    private val playedSongHistory = mutableListOf<Song>()
    private val failedSongIds = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )
    private val processingIds = MutableStateFlow<Set<String>>(emptySet())
    private val fetchingMetadataIds = MutableStateFlow<Set<String>>(emptySet())
    private val prefetchJobMap = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val prefetchMutex = Mutex()
    private val languageIdentifier: LanguageIdentifier = LanguageIdentification.getClient()

    @kotlin.OptIn(ExperimentalCoroutinesApi::class)
    private val extractionDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val pipedVideoCache = mutableMapOf<String, Song>()

    private val _sleepTimerRemaining = MutableStateFlow<Long?>(null)
    val sleepTimerRemaining: StateFlow<Long?> = _sleepTimerRemaining.asStateFlow()

    private val backgroundQueueJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    // Coalesces concurrent URL resolutions for the same song so a prefetch, a queue
    // load and a direct play don't each spawn their own (slow) yt-dlp process. A direct
    // play upgrades an in-flight background prefetch so it never waits behind the
    // background extraction queue.
    private data class PendingResolution(
        val deferred: Deferred<String?>,
        val priority: Boolean
    )
    private val resolvingLock = Any()
    private val resolvingUrls = java.util.concurrent.ConcurrentHashMap<String, PendingResolution>()

    private fun cancelBackgroundQueuing() {
        Log.d("MusicViewModel", "Cancelling all background queuing and discovery")
        // Snapshot: cancel() can synchronously fire completion handlers that remove
        // entries from these maps, which must not happen mid-iteration.
        backgroundQueueJobs.values.toList().forEach { it.cancel() }
        backgroundQueueJobs.clear()

        prefetchJobMap.values.toList().forEach { it.cancel() }
        prefetchJobMap.clear()
        
        discoveryJob?.cancel()
        discoveryJob = null
        playlistLoadingJob?.cancel()
        playlistLoadingJob = null
    }

    private suspend fun detectLanguage(text: String): String? = suspendCancellableCoroutine { continuation ->
        languageIdentifier.identifyLanguage(text)
            .addOnSuccessListener { languageCode ->
                if (languageCode == "und") {
                    continuation.resume(null)
                } else {
                    continuation.resume(languageCode)
                }
            }
            .addOnFailureListener {
                continuation.resume(null)
            }
    }

    private fun mapLanguageCodeToName(code: String): String? {
        return when (code) {
            "en" -> "english"
            "ta" -> "tamil"
            "hi" -> "hindi"
            "te" -> "telugu"
            "ml" -> "malayalam"
            "pa" -> "punjabi"
            "bn" -> "bengali"
            "mr" -> "marathi"
            "kn" -> "kannada"
            "ko" -> "korean"
            "ja" -> "japanese"
            "zh" -> "chinese"
            "es" -> "spanish"
            "fr" -> "french"
            "de" -> "german"
            "it" -> "italian"
            "pt" -> "portuguese"
            "ar" -> "arabic"
            "tr" -> "turkish"
            "ru" -> "russian"
            "th" -> "thai"
            "vi" -> "vietnamese"
            "id" -> "indonesian"
            else -> null
        }
    }

    private fun getTitleKey(artist: String, title: String): String {
        val separators = listOf(" - ", " – ", " — ", " | ", ": ", " ~ ")
        var firstPart = title
        for (sep in separators) {
            if (title.contains(sep)) {
                firstPart = title.split(sep, limit = 2)[0].trim()
                break
            }
        }
        
        // Clean metadata thoroughly for the final identity check
        var cleaned = firstPart.lowercase()
        
        // Remove specific noise words requested
        val noiseWords = listOf(
            "8k", "4k", "hd", "uhd", "full video", "video song", "lyrical video", 
            "lyrics song", "tamil song", "hindi song", "telugu song", "official", 
            "lyrics", "video", "audio", "song", "1080p", "720p"
        )
        
        for (word in noiseWords) {
            cleaned = cleaned.replace(word, "")
        }

        // Final polishing: remove special chars and extra spaces
        return cleaned.replace(Regex("[^a-z0-9\\s]"), "")
            .trim()
            .replace(WHITESPACE_REGEX, " ")
    }

    private fun getTagWeight(tagName: String): Double {
        val clean = tagName.lowercase().trim()
        return if (clean in GENERIC_TAGS) 0.15 else 1.0
    }

    private fun computeWeightedTagSimilarity(
        candidateTags: Set<String>, 
        seedTags: Set<String>
    ): Double {
        if (candidateTags.isEmpty() || seedTags.isEmpty()) return 0.0
        val common = candidateTags.intersect(seedTags)
        if (common.isEmpty()) return 0.0
        
        val commonWeightSum = common.sumOf { getTagWeight(it) }
        val candidateNorm = Math.sqrt(candidateTags.sumOf { val w = getTagWeight(it); w * w })
        val seedNorm = Math.sqrt(seedTags.sumOf { val w = getTagWeight(it); w * w })
        
        if (candidateNorm == 0.0 || seedNorm == 0.0) return 0.0
        return commonWeightSum / (candidateNorm * seedNorm)
    }

    private fun computeArtistCooldownPenalty(candidateArtist: String, seedArtist: String): Double {
        val cleanCandidate = candidateArtist.lowercase().trim()
        val cleanSeed = seedArtist.lowercase().trim()
        
        if (cleanCandidate == cleanSeed) {
            return 0.45 // Same artist as seed track gets a repetition penalty
        }
        
        val recentArtists = playedSongHistory.take(10).map { it.artist.lowercase().trim() }
        val matches = recentArtists.count { it == cleanCandidate }
        
        return when {
            matches >= 2 -> 0.3  // Played multiple times recently -> heavy penalty
            matches == 1 -> 0.6  // Played once recently -> moderate penalty
            else -> 1.0          // Fresh artist
        }
    }

    private fun isSongValidForQueuing(song: Song): Boolean {
        if (failedSongIds.contains(song.id)) return false
        val titleLower = song.title.lowercase()
        val artistLower = song.artist.lowercase()
        val combined = "$titleLower $artistLower"
        
        if (artistLower.contains("d4vd")) return false
        
        // Only reject non-song video formats (NOT "official video"/"music video" — those are normal songs on YouTube)
        val nonSongBlacklist = listOf("behind the scenes", "making of", "interview", "react", "explained")
        if (nonSongBlacklist.any { combined.contains(it) }) return false

        val blacklist = listOf("top 10", "trending", "1 hour", "full album", "compilation", "playlist", "parody", "live")
        return blacklist.none { combined.contains(it) }
    }

    val favoriteSongIds: StateFlow<Set<String>> = playlistRepository.getSongsInPlaylist(favoritesPlaylistId)
        .map { songs -> songs.map { it.id }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val allPlaylists: StateFlow<List<Playlist>> = playlistRepository.getAllPlaylists()
        .map { list -> list.filter { it.id != downloadsPlaylistId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val downloadedSongIds: StateFlow<Set<String>> = songRepository.getDownloadedSongs()
        .map { songs -> songs.map { it.id }.toSet() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    init {
        Log.d("MusicViewModel", "Initializing MusicViewModel [$instanceId]")
        
        combine(
            playerState.map { it.currentSong?.id }.distinctUntilChanged(),
            favoriteSongIds
        ) { currentId, favoriteIds ->
            currentId != null && favoriteIds.contains(currentId)
        }.onEach { isFav ->
            _isFavorite.value = isFav
        }.launchIn(viewModelScope)
        
        // Single downloadedSongIds observer — updates cached URLs to local paths when downloads complete
        downloadedSongIds.onEach { downloadedIds ->
            val currentQueue = playerState.value.queue
            val currentSong = playerState.value.currentSong
            
            val allActiveIds = currentQueue.map { it.id }.toMutableSet()
            currentSong?.id?.let { allActiveIds.add(it) }
            
            for (id in allActiveIds) {
                if (downloadedIds.contains(id)) {
                    val cachedUrl = musicPlayer.getCachedUrl(id)
                    if (cachedUrl != null && cachedUrl.startsWith("http")) {
                        viewModelScope.launch {
                            val localPath = songRepository.getSongById(id)?.localPath
                            if (localPath != null && File(localPath).exists()) {
                                musicPlayer.cacheStreamUrl(id, localPath)
                                musicPlayer.updateSongUrl(id, localPath)
                            }
                        }
                    }
                }
            }
        }.launchIn(viewModelScope)

        viewModelScope.launch {
            playlistRepository.createPlaylist("Favorite Songs", "Your liked tracks", favoritesPlaylistId)
            playlistRepository.createPlaylist("Downloads", "Your downloaded tracks", downloadsPlaylistId)
        }

        playerState.map { it.currentSong }
            .distinctUntilChanged { old, new -> old?.id == new?.id }
            .onEach { song ->
                metadataFetchJob?.cancel()
                if (song != null) {
                    songRepository.addRecentSong(song)
                    _lyrics.value = "Searching for lyrics..."
                    _syncedLyrics.value = null
                    
                    // Add to played history (keep last 20 to be safe, though user asked for 10)
                    playedSongHistory.add(0, song)
                    if (playedSongHistory.size > 20) {
                        playedSongHistory.removeAt(playedSongHistory.size - 1)
                    }
                    
                    // Check if we already have a high-res thumbnail in the DB or a local one
                    val savedSong = songRepository.getSongById(song.id)
                    
                    // Offline check: Priority to local file if it exists
                    val localThumb = File(getApplication<Application>().getExternalFilesDir(null), "music_storage/${song.id}.jpg")
                    
                    val initialThumbnail: Any? = if (localThumb.exists()) {
                        localThumb
                    } else if (savedSong != null && isHighRes(savedSong.thumbnailUrl)) {
                        savedSong.thumbnailUrl
                    } else {
                        val original = song.thumbnailUrl
                        if (original.isBlank() && song.id.length == 11) {
                            "https://img.youtube.com/vi/${song.id}/hqdefault.jpg"
                        } else {
                            original.replace("default.jpg", "hqdefault.jpg")
                                    .replace("sddefault.jpg", "hqdefault.jpg")
                        }
                    }
                    
                    _albumCoverUrl.value = initialThumbnail
                    
                    metadataFetchJob = viewModelScope.launch {
                        launch { fetchLyrics(song) }
                        launch { fetchSongMetadata(song) }
                    }
                } else {
                    _lyrics.value = null
                    _syncedLyrics.value = null
                    _albumCoverUrl.value = null
                }
            }.launchIn(viewModelScope)

        // Proactive queue URL refresh: ensure next 2 songs have fresh URLs without
        // flooding the extractor.
        playerState.map { it.currentSong?.id to it.queue }
            .distinctUntilChanged { old, new -> old.first == new.first && old.second.map { it.id } == new.second.map { it.id } }
            .onEach { (_, queue) ->
                if (queue.isNotEmpty()) {
                    viewModelScope.launch {
                        queue.take(2).forEach { song ->
                            val cached = musicPlayer.getCachedUrl(song.id)
                            if (cached == null || cached.startsWith("http")) {
                                val freshUrl = resolveStreamUrl(song, isPriority = false)
                                if (freshUrl != null) {
                                    musicPlayer.updateSongUrl(song.id, freshUrl)
                                }
                            }
                        }
                    }
                }
            }.launchIn(viewModelScope)

        playerState.map { it.currentSong?.id to it.isLoading }
            .distinctUntilChanged()
            .onEach { (songId, isLoading) ->
                if (songId == null || isLoading) return@onEach
                
                val currentSong = playerState.value.currentSong ?: return@onEach
                val actualQueue = musicPlayer.playerState.value.queue

                if (activePlaylist != null) {
                    val playlist = activePlaylist ?: return@onEach
                    val currentIndex = playlist.indexOfFirst { it.id == songId }
                    
                    if (currentIndex != -1) {
                        val songsToLoad = mutableListOf<Song>()
                        var lookAhead = 1
                        while (songsToLoad.size < 8 && currentIndex + lookAhead < playlist.size) {
                            val nextSong = playlist[currentIndex + lookAhead]
                            if (actualQueue.none { it.id == nextSong.id }) {
                                songsToLoad.add(nextSong)
                            }
                            lookAhead++
                        }

                        if (songsToLoad.isNotEmpty()) {
                            viewModelScope.launch {
                                for (nextSongToLoad in songsToLoad) {
                                    loadAndQueueNext(nextSongToLoad, bypassValidation = true)
                                }
                            }
                        }

                        val remainingInPlaylist = playlist.size - 1 - currentIndex
                        if (remainingInPlaylist == 0 && actualQueue.isEmpty() && playerState.value.repeatMode == 0 && lastDiscoverySeedId != songId) {
                            lastDiscoverySeedId = songId
                            discoveryJob?.cancel()
                            discoveryJob = viewModelScope.launch {
                                performSmartOneByOneDiscovery(currentSong)
                            }
                        }
                    }
                } else if (lastDiscoverySeedId != songId) {
                    lastDiscoverySeedId = songId
                    discoveryJob?.cancel()
                    discoveryJob = viewModelScope.launch {
                        performSmartOneByOneDiscovery(currentSong)
                    }
                }
            }.launchIn(viewModelScope)
            
        viewModelScope.launch {
            WorkManager.getInstance(getApplication())
                .getWorkInfosByTagLiveData("download_task")
                .asFlow()
                .collect { workInfos: List<WorkInfo> ->
                    val progressMap = mutableMapOf<String, Float>()
                    val activeIds = mutableSetOf<String>()
                    
                    for (info in workInfos) {
                        val songId = info.tags.find { it.startsWith("id_") }?.removePrefix("id_") ?: continue
                        
                        when (info.state) {
                            WorkInfo.State.RUNNING, WorkInfo.State.ENQUEUED -> {
                                activeIds.add(songId)
                                val progress = info.progress.getFloat("progress", 0f)
                                progressMap[songId] = progress
                            }
                            WorkInfo.State.SUCCEEDED -> {
                                if (_isDownloading.value.contains(songId)) {
                                    _downloadMessage.emit("the song has been downloaded")
                                }
                            }
                            else -> {}
                        }
                    }
                    _downloadProgress.value = progressMap
                    _isDownloading.value = activeIds
                }
        }
    }

    fun isHighRes(url: String): Boolean {
        return url.startsWith("http") && !url.contains("ytimg.com") && !url.contains("youtube.com")
    }

    private fun loadAndQueueNext(song: Song, bypassValidation: Boolean = false) {
        if (processingIds.value.contains(song.id)) return
        val actualQueue = musicPlayer.playerState.value.queue
        if (actualQueue.any { it.id == song.id }) return
        if (actualQueue.size >= 50) return
        
        if (!bypassValidation) {
            if (!isSongValidForQueuing(song)) return
            
            val candidateKey = getTitleKey(song.artist, song.title)
            // Check against current song
            playerState.value.currentSong?.let { current ->
                if (getTitleKey(current.artist, current.title) == candidateKey) {
                    Log.d("Qwali4", "Queue Filter: Skipping variant of current song: ${song.title}")
                    return
                }
            }
            // Check against existing queue
            if (actualQueue.any { getTitleKey(it.artist, it.title) == candidateKey }) {
                Log.d("Qwali4", "Queue Filter: Skipping duplicate in queue: ${song.title}")
                return
            }
        }
        
        processingIds.update { it + song.id }
        
        val job = viewModelScope.launch(Dispatchers.IO) {
            try {
                // Background queuing should wait if something is already loading to prioritize bandwidth
                // But we don't want to hold a mutex while delaying
                while (playerState.value.isLoading) {
                    delay(500)
                    yield() // Check for cancellation
                }

                val (realArtist, realTitle) = extractArtistAndTitle(song.artist, song.title)
                val cleanedSong = song.copy(artist = realArtist, title = realTitle)
                
                val streamUrl = resolveStreamUrl(cleanedSong)
                if (streamUrl != null) {
                    musicPlayer.cacheStreamUrl(song.id, streamUrl)
                    withContext(Dispatchers.Main) {
                        musicPlayer.addToQueue(cleanedSong)
                    }
                } else {
                    Log.w("Qwali4", "Failed to resolve stream for ${song.title}, marking as failed")
                    failedSongIds.add(song.id)
                }
            } catch (e: CancellationException) {
                Log.d("MusicViewModel", "Background queue job cancelled for: ${song.title}")
            } catch (e: Exception) {
                Log.e("Qwali4", "[$instanceId] Error resolving next song", e)
            } finally {
                processingIds.update { it - song.id }
            }
        }
        
        backgroundQueueJobs[song.id] = job
        job.invokeOnCompletion { backgroundQueueJobs.remove(song.id) }
    }

    fun prefetchStreamUrl(song: Song) {
        if (musicPlayer.getCachedUrl(song.id) != null) return
        if (prefetchJobMap.containsKey(song.id)) return

        prefetchJobMap[song.id] = viewModelScope.launch(Dispatchers.IO) {
            try {
                Log.d("MusicViewModel", "Prefetching stream for: ${song.title}")
                val url = resolveStreamUrl(song)
                if (url != null) {
                    musicPlayer.cacheStreamUrl(song.id, url)
                    Log.d("MusicViewModel", "Prefetch successful: ${song.title}")
                }
            } catch (e: Exception) {
                Log.w("MusicViewModel", "Prefetch failed for ${song.title}")
            } finally {
                prefetchJobMap.remove(song.id)
            }
        }
    }

    private suspend fun performSmartOneByOneDiscovery(seedSong: Song) = supervisorScope {
        try {
            // USE BOTH ORIGINAL AND EXTRACTED METADATA FOR LANGUAGE DETECTION
            val (realArtist, realTitle) = extractArtistAndTitle(seedSong.artist, seedSong.title)
            val fullContextText = "${seedSong.artist} ${seedSong.title} $realArtist $realTitle".lowercase()

            Log.d("Qwali4", "Starting Deep Discovery for: $realTitle by $realArtist")

            // Tag source: Last.fm's tag/similarity endpoints are Pro-gated (HTTP 403), so the
            // tag vector is built from MusicBrainz community tags plus the track's iTunes
            // genre. Same TF-IDF/MMR formula as before, just fed by sources that still work.
            val artistTagsList = try {
                metadataRepository.getArtistTags(realArtist).toList()
            } catch (e: Exception) { emptyList() }
            val trackTagsList = try {
                metadataRepository.getTrackGenreTags(realArtist, realTitle).toList()
            } catch (e: Exception) { emptyList() }
            
            val commonLanguages = mapOf(
                "tamil" to "tamil", "hindi" to "hindi", "telugu" to "telugu", "malayalam" to "malayalam",
                "punjabi" to "punjabi", "bengali" to "bengali", "marathi" to "marathi", "kannada" to "kannada",
                "korean" to "korean", "k-pop" to "korean", "japanese" to "japanese", "j-pop" to "japanese",
                "chinese" to "chinese",
                "spanish" to "spanish", "french" to "french", "german" to "german",
                "italian" to "italian", "portuguese" to "portuguese",
                "arabic" to "arabic", "turkish" to "turkish", "russian" to "russian",
                "thai" to "thai", "th" to "thai",
                "vietnamese" to "vietnamese", "vi" to "vietnamese",
                "indonesian" to "indonesian", "id" to "indonesian"
            )
            
            var detectedLanguage: String? = null
            var mlKitDetermined = false

            // Retrieve or fetch lyrics for accurate ML language identification
            val savedSong = songRepository.getSongById(seedSong.id)
            val rawLyrics = savedSong?.lyrics ?: seedSong.lyrics ?: try {
                lyricsRepository.getLyrics(realTitle, realArtist)
            } catch (e: Exception) { null }

            val cleanLyricsSample = rawLyrics
                ?.replace(Regex("""\[\d+:\d+(\.\d+)?\]"""), "")
                ?.replace(Regex("""\[.*?\]"""), "")
                ?.trim()
                ?.take(400)
                ?.takeIf { it.isNotBlank() && !it.startsWith("Failed") && !it.startsWith("Error") && !it.contains("not found") }

            val textToDetect = cleanLyricsSample ?: seedSong.title

            // PRIORITY 1: Check ML Kit on Track Lyrics (falls back to Title if lyrics unavailable)
            val mlCode = detectLanguage(textToDetect)
            if (mlCode != null) {
                val name = mapLanguageCodeToName(mlCode)
                if (name != null) {
                    mlKitDetermined = true
                    if (name != "english") {
                        detectedLanguage = name
                        Log.d("Qwali4", "ML Kit locked lyrics language as '$name' for: ${seedSong.title}")
                    } else {
                        Log.d("Qwali4", "ML Kit locked lyrics language as English for: ${seedSong.title}")
                    }
                }
            }

            // PRIORITY 2: Check track-specific tags if ML Kit was uncertain ('und')
            if (!mlKitDetermined) {
                detectedLanguage = trackTagsList.firstNotNullOfOrNull { tag -> commonLanguages[tag] }
            }

            // PRIORITY 3: Check for explicit language/region markers in title/artist text
            if (!mlKitDetermined && detectedLanguage == null) {
                val regionMarkers = mapOf(
                    "tamil" to listOf("tamil", "kollywood", "u1", "anirudh", "rahman", "mrt music"),
                    "hindi" to listOf("hindi", "bollywood", "t-series", "tseries"),
                    "telugu" to listOf("telugu", "tollywood", "aditya music"),
                    "malayalam" to listOf("malayalam", "mollywood"),
                    "punjabi" to listOf("punjabi", "bhangra")
                )
                
                detectedLanguage = regionMarkers.entries.firstOrNull { entry ->
                    entry.value.any { marker -> fullContextText.contains(marker) }
                }?.key
            }

            // PRIORITY 4 (FALLBACK): Check broad artist-level tags if ML Kit was uncertain and no track info found
            if (!mlKitDetermined && detectedLanguage == null) {
                detectedLanguage = artistTagsList.firstNotNullOfOrNull { tag -> commonLanguages[tag] }
            }

            if (detectedLanguage != null) {
                Log.d("Qwali4", "Language Lock Enabled: $detectedLanguage")
            } else {
                Log.d("Qwali4", "Global Mode (English/Universal)")
            }

            val currentQueueIds = playerState.value.queue.map { it.id }.toSet()
            val recentPlayedIds = playedSongHistory.map { it.id }.take(30).toSet()
            val existingSongKeys = playerState.value.queue.map { getTitleKey(it.artist, it.title) }.toMutableSet()
            existingSongKeys.add(getTitleKey(seedSong.artist, seedSong.title))

            // Rule 5: Widen candidate pool across multiple sources before ranking
            val rawCandidatePool = mutableListOf<Pair<Song, Int>>()

            // TIER 1: YouTube Music's own "up next" mix for the seed track. This is the
            // strongest signal available now that Last.fm's similarity endpoints are
            // Pro-gated, and it already respects region/language.
            val radioTracks = try {
                searchRepository.getRecommendations(seedSong.id)
            } catch (e: Exception) {
                Log.w("Qwali4", "Tier 1 (YT Music radio) failed", e)
                emptyList()
            }
            radioTracks.filter { it.id != seedSong.id && isSongValidForQueuing(it) }
                .forEach { rawCandidatePool.add(it to 1) }
            Log.d("Qwali4", "Tier 1 (YT Music radio) raw count: ${radioTracks.size}")

            // TIER 2: Related-artist graph (Deezer, free/no key) — the "connection" signal
            // that replaces Last.fm's similar-artist list.
            val relatedArtists = try {
                metadataRepository.getRelatedArtists(realArtist)
            } catch (e: Exception) {
                emptyList()
            }
            try {
                val relatedTracks = relatedArtists.take(4).flatMap { artistName ->
                    try {
                        val q = if (detectedLanguage != null) "$artistName songs $detectedLanguage" else "$artistName top songs"
                        searchRepository.quickSearch(q, limit = 5)
                            .filter { isSongValidForQueuing(it) }
                            .shuffled().take(2)
                    } catch (e: Exception) { emptyList() }
                }
                relatedTracks.forEach { rawCandidatePool.add(it to 2) }
                Log.d("Qwali4", "Tier 2 (Related artists) raw count: ${relatedTracks.size} from ${relatedArtists.size} artists")
            } catch (e: Exception) {
                Log.w("Qwali4", "Tier 2 (Related artists) failed", e)
            }

            // TIER 3: Expand on the artists that showed up in the radio mix.
            try {
                val radioArtists = radioTracks.map { it.artist }
                    .filter { it.isNotBlank() && !it.equals(realArtist, ignoreCase = true) }
                    .distinctBy { it.lowercase() }
                    .take(3)
                val artistTracks = radioArtists.flatMap { artistName ->
                    try {
                        val searchQuery = if (detectedLanguage != null) "$artistName songs $detectedLanguage lyrics" else "top songs by $artistName lyrics"
                        val results = searchRepository.quickSearch(searchQuery, limit = 5)
                        results.filter { isSongValidForQueuing(it) }.shuffled().take(2)
                    } catch (e: Exception) { emptyList() }
                }
                artistTracks.forEach { rawCandidatePool.add(it to 3) }
            } catch (e: Exception) {}

            // TIER 4: Broad "similar songs" search as a last resort.
            if (rawCandidatePool.size < 15) {
                try {
                    val broadQuery = if (detectedLanguage != null) {
                        "$realTitle $realArtist similar songs $detectedLanguage"
                    } else {
                        "$realTitle $realArtist similar songs"
                    }
                    searchRepository.quickSearch(broadQuery, limit = 10)
                        .filter { isSongValidForQueuing(it) }
                        .forEach { rawCandidatePool.add(it to 4) }
                } catch (e: Exception) {}
            }

            // Rule 4: Decay / Cooldown & Duplicate Filtering
            val validCandidates = rawCandidatePool.filter { (song, _) ->
                song.id != seedSong.id &&
                !currentQueueIds.contains(song.id) &&
                !recentPlayedIds.contains(song.id) &&
                !failedSongIds.contains(song.id) &&
                isSongValidForQueuing(song)
            }.map { (song, tier) ->
                val (artist, title) = extractArtistAndTitle(song.artist, song.title)
                song.copy(artist = artist, title = title) to tier
            }.filter { (song, _) ->
                val key = getTitleKey(song.artist, song.title)
                if (existingSongKeys.contains(key)) {
                    false
                } else {
                    existingSongKeys.add(key)
                    true
                }
            }

            Log.d("Qwali4", "Widen candidate pool size after filtering: ${validCandidates.size}")

            // Rule 1 & Rule 3: TF-IDF Tag Weighting + Blended Signals + Exploration Jitter
            val seedTags = (trackTagsList + artistTagsList + listOfNotNull(detectedLanguage)).toSet()
            val rng = java.util.Random()

            // Candidate tag vectors from iTunes genre metadata (fast, parallel, cached).
            // MusicBrainz artist tags are serialized for the seed only (1 req/s limit), so
            // candidates get their per-track genre tags ("bollywood", "indian pop", "pop",
            // "telugu", ...) plus any shared language tag.
            val genreLookupSongs = validCandidates.map { it.first }.distinctBy { it.id }.take(16)
            val candidateTagsById: Map<String, Set<String>> = coroutineScope {
                genreLookupSongs.map { candidate ->
                    async {
                        val genre = try {
                            metadataRepository.getTrackGenreTags(candidate.artist, candidate.title)
                        } catch (e: Exception) {
                            emptySet<String>()
                        }
                        candidate.id to genre
                    }
                }.awaitAll().toMap()
            }
            val relatedArtistKeys = relatedArtists.map { it.lowercase().trim() }.toSet()

            data class CandidateScore(
                val song: Song,
                val tier: Int,
                val totalScore: Double,
                val artist: String
            )

            val scoredCandidates = validCandidates.map { (song, tier) ->
                val baseTierScore = when (tier) {
                    1 -> 0.90
                    2 -> 0.75
                    3 -> 0.65
                    else -> 0.50
                }

                val candidateLanguageTags = if (detectedLanguage != null && isSongInLanguage(song, detectedLanguage)) {
                    setOf(detectedLanguage)
                } else {
                    emptySet()
                }
                val candidateTags = (candidateTagsById[song.id] ?: emptySet()) + candidateLanguageTags

                val tagSimilarity = computeWeightedTagSimilarity(candidateTags, seedTags)
                val artistAffinity = if (relatedArtistKeys.contains(song.artist.lowercase().trim())) 1.0 else 0.0
                val cooldownMultiplier = computeArtistCooldownPenalty(song.artist, realArtist)
                val explorationJitter = if (rng.nextDouble() < 0.20) rng.nextDouble() * 0.15 else 0.0

                val blendedScore =
                    (0.45 * baseTierScore + 0.22 * tagSimilarity + 0.18 * artistAffinity + explorationJitter) * cooldownMultiplier
                CandidateScore(song, tier, blendedScore, song.artist)
            }.sortedByDescending { it.totalScore }

            // Rule 2: Maximal Marginal Relevance (MMR) Selection for Diversity.
            // Indian-language catalogs have sparse, near-uniform tags, so the diversity term
            // needs more weight there (lower lambda) or the queue repeats the same artists.
            val indianLanguages = setOf("tamil", "hindi", "telugu", "malayalam", "punjabi", "bengali", "marathi", "kannada")
            val selectedSongs = mutableListOf<Song>()
            val remainingCandidates = scoredCandidates.toMutableList()
            val lambda = if (detectedLanguage in indianLanguages) 0.40 else 0.65

            while (selectedSongs.size < 6 && remainingCandidates.isNotEmpty()) {
                if (selectedSongs.isEmpty()) {
                    val best = remainingCandidates.removeAt(0)
                    selectedSongs.add(best.song)
                } else {
                    var bestMMRIndex = -1
                    var bestMMRScore = -Double.MAX_VALUE

                    for (i in remainingCandidates.indices) {
                        val cand = remainingCandidates[i]
                        val relevance = cand.totalScore

                        val maxSimToSelected = selectedSongs.maxOf { selected ->
                            if (selected.artist.equals(cand.artist, ignoreCase = true)) {
                                1.0
                            } else {
                                0.3
                            }
                        }

                        val mmrScore = lambda * relevance - (1.0 - lambda) * maxSimToSelected
                        if (mmrScore > bestMMRScore) {
                            bestMMRScore = mmrScore
                            bestMMRIndex = i
                        }
                    }

                    if (bestMMRIndex != -1) {
                        val picked = remainingCandidates.removeAt(bestMMRIndex)
                        selectedSongs.add(picked.song)
                    } else {
                        break
                    }
                }
            }

            Log.d("Qwali4", "MMR selection completed: picked ${selectedSongs.size} diverse songs")

            for (song in selectedSongs) {
                loadAndQueueNext(song)
                delay(150)
            }
        } catch (e: Exception) {
            Log.e("Qwali4", "Deep discovery failed completely", e)
        }
    }

    private suspend fun isSongInLanguage(song: Song, targetLanguage: String): Boolean {
        val combined = "${song.title} ${song.artist}".lowercase()
        
        // 1. Quick check: explicit mention
        if (combined.contains(targetLanguage)) return true
        if (targetLanguage == "hindi" && combined.contains("bollywood")) return true

        // 2. ML Kit check: The sophisticated brain
        val mlCode = detectLanguage("${song.title} ${song.artist}")
        val detectedName = mlCode?.let { mapLanguageCodeToName(it) }
        
        // If ML Kit is confident it's the target language, allow it
        if (detectedName == targetLanguage) return true
        
        // If ML Kit detected a DIFFERENT specific language, we reject it (Strict termination)
        if (detectedName != null) {
            Log.d("Qwali4", "Strict Filter: Terminating ${song.title} (Detected: $detectedName, Target: $targetLanguage)")
            return false
        }

        // 3. Indian language specific heuristics (for cases where ML Kit is unsure 'und')
        val indianLanguages = listOf("tamil", "hindi", "telugu", "malayalam", "punjabi", "bengali", "marathi", "kannada")
        if (indianLanguages.contains(targetLanguage)) {
            // Blacklist known western artists
            val westernArtists = listOf("katy perry", "ariana grande", "michael jackson", "justin bieber", "taylor swift", "ed sheeran", "rihanna", "drake", "bruno mars", "the weeknd", "eminem", "lady gaga", "coldplay", "maroon 5")
            if (westernArtists.any { combined.contains(it) }) return false
            
            // Allow if it has Indian label indicators
            val indianIndicators = listOf("music", "series", "zee", "sony", "aditya", "lahari", "tips", "venus", "speed records", "desimusic", "mrt", "mass", "think", "thinkmusic", "u1", "vijay", "sun music")
            if (indianIndicators.any { combined.contains(it) }) return true

            // If we got here and it's an Indian language target, and we are not sure, reject to be safe
            return false 
        }
        
        return true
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
                }
                if (p2MatchesArtist && !p1MatchesArtist) {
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
        return text.replace(METADATA_CLEAN_REGEX, "")
            .trim()
            .replace(WHITESPACE_REGEX, " ")
    }

    fun downloadSong(song: Song) {
        downloadSongs(listOf(song))
    }

    /**
     * Queues every song as its own independent WorkManager job so one failure can
     * never cancel the songs behind it. Songs already on disk are skipped.
     */
    fun downloadSongs(songs: Collection<Song>) {
        if (songs.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val queued = mutableListOf<Song>()
            val seen = mutableSetOf<String>()
            for (song in songs) {
                if (!seen.add(song.id)) continue
                if (downloadScheduler.enqueue(song)) {
                    queued.add(song)
                }
            }
            if (queued.isEmpty()) {
                _downloadMessage.emit("Songs are already downloaded")
                return@launch
            }
            if (queued.size == 1) {
                _downloadMessage.emit("Song added to download queue")
                notificationRepository.insertNotification("Download Queued", queued.first().title)
            } else {
                _downloadMessage.emit("${queued.size} songs added to download queue")
                notificationRepository.insertNotification(
                    "Download Queued",
                    "${queued.size} songs queued for download"
                )
            }
        }
    }

    fun downloadAllFavorites() {
        viewModelScope.launch(Dispatchers.IO) {
            val favorites = playlistRepository.getSongsInPlaylist(favoritesPlaylistId).first()
            downloadSongs(favorites)
        }
    }

    fun deleteSongs(songs: Set<Song>) {
        viewModelScope.launch {
            songs.forEach { song ->
                songRepository.deleteSong(song)
                // Delete physical files
                song.localPath?.let { File(it).delete() }
                // Delete thumbnail if it's local
                if (song.thumbnailUrl.startsWith("/")) File(song.thumbnailUrl).delete()
                // Delete lyrics file
                val lyricsFile = File(getApplication<Application>().getExternalFilesDir(null), "music_storage/${song.id}.lrc")
                if (lyricsFile.exists()) lyricsFile.delete()
            }
            _downloadMessage.emit("Deleted ${songs.size} items")
        }
    }

    fun deleteDownload(song: Song) {
        viewModelScope.launch(Dispatchers.IO) {
            val savedSong = songRepository.getSongById(song.id) ?: song
            
            // 1. Delete the physical audio file
            val localPath = savedSong.localPath
            if (localPath != null) {
                val file = File(localPath)
                if (file.exists()) file.delete()
            }
            
            // 2. Clear local data but KEEP the song in database for playlists
            val updatedSong = savedSong.copy(
                localPath = null,
                isDownloaded = false
            )
            songRepository.insertSong(updatedSong)
            
            // 3. Remove from the "Downloads" system playlist
            playlistRepository.removeSongFromPlaylist(song.id, downloadsPlaylistId)
            
            _downloadMessage.emit("Download removed from device")
            notificationRepository.insertNotification("Storage", "Removed ${song.title} from device")
        }
    }

    fun cancelDownload(songId: String) {
        downloadScheduler.cancel(songId)
    }

    fun playSong(song: Song) {
        activePlaylist = null
        lastDiscoverySeedId = null // Reset discovery seed to ensure it triggers for manually played songs
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch { playSongInternal(song) }
    }

    private suspend fun playSongInternal(song: Song) {
        cancelBackgroundQueuing()
        musicPlayer.stop()
        musicPlayer.setLoading(true)
        _lyrics.value = "Searching for lyrics..."
        _syncedLyrics.value = null
        
        val savedSong = songRepository.getSongById(song.id)
        val initialThumbnail = if (savedSong != null && isHighRes(savedSong.thumbnailUrl)) {
            savedSong.thumbnailUrl
        } else {
            val original = song.thumbnailUrl
            if (original.isBlank() && song.id.length == 11) {
                "https://img.youtube.com/vi/${song.id}/hqdefault.jpg"
            } else {
                original.replace("default.jpg", "hqdefault.jpg")
                        .replace("sddefault.jpg", "hqdefault.jpg")
            }
        }
        
        _albumCoverUrl.value = initialThumbnail
        
        musicPlayer.updateCurrentSong(song)

        val cachedUrl = musicPlayer.getCachedUrl(song.id)
        if (cachedUrl != null) {
            musicPlayer.playSong(song)
        } else {
            val streamUrl = resolveStreamUrl(song, isPriority = true)
            if (streamUrl != null) {
                musicPlayer.cacheStreamUrl(song.id, streamUrl)
                musicPlayer.playSong(song)
            } else {
                _lyrics.value = "Error: Video unavailable."
                musicPlayer.setLoading(false)
            }
        }
    }

    fun playPlaylist(songs: List<Song>) {
        if (songs.isEmpty()) return
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch {
            playlistLoadingJob?.cancel()
            activePlaylist = songs
            
            val firstSong = songs.first()
            playSongInternal(firstSong)
            
            for (song in songs.drop(1).take(8)) {
                loadAndQueueNext(song, bypassValidation = true)
            }
        }
    }

    fun playPlaylistFromSong(songs: List<Song>, song: Song) {
        if (songs.isEmpty()) return
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch {
            playlistLoadingJob?.cancel()
            activePlaylist = songs
            
            // Starting song is always allowed if user clicked it
            playSongInternal(song)
            
            val index = songs.indexOfFirst { it.id == song.id }
            if (index != -1) {
                // Only warm the next few tracks; queuing an entire long playlist here
                // spawned a yt-dlp process per song and starved playback on mid-range phones.
                for (nextSong in songs.drop(index + 1).take(8)) {
                    loadAndQueueNext(nextSong, bypassValidation = true)
                }
            }
        }
    }

    fun shufflePlaylist(songs: List<Song>) {
        if (songs.isEmpty()) return
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch {
            playlistLoadingJob?.cancel()
            val shuffled = songs.shuffled()
            activePlaylist = shuffled
            
            val randomFirst = shuffled.first()
            playSongInternal(randomFirst)
            
            for (song in shuffled.drop(1).take(8)) {
                loadAndQueueNext(song, bypassValidation = true)
            }
        }
    }

    fun addToQueue(song: Song) = viewModelScope.launch {
        val streamUrl = musicPlayer.getCachedUrl(song.id) ?: resolveStreamUrl(song)
        if (streamUrl != null) {
            musicPlayer.cacheStreamUrl(song.id, streamUrl)
            musicPlayer.addToQueue(song)
        }
    }

    fun toggleFavorite(song: Song) = viewModelScope.launch {
        val isFav = favoriteSongIds.value.contains(song.id)
        if (isFav) {
            playlistRepository.removeSongFromPlaylist(song.id, favoritesPlaylistId)
            notificationRepository.insertNotification("Favorites", "Removed ${song.title} from favorites")
        } else {
            songRepository.insertSong(song)
            playlistRepository.addSongToPlaylist(song.id, favoritesPlaylistId)
            notificationRepository.insertNotification("Favorites", "Added ${song.title} to favorites")
            // Proactively fetch high-res metadata
            if (!isHighRes(song.thumbnailUrl)) {
                launch { fetchSongMetadata(song) }
            }
        }
    }

    fun addSongToPlaylist(song: Song, playlistId: String) = viewModelScope.launch {
        songRepository.insertSong(song)
        playlistRepository.addSongToPlaylist(song.id, playlistId)
        _downloadMessage.emit("Added to playlist")
        notificationRepository.insertNotification("Playlist Update", "Added ${song.title} to playlist")
        // Proactively fetch high-res metadata
        if (!isHighRes(song.thumbnailUrl)) {
            launch { fetchSongMetadata(song) }
        }
    }

    fun createPlaylist(name: String, description: String? = null, songs: Set<Song> = emptySet()) = viewModelScope.launch {
        val playlistId = java.util.UUID.randomUUID().toString()
        playlistRepository.createPlaylist(name, description, playlistId)
        _downloadMessage.emit("Playlist '$name' created")
        songs.forEach { song ->
            addSongToPlaylist(song, playlistId)
        }
    }

    private suspend fun resolveStreamUrl(song: Song, isPriority: Boolean = false): String? {
        // 1. Serve already-resolved URLs instantly.
        musicPlayer.getCachedUrl(song.id)?.let { return it }

        // 2. Reuse an in-flight resolution for this song, unless a priority play needs to
        // bypass a background extraction that may be queued behind other prefetches.
        val target = synchronized(resolvingLock) {
            val existing = resolvingUrls[song.id]
            if (existing != null && (!isPriority || existing.priority)) {
                existing.deferred
            } else {
                val deferred = viewModelScope.async(Dispatchers.IO, CoroutineStart.LAZY) {
                    resolveStreamUrlInternal(song, isPriority)
                }
                val pending = PendingResolution(deferred, isPriority)
                resolvingUrls[song.id] = pending
                deferred.invokeOnCompletion {
                    synchronized(resolvingLock) {
                        if (resolvingUrls[song.id] === pending) resolvingUrls.remove(song.id)
                    }
                }
                deferred.start()
                deferred
            }
        }
        return awaitResolvedUrl(target)
    }

    private suspend fun awaitResolvedUrl(deferred: Deferred<String?>): String? {
        return try {
            deferred.await()
        } catch (e: CancellationException) {
            // Propagate only if *this* caller was cancelled; otherwise the shared
            // resolution job simply ended without a URL.
            if (kotlin.coroutines.coroutineContext.isActive) null else throw e
        }
    }

    private suspend fun resolveStreamUrlInternal(song: Song, isPriority: Boolean): String? = withContext(Dispatchers.IO) {
        // 0. Check for local path (either in the passed object or the database)
        val savedSong = songRepository.getSongById(song.id)
        val localPath = savedSong?.localPath ?: song.localPath

        if (localPath != null && File(localPath).exists()) {
            Log.d("MusicViewModel", "Serving local file for ${song.id}")
            return@withContext localPath
        }

        // 1. Check DB Cache first
        val cached = streamUrlCacheDao.getCachedUrl(song.id)
        if (cached != null) {
            if (cached.url.startsWith("/") || cached.url.startsWith("file:")) {
                // Cached entry is already a downloaded file.
                val f = File(cached.url.removePrefix("file://"))
                if (f.exists() && f.length() > 4096) return@withContext cached.url
                streamUrlCacheDao.deleteCachedUrl(song.id)
            } else {
                val age = System.currentTimeMillis() - cached.timestamp
                if (age in 0 until streamUrlTtlMs(cached.url)) return@withContext cached.url
                streamUrlCacheDao.deleteCachedUrl(song.id)
            }
        }

        try {
            val t0 = System.currentTimeMillis()
            Log.d("TIMING", "resolveStreamUrl START for ${song.id} (priority=$isPriority)")

            // If priority is true, we bypass the limited dispatcher to avoid being queued behind background tasks
            val dispatcher = if (isPriority) Dispatchers.IO else extractionDispatcher
            val watchUrl = song.streamUrl ?: "https://www.youtube.com/watch?v=${song.id}"

            // Fast path: extract a direct audio URL and stream it. Extraction is one request
            // (~1-3s) and playback starts immediately. The URL is probed first so a rejected
            // URL falls through to the download path instead of surfacing a player error.
            // Background prefetches only try the two primary clients and never download a
            // full track: full downloads are reserved for the song the user is actually
            // waiting on, otherwise queue warm-up saturates CPU/bandwidth during playback.
            var streamUrl = withContext(dispatcher) {
                YoutubeDlUtil.getVideoInfo(
                    getApplication(),
                    watchUrl,
                    if (isPriority) PLAYER_CLIENTS_COUNT else 2
                )?.url
            }
            if (streamUrl != null && verifyUrl(streamUrl)) {
                streamUrlCacheDao.insertCachedUrl(
                    StreamUrlCacheEntity(song.id, streamUrl, System.currentTimeMillis())
                )
                Log.d("TIMING", "resolveStreamUrl END (stream url): ${System.currentTimeMillis() - t0}ms")
                return@withContext streamUrl
            }
            if (!isPriority) {
                Log.d("TIMING", "resolveStreamUrl background deferred for ${song.id}: ${System.currentTimeMillis() - t0}ms")
                return@withContext null
            }

            // Reliable path: download the audio into the app cache and play the local file.
            // Extraction and the byte transfer happen in one yt-dlp session, so the
            // googlevideo URL is used from the same egress IP it was minted on. This is the
            // fallback for carriers with rotating CGNAT public IPs, where streaming a
            // standalone URL returns HTTP 403.
            val localFile = withContext(dispatcher) {
                YoutubeDlUtil.downloadStream(getApplication(), watchUrl, song.id)
            }
            if (localFile != null) {
                streamUrlCacheDao.insertCachedUrl(
                    StreamUrlCacheEntity(song.id, localFile, System.currentTimeMillis())
                )
                Log.d("TIMING", "resolveStreamUrl END (cache file): ${System.currentTimeMillis() - t0}ms")
                return@withContext localFile
            }

            // Last resort: search for an alternate upload of the same song.
            if (song.title.isNotBlank() && song.artist.isNotBlank()) {
                Log.w("MusicViewModel", "Direct extraction failed for ${song.id}, searching alternate...")
                val alternates = searchRepository.quickSearch("${song.artist} ${song.title} audio", limit = 5)
                val alternateSong = alternates.firstOrNull { it.id != song.id }
                if (alternateSong != null) {
                    val altUrl = "https://www.youtube.com/watch?v=${alternateSong.id}"
                    streamUrl = withContext(dispatcher) {
                        YoutubeDlUtil.getVideoInfo(getApplication(), altUrl)?.url
                    }
                    if (streamUrl != null && !verifyUrl(streamUrl)) {
                        streamUrl = null
                    }
                    if (streamUrl == null) {
                        val altFile = withContext(dispatcher) {
                            YoutubeDlUtil.downloadStream(getApplication(), altUrl, song.id)
                        }
                        if (altFile != null) {
                            streamUrlCacheDao.insertCachedUrl(
                                StreamUrlCacheEntity(song.id, altFile, System.currentTimeMillis())
                            )
                            Log.d("TIMING", "resolveStreamUrl END (alt cache file): ${System.currentTimeMillis() - t0}ms")
                            return@withContext altFile
                        }
                    }
                }
            }

            Log.d("TIMING", "resolveStreamUrl END: ${System.currentTimeMillis() - t0}ms")

            if (streamUrl != null) {
                streamUrlCacheDao.insertCachedUrl(
                    StreamUrlCacheEntity(song.id, streamUrl, System.currentTimeMillis())
                )
                return@withContext streamUrl
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                Log.d("MusicViewModel", "YT-DLP resolution cancelled for ${song.id}")
            } else {
                Log.e("MusicViewModel", "YT-DLP resolution failed for ${song.id}", e)
            }
        }

        null
    }

    /**
     * googlevideo URLs carry their own expiry (`expire=`). Keep a cached direct URL until
     * shortly before it expires (~6h) instead of forcing a fresh yt-dlp extraction every
     * few minutes; non-googlevideo URLs get an hour.
     */
    private fun streamUrlTtlMs(url: String): Long {
        val expire = Regex("[?&]expire=(\\d+)").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
            ?: Regex("/expire/(\\d+)/").find(url)?.groupValues?.getOrNull(1)?.toLongOrNull()
        return if (expire != null) {
            val remaining = expire * 1000L - System.currentTimeMillis() - 5 * 60 * 1000L
            remaining.coerceIn(5 * 60 * 1000L, 6 * 60 * 60 * 1000L)
        } else {
            60 * 60 * 1000L
        }
    }

    private suspend fun verifyUrl(url: String?): Boolean = withContext(Dispatchers.IO) {
        if (url == null) return@withContext false
        try {
            val request = okhttp3.Request.Builder()
                .url(url)
                .header("Range", "bytes=0-1")
                .header("User-Agent", "Mozilla/5.0")
                .build()
            verificationClient.newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> true
                    // Definitive rejections (IP mismatch / gone): force the local fallback.
                    response.code == 403 || response.code == 404 ||
                        response.code == 410 || response.code == 451 -> false
                    // Transient server/rate-limit errors: let the player try streaming
                    // instead of blocking playback on a full-track download.
                    else -> true
                }
            }
        } catch (e: Exception) {
            if (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException || e is java.net.ConnectException) {
                return@withContext true // Assume valid if no internet, let Media3 handle retry or auto-skip
            }
            false
        }
    }

    fun refetchLyrics(song: Song) {
        viewModelScope.launch {
            _lyrics.value = "Searching for lyrics..."
            _syncedLyrics.value = null
            fetchLyrics(song, forceRefresh = true)
        }
    }

    private suspend fun fetchLyrics(song: Song, forceRefresh: Boolean = false) {
        try {
            if (!forceRefresh) {
                val savedSong = songRepository.getSongById(song.id)
                val cached = savedSong?.lyrics

                if (!cached.isNullOrBlank() && 
                    !cached.startsWith("Error") && 
                    !cached.startsWith("Failed") && 
                    !cached.contains("not found")) {
                    _lyrics.value = cached
                    _syncedLyrics.value = LyricsParser.parse(cached)
                    return
                }
            }

            val (artist, title) = extractArtistAndTitle(song.artist, song.title)
            val durationSeconds = if (song.duration > 0) (song.duration / 1000).toInt() else null
            val lyricsResult = lyricsRepository.getLyrics(
                songTitle = title,
                artist = artist,
                duration = durationSeconds,
                originalTitle = song.title,
                originalArtist = song.artist
            )
            
            _lyrics.value = lyricsResult
            _syncedLyrics.value = LyricsParser.parse(lyricsResult)

            if (lyricsResult.isNotBlank() && 
                !lyricsResult.startsWith("Error") && 
                !lyricsResult.startsWith("Failed") && 
                !lyricsResult.contains("not found")) {
                songRepository.insertSong(song.copy(lyrics = lyricsResult))
            }
        } catch (e: Exception) { 
            _lyrics.value = "Failed to load lyrics." 
        }
    }

    suspend fun fetchSongMetadata(song: Song) {
        if (fetchingMetadataIds.value.contains(song.id)) return
        fetchingMetadataIds.update { it + song.id }
        try {
            val (artist, title) = extractArtistAndTitle(song.artist, song.title)
            
            // PRIORITY 1: High Quality Album Art (Parallel Race: iTunes, Last.fm, Genius)
            val albumCover = metadataRepository.getAlbumCover(artist, title)
            if (!albumCover.isNullOrBlank()) {
                withContext(Dispatchers.Main) {
                    _albumCoverUrl.value = albumCover
                }
                // Persist the high-res URL to the DB and update player state
                val current = songRepository.getSongById(song.id) ?: song
                val updatedSong = current.copy(thumbnailUrl = albumCover)
                songRepository.insertSong(updatedSong)
                
                // Only update musicPlayer if it's the current song
                if (playerState.value.currentSong?.id == song.id) {
                    musicPlayer.updateCurrentSong(updatedSong)
                    musicPlayer.updateSongMetadata(updatedSong)
                }
                return
            }
            
            // PRIORITY 2: Artist Image fallback (Only if no album art found)
            val artistImage = metadataRepository.getArtistImage(artist)
            if (!artistImage.isNullOrBlank() && !artistImage.contains("default_album")) {
                withContext(Dispatchers.Main) {
                    _albumCoverUrl.value = artistImage
                }
                // Also persist fallback artist image so Home Screen shows it
                val current = songRepository.getSongById(song.id) ?: song
                val updatedSong = current.copy(thumbnailUrl = artistImage)
                songRepository.insertSong(updatedSong)
                
                // Only update musicPlayer if it's the current song
                if (playerState.value.currentSong?.id == song.id) {
                    musicPlayer.updateCurrentSong(updatedSong)
                    musicPlayer.updateSongMetadata(updatedSong)
                }
            }
        } catch (e: Exception) {
            Log.e("MusicViewModel", "Metadata fetch failed for ${song.title}", e)
        } finally {
            fetchingMetadataIds.update { it - song.id }
        }
    }

    fun togglePlayPause() = musicPlayer.togglePlayPause()
    
    fun skipNext() {
        viewModelScope.launch {
            val nextSong = playerState.value.queue.firstOrNull()
            if (nextSong != null) {
                musicPlayer.setLoading(true)
                
                // Check if the song is already in the Media3 queue with a valid URL
                val actualQueue = musicPlayer.playerState.value.queue
                val actualIndex = actualQueue.indexOfFirst { it.id == nextSong.id }
                
                if (actualIndex != -1) {
                    // Song is in the actual Media3 queue — ensure its URL is fresh
                    val url = resolveStreamUrl(nextSong, isPriority = true)
                    if (url != null) {
                        musicPlayer.updateSongUrl(nextSong.id, url)
                    }
                    musicPlayer.skipNext()
                } else {
                    // Song is in the combined queue but not yet in Media3's queue
                    // (e.g. from activePlaylist). Resolve its URL and play it directly.
                    val url = resolveStreamUrl(nextSong, isPriority = true)
                    if (url != null) {
                        musicPlayer.cacheStreamUrl(nextSong.id, url)
                        // If we have an active playlist, play from playlist context
                        val playlist = activePlaylist
                        if (playlist != null) {
                            playPlaylistFromSong(playlist, nextSong)
                        } else {
                            playSongInternal(nextSong)
                        }
                    } else {
                        // URL resolution failed — skip this song and try the one after
                        failedSongIds.add(nextSong.id)
                        musicPlayer.setLoading(false)
                        skipNext() // Recursive retry with next song
                    }
                }
            } else {
                musicPlayer.setLoading(true)
                // No songs in queue — trigger discovery
                val currentSong = playerState.value.currentSong
                if (currentSong != null) {
                    discoveryJob?.cancel()
                    discoveryJob = viewModelScope.launch {
                        performSmartOneByOneDiscovery(currentSong)
                        // Wait until the queue has at least one item, with a timeout
                        var waited = 0
                        while (playerState.value.queue.isEmpty() && isActive && waited < 15000) {
                            delay(200)
                            waited += 200
                        }
                        val newNext = playerState.value.queue.firstOrNull()
                        if (newNext != null) {
                            // Use the same safe skip logic
                            skipNext()
                        } else {
                            musicPlayer.setLoading(false)
                        }
                    }
                } else {
                    musicPlayer.setLoading(false)
                }
            }
        }
    }

    fun skipPrevious() {
        viewModelScope.launch {
            val playlist = activePlaylist
            val currentId = playerState.value.currentSong?.id
            
            // 1. Try navigating backwards in the current playlist
            if (playlist != null && currentId != null) {
                val index = playlist.indexOfFirst { it.id == currentId }
                if (index > 0) {
                    val prevSong = playlist[index - 1]
                    musicPlayer.setLoading(true)
                    val url = resolveStreamUrl(prevSong, isPriority = true)
                    if (url != null) {
                        musicPlayer.cacheStreamUrl(prevSong.id, url)
                        playPlaylistFromSong(playlist, prevSong)
                    } else {
                        musicPlayer.setLoading(false)
                    }
                    return@launch
                }
            }

            // 2. Try navigating backwards through play history
            if (playedSongHistory.size > 1) {
                // The history list stores songs in reverse chronological order.
                // Index 0 is the current song playing right now.
                // We pop the current song off the stack so it isn't repeated.
                playedSongHistory.removeAt(0)
                
                // Index 0 is now the previous song. Pop it, and play it explicitly!
                val prevSong = playedSongHistory.removeAt(0)
                playSong(prevSong)
                return@launch
            }

            // 3. Fallback: restart current track
            musicPlayer.seekTo(0)
        }
    }

    fun skipToQueueItem(index: Int) {
        viewModelScope.launch {
            val song = playerState.value.queue.getOrNull(index)
            if (song != null) {
                // If song is NOT in the actual media controller queue yet (e.g. further down the playlist)
                // we should just play it directly
                val actualQueue = musicPlayer.playerState.value.queue
                val actualIndex = actualQueue.indexOfFirst { it.id == song.id }
                
                musicPlayer.setLoading(true)
                val url = resolveStreamUrl(song, isPriority = true)
                
                if (actualIndex != -1) {
                    if (url != null) {
                        musicPlayer.updateSongUrl(song.id, url)
                    }
                    musicPlayer.skipToQueueItem(actualIndex)
                } else {
                    // Song is in the combined queue but not yet in the player's actual queue
                    // Play it as a new song, but keep the active playlist context
                    if (url != null) {
                        musicPlayer.cacheStreamUrl(song.id, url)
                        val playlist = activePlaylist
                        if (playlist != null) {
                            playPlaylistFromSong(playlist, song)
                        } else {
                            musicPlayer.playSong(song)
                        }
                    } else {
                        musicPlayer.setLoading(false)
                    }
                }
            }
        }
    }

    fun playNext(song: Song) {
        viewModelScope.launch {
            val url = resolveStreamUrl(song, isPriority = true)
            if (url != null) {
                musicPlayer.cacheStreamUrl(song.id, url)
                musicPlayer.addNext(song.copy(streamUrl = url))
            }
        }
    }

    fun seekTo(position: Long) = musicPlayer.seekTo(position)
    fun setRepeatMode(mode: Int) = musicPlayer.setRepeatMode(mode)
    fun toggleShuffle() = musicPlayer.toggleShuffle()
    fun moveQueueItem(from: Int, to: Int) = musicPlayer.moveQueueItem(from, to)
    fun removeQueueItem(index: Int) = musicPlayer.removeQueueItem(index)

    fun startSleepTimer(minutes: Int) {
        viewModelScope.launch {
            var remainingMillis = minutes * 60 * 1000L
            while (remainingMillis > 0) {
                _sleepTimerRemaining.value = remainingMillis
                delay(1000)
                remainingMillis -= 1000
            }
            _sleepTimerRemaining.value = null
            if (playerState.value.isPlaying) musicPlayer.togglePlayPause() 
        }
    }
    fun cancelSleepTimer() {
        _sleepTimerRemaining.value = null
    }

    /**
     * Retrieves a song's detailed information by its ID.
     */
    fun retrieveSongById(songId: String, callback: (Song?) -> Unit) {
        viewModelScope.launch {
            val localSong = songRepository.getSongById(songId)
            if (localSong != null) {
                callback(localSong)
                return@launch
            }

            try {
                val results = YoutubeDlUtil.search(getApplication(), songId)
                val song = results.find { it.id == songId }
                if (song != null) {
                    launch { fetchSongMetadata(song) }
                    callback(song)
                } else {
                    callback(null)
                }
            } catch (e: Throwable) {
                callback(null)
            }
        }
    }

    /**
     * Retrieves a song from a given URL.
     */
    fun retrieveSongFromUrl(url: String, callback: (Song?) -> Unit) {
        viewModelScope.launch {
            val t0 = System.currentTimeMillis()
            Log.d("TIMING", "START: $url")
            try {
                val extractedId = extractVideoId(url)
                
                // 1. Check Cache
                pipedVideoCache[extractedId]?.let {
                    Log.d("TIMING", "CACHE HIT: ${System.currentTimeMillis() - t0}ms")
                    callback(it)
                    return@launch
                }

                // 2. Fallback to YT-DLP
                Log.d("TIMING", "Calling YT-DLP for info")
                val videoInfo = withContext(Dispatchers.IO) {
                    Log.d("TIMING", "BEFORE yt-dlp: ${System.currentTimeMillis() - t0}ms")
                    YoutubeDlUtil.getVideoInfo(getApplication(), url)
                }
                Log.d("TIMING", "AFTER yt-dlp: ${System.currentTimeMillis() - t0}ms")

                val songId = videoInfo?.id
                if (songId != null) {
                    val song = Song(
                        id = songId,
                        title = videoInfo.title ?: "Unknown",
                        artist = videoInfo.uploader ?: "Unknown Artist",
                        album = "YouTube",
                        duration = videoInfo.duration.toLong() * 1000L,
                        thumbnailUrl = "https://img.youtube.com/vi/$songId/hqdefault.jpg",
                        streamUrl = videoInfo.url
                    )
                    Log.d("TIMING", "SONG CREATED: ${System.currentTimeMillis() - t0}ms")

                    // Proactively cache the stream URL we just got to avoid double yt-dlp calls
                    videoInfo.url?.let { musicPlayer.cacheStreamUrl(song.id, it) }

                    launch { fetchSongMetadata(song) }
                    callback(song)
                    Log.d("TIMING", "CALLBACK DONE (YT-DLP): ${System.currentTimeMillis() - t0}ms")
                } else {
                    callback(null)
                }
            } catch (e: Throwable) {
                Log.e("TIMING", "ERROR", e)
                callback(null)
            }
        }
    }

    private fun extractVideoId(url: String): String {
        return if (url.contains("v=")) {
            url.substringAfter("v=").substringBefore("&")
        } else if (url.contains("youtu.be/")) {
            url.substringAfter("youtu.be/").substringBefore("?")
        } else {
            url.substringAfterLast("/")
        }
    }
}
