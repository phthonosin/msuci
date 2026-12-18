package com.musicplayer.app.util

import android.content.Context
import android.util.Log
import com.musicplayer.app.data.model.Song
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.*
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

object YoutubeDlUtil {

    private const val TAG = "YoutubeDlUtil"
    @Volatile private var isInitialized = false
    @Volatile private var binaryReady = false
    @Volatile private var appContext: Context? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var updateDeferred: Deferred<Boolean>? = null

    /**
     * Player clients tried when resolving/downloading media, in order.
     *
     * `visionos` is what modern yt-dlp (2026.x) uses to obtain a stream that is served in
     * full; older clients return URLs that YouTube caps to ~1 MB ("rqh=1") which makes
     * playback die after ~30s. `null` = yt-dlp defaults, `android_vr` = PO-token-free fallback.
     */
    private val PLAYER_CLIENTS: List<String?> = listOf("visionos", null, "android_vr")

    private const val YTDLP_BASE_DIR = "youtubedl-android"
    private const val YTDLP_DIR = "yt-dlp"
    private const val YTDLP_BIN = "yt-dlp"
    private const val YTDLP_RELEASE_URL =
        "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp"
    private const val USER_AGENT = "Msuci/1.0 (+https://github.com/BroknSkul/msuci)"
    private const val PREFS = "ytdlp_updater"
    private const val PREF_TAG = "tag" // legacy key from earlier updater
    private const val PREF_ETAG = "etag"
    private const val PREF_LAST_MODIFIED = "last_modified"
    private const val PREF_INSTALLED = "installed"
    private const val PREF_LAST_CHECK = "last_check"
    private const val MIN_BINARY_BYTES = 500_000L
    private const val UPDATE_CHECK_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000

    // Direct download follows GitHub's redirect to the release asset host. Force IPv4
    // here too: on IPv6-heavy mobile carriers the IPv6 path can stall for many seconds.
    private val githubClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val all = Dns.SYSTEM.lookup(hostname)
                    return all.filterIsInstance<Inet4Address>().ifEmpty { all }
                }
            })
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    @Synchronized
    fun init(context: Context) {
        if (isInitialized) return
        try {
            val app = context.applicationContext
            appContext = app
            YoutubeDL.getInstance().init(app)
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            // The library's embedded raw resource is a stale 2025 build. Install the
            // latest official yt-dlp bundled in our APK synchronously (local copy only, no
            // network) so the very first playback after install never waits on GitHub.
            if (!prefs.getBoolean(PREF_INSTALLED, false) || !ytdlpBinary(app).exists()) {
                installBundledYtDlp(app, prefs)
            }
            binaryReady = prefs.getBoolean(PREF_INSTALLED, false) && ytdlpBinary(app).exists()

            // Publish the update job before flipping isInitialized so a playback call on
            // another thread can never observe a half-initialized state or skip the update
            // (bundled yt-dlp is stale and produces broken streams).
            val deferred = scope.async { ensureLatestYtDlp(app, prefs) }
            updateDeferred = deferred
            isInitialized = true
            Log.d(TAG, "YoutubeDL initialized (binaryReady=$binaryReady)")
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to initialize YoutubeDL", e)
        }
    }

    private fun ytdlpBinary(context: Context): File =
        File(File(File(context.noBackupFilesDir, YTDLP_BASE_DIR), YTDLP_DIR), YTDLP_BIN)

    private fun installBundledYtDlp(
        context: Context,
        prefs: android.content.SharedPreferences
    ): Boolean {
        val binary = ytdlpBinary(context)
        return try {
            val tmp = File(context.cacheDir, "yt-dlp.bundled")
            context.resources.openRawResource(com.musicplayer.app.R.raw.ytdlp_latest).use { input ->
                FileOutputStream(tmp).use { out -> input.copyTo(out) }
            }
            if (tmp.length() < MIN_BINARY_BYTES) {
                tmp.delete()
                return false
            }
            if (!replaceBinary(binary, tmp)) return false
            prefs.edit()
                .putBoolean(PREF_INSTALLED, true)
                .putLong(PREF_LAST_CHECK, System.currentTimeMillis())
                .remove(PREF_TAG)
                .remove(PREF_ETAG)
                .remove(PREF_LAST_MODIFIED)
                .apply()
            Log.d(TAG, "Installed bundled yt-dlp (${binary.length()} bytes)")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to install bundled yt-dlp", e)
            false
        }
    }

    private fun replaceBinary(binary: File, tmp: File): Boolean {
        binary.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val staged = File(binary.parentFile, "${YTDLP_BIN}.new")
        tmp.copyTo(staged, overwrite = true)
        tmp.delete()
        if (binary.exists()) binary.delete()
        if (!staged.renameTo(binary)) {
            staged.copyTo(binary, overwrite = true)
            staged.delete()
        }
        binary.setReadable(true, false)
        return binary.exists() && binary.length() >= MIN_BINARY_BYTES
    }

    /**
     * Replaces the library's bundled 2025 yt-dlp with the latest official build so we get
     * the `visionos` extractor + working full streams. Uses the release's "latest download"
     * URL (no GitHub API rate limit) with conditional requests, and only checks once a day
     * unless the updated binary has not been installed yet.
     */
    private fun ensureLatestYtDlp(
        context: Context,
        prefs: android.content.SharedPreferences
    ): Boolean {
        val binary = ytdlpBinary(context)
        val now = System.currentTimeMillis()
        val installed = binary.exists() && prefs.getBoolean(PREF_INSTALLED, false)
        val lastCheck = prefs.getLong(PREF_LAST_CHECK, 0L)

        // Fresh install / previous update failed: bundled binary is stale, get the latest
        // one before first playback. After that, only re-check once per day (and never block
        // playback on that routine check).
        if (installed && now - lastCheck in 0 until UPDATE_CHECK_INTERVAL_MS) {
            binaryReady = true
            return true
        }

        return try {
            val requestBuilder = Request.Builder()
                .url(YTDLP_RELEASE_URL)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/octet-stream")

            val etag = prefs.getString(PREF_ETAG, null)
            val lastModified = prefs.getString(PREF_LAST_MODIFIED, null)
            if (installed && !etag.isNullOrBlank()) {
                requestBuilder.header("If-None-Match", etag)
            } else if (installed && !lastModified.isNullOrBlank()) {
                requestBuilder.header("If-Modified-Since", lastModified)
            }

            githubClient.newCall(requestBuilder.build()).execute().use { response ->
                if (response.code == 304 && binary.exists()) {
                    prefs.edit().putLong(PREF_LAST_CHECK, now).apply()
                    binaryReady = true
                    Log.d(TAG, "yt-dlp already up to date")
                    return true
                }
                if (!response.isSuccessful) {
                    Log.w(TAG, "yt-dlp update check failed: HTTP ${response.code}")
                    if (installed) {
                        prefs.edit().putLong(PREF_LAST_CHECK, now).apply()
                        binaryReady = true
                    }
                    return installed
                }

                val body = response.body ?: return installed
                val tmp = File(context.cacheDir, "yt-dlp.update")
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { out -> input.copyTo(out) }
                }
                if (tmp.length() < MIN_BINARY_BYTES) {
                    tmp.delete()
                    Log.w(TAG, "yt-dlp download too small: ${tmp.length()}")
                    return installed
                }

                if (!replaceBinary(binary, tmp)) return installed

                prefs.edit()
                    .putBoolean(PREF_INSTALLED, true)
                    .putString(PREF_ETAG, response.header("ETag"))
                    .putString(PREF_LAST_MODIFIED, response.header("Last-Modified"))
                    .putLong(PREF_LAST_CHECK, now)
                    .remove(PREF_TAG)
                    .apply()
                binaryReady = true
                Log.d(TAG, "yt-dlp updated (${binary.length()} bytes)")
                true
            }
        } catch (e: Throwable) {
            Log.e(TAG, "yt-dlp update failed", e)
            installed
        }
    }

    private fun awaitUpdate(timeoutMs: Long = 20_000) {
        if (binaryReady) return
        val d = updateDeferred ?: return
        if (d.isCompleted) return
        runBlocking { withTimeoutOrNull(timeoutMs) { d.await() } }
    }

    private fun addRuntimeAndNetOptions(request: YoutubeDLRequest, context: Context) {
        request.addOption("-4") // Force IPv4: mobile IPv6 causes multi-second stalls
    }

    suspend fun search(context: Context?, query: String): List<Song> = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        Log.d(TAG, "START search: $query")
        val targetContext = context ?: appContext
        if (!isInitialized && targetContext != null) init(targetContext)

        val results = LinkedHashMap<String, Song>()

        val refinedQuery = if (!query.contains("youtube.com") && !query.contains("youtu.be")) {
            "$query lyrics"
        } else {
            query
        }

        try {
            val request = YoutubeDLRequest("ytsearch15:$refinedQuery")
            request.addOption("--dump-json")
            request.addOption("--flat-playlist")
            request.addOption("--no-playlist")
            request.addOption("--ignore-errors")
            request.addOption("--quiet")
            request.addOption("--no-warnings")
            request.addOption("--socket-timeout", "10")
            if (targetContext != null) addRuntimeAndNetOptions(request, targetContext)

            val response = YoutubeDL.getInstance().execute(request, null)

            response.out?.lineSequence()?.forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@forEach
                try {
                    val json = JSONObject(trimmed)
                    val id = json.optString("id")
                    val title = json.optString("title", "Unknown")
                    val artist = json.optString("uploader", "Unknown Artist")
                    val duration = json.optLong("duration", 0)

                    if (id.isNotEmpty() && !results.containsKey(id)) {
                        val tempSong = Song(
                            id = id,
                            title = title,
                            artist = artist,
                            album = "YouTube",
                            duration = duration * 1000L,
                            thumbnailUrl = "https://i.ytimg.com/vi/$id/maxresdefault.jpg",
                            streamUrl = "https://www.youtube.com/watch?v=$id"
                        )
                        if (isSongValidForMusic(tempSong)) {
                            results[id] = tempSong
                        }
                    }
                } catch (e: Exception) {
                    // Ignore a single malformed JSON line, keep the rest.
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Search failed", e)
        }

        Log.d(TAG, "YT-DLP search finished. Total results: ${results.size} at ${System.currentTimeMillis() - t0}ms")
        results.values.toList()
    }

    private fun isSongValidForMusic(song: Song): Boolean {
        val titleLower = song.title.lowercase()
        val artistLower = song.artist.lowercase()
        val combined = "$titleLower $artistLower"

        val blacklist = listOf(
            "vlog", "tutorial", "how to", "review", "reaction", "gaming", "gameplay",
            "unboxing", "podcast", "interview", "full movie", "episode", "part 1",
            "compilation", "best of 20", "top 10", "1 hour", "10 hours", "loop",
            "stream highlights", "funny moments", "news", "documentary",
            "official video", "music video", "official music video", "mv"
        )
        if (blacklist.any { combined.contains(it) }) return false

        if (titleLower.contains("official video") && !titleLower.contains("lyrics")) return false

        if (song.duration > 0) {
            val minutes = song.duration / 1000 / 60
            if (minutes < 1 || minutes > 20) return false
        }

        if (artistLower.contains("d4vd")) return false

        return true
    }

    /**
     * Resolves a direct, playable audio URL for [url].
     *
     * Waits for the yt-dlp self-update, then tries modern clients. Returns null only when
     * every client fails.
     */
    fun getVideoInfo(
        context: Context,
        url: String,
        maxClients: Int = PLAYER_CLIENTS.size
    ): VideoInfo? {
        if (!isInitialized) init(context.applicationContext)
        awaitUpdate()

        val formatSelector = "bestaudio[ext=m4a]/bestaudio/best"

        for (client in PLAYER_CLIENTS.take(maxClients.coerceIn(1, PLAYER_CLIENTS.size))) {
            try {
                val request = YoutubeDLRequest(url).apply {
                    addRuntimeAndNetOptions(this, context.applicationContext)
                    addOption("-f", formatSelector)
                    addOption("--no-warnings")
                    addOption("--socket-timeout", "10")
                    addOption("--geo-bypass")
                    addOption("--skip-download")
                    addOption("--no-cache-dir")
                    addOption("--no-playlist")
                    if (client != null) {
                        addOption("--extractor-args", "youtube:player_client=$client")
                    }
                }
                val info = YoutubeDL.getInstance().getInfo(request)
                if (!info.url.isNullOrBlank()) {
                    return info
                }
            } catch (e: Exception) {
                Log.w(TAG, "getVideoInfo failed (client=${client ?: "default"}): ${e.message}")
            }
        }

        return null
    }

    suspend fun downloadAudio(
        context: Context,
        url: String,
        destDir: File,
        songId: String,
        onProgress: ((Float) -> Unit)? = null
    ): String? = withContext(Dispatchers.IO) {
        if (!isInitialized) init(context.applicationContext)
        awaitUpdate()
        // mp3 extraction needs the ffmpeg package unpacked; do it lazily off the main
        // thread so startup stays fast.
        runCatching { FFmpegUtil.init(context.applicationContext) }
        if (!destDir.exists()) destDir.mkdirs()

        for (client in PLAYER_CLIENTS) {
            try {
                cleanAudioArtifacts(destDir, songId)

                val template = File(destDir, "$songId.%(ext)s").absolutePath
                val request = YoutubeDLRequest(url).apply {
                    addRuntimeAndNetOptions(this, context.applicationContext)
                    addOption("-o", template)
                    addOption("-f", "bestaudio/best")
                    addOption("--extract-audio")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "0")
                    addOption("--no-cache-dir")
                    addOption("--geo-bypass")
                    addOption("--socket-timeout", "15")
                    addOption("--no-warnings")
                    addOption("--no-playlist")
                    if (client != null) {
                        addOption("--extractor-args", "youtube:player_client=$client")
                    }
                }

                YoutubeDL.getInstance().execute(request) { progress, _, _ ->
                    onProgress?.invoke(progress)
                }

                val produced = findAudioFile(destDir, songId)
                if (produced != null) {
                    return@withContext produced.absolutePath
                }
            } catch (e: Exception) {
                Log.w(TAG, "Download attempt failed (client=${client ?: "default"}): ${e.message}")
            }
        }

        null
    }

    private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "webm", "opus", "ogg", "aac", "flac", "wav")

    /**
     * Resolves a playable audio file for [watchUrl] by downloading it into the app cache
     * with yt-dlp (extract + download in one session, so the googlevideo URL is used from
     * the same egress IP it was minted on).
     *
     * This is what makes playback reliable on carriers with rotating CGNAT public IPs,
     * where streaming a standalone googlevideo URL returns HTTP 403 because the request
     * comes from a different IP than the one in the URL.
     */
    suspend fun downloadStream(context: Context, watchUrl: String, songId: String): String? = withContext(Dispatchers.IO) {
        if (!isInitialized) init(context.applicationContext)
        awaitUpdate()

        val dir = File(context.cacheDir, "stream_cache")
        if (!dir.exists()) dir.mkdirs()

        // Reuse an already-cached file for this song.
        findAudioFile(dir, songId)?.let { if (it.length() > 4096) return@withContext it.absolutePath }

        // Light eviction: keep the most recent 25 cached tracks.
        runCatching {
            val files = dir.listFiles { f -> f.isFile }?.sortedBy { it.lastModified() }.orEmpty()
            if (files.size >= 25) files.take(files.size - 24).forEach { it.delete() }
        }

        for (client in PLAYER_CLIENTS) {
            try {
                cleanAudioArtifacts(dir, songId)
                val template = File(dir, "$songId.%(ext)s").absolutePath
                val request = YoutubeDLRequest(watchUrl).apply {
                    addRuntimeAndNetOptions(this, context.applicationContext)
                    addOption("-o", template)
                    addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
                    addOption("--no-part")
                    addOption("--no-playlist")
                    addOption("--no-cache-dir")
                    addOption("--no-warnings")
                    addOption("--socket-timeout", "15")
                    if (client != null) {
                        addOption("--extractor-args", "youtube:player_client=$client")
                    }
                }
                YoutubeDL.getInstance().execute(request, null)
                findAudioFile(dir, songId)?.let { if (it.length() > 4096) return@withContext it.absolutePath }
            } catch (e: Exception) {
                Log.w(TAG, "downloadStream failed (client=${client ?: "default"}): ${e.message}")
            }
        }

        null
    }

    private fun cleanAudioArtifacts(dir: File, songId: String) {
        dir.listFiles { f ->
            val name = f.name
            name.startsWith("$songId.") && (
                name.endsWith(".part") ||
                AUDIO_EXTENSIONS.contains(name.substringAfterLast('.', "").lowercase())
            )
        }?.forEach { runCatching { it.delete() } }
    }

    private fun findAudioFile(dir: File, songId: String): File? {
        if (!dir.exists()) return null
        return dir.listFiles { f -> f.isFile && f.name.startsWith("$songId.") && f.length() > 0 }
            ?.maxByOrNull { f ->
                if (f.extension.equals("mp3", ignoreCase = true)) Long.MAX_VALUE else f.length()
            }
    }
}