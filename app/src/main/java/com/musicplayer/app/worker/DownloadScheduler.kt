package com.musicplayer.app.worker

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.musicplayer.app.data.local.database.PlaylistDao
import com.musicplayer.app.data.local.database.SongDao
import com.musicplayer.app.data.local.database.entity.PlaylistEntity
import com.musicplayer.app.data.local.database.entity.PlaylistSongCrossRef
import com.musicplayer.app.data.local.database.entity.toDomain
import com.musicplayer.app.data.local.database.entity.toEntity
import com.musicplayer.app.data.model.Song
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Schedules one independent WorkManager job per song.
 *
 * The old implementation appended every song to a single unique chain, so a single
 * failed download cancelled every song queued after it. Per-song unique work gives
 * each song its own retry/cancel lifecycle, while KEEP deduplicates repeated taps.
 */
@Singleton
class DownloadScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao
) {
    companion object {
        private const val TAG = "DownloadScheduler"
        const val UNIQUE_PREFIX = "download_"
        const val DOWNLOADS_PLAYLIST_ID = "downloads_playlist"
        const val TAG_DOWNLOAD_TASK = "download_task"

        fun uniqueWorkName(songId: String) = "$UNIQUE_PREFIX$songId"
        fun songTag(songId: String) = "id_$songId"
    }

    private val workManager: WorkManager
        get() = WorkManager.getInstance(context)

    /**
     * Inserts the song if needed, adds it to the Downloads playlist and enqueues a
     * single-song download job. Returns false when the song is already on disk or
     * could not be queued (missing DB row).
     */
    suspend fun enqueue(song: Song): Boolean {
        songDao.insertSong(song.toEntity())
        val stored = songDao.getSongById(song.id) ?: run {
            Log.w(TAG, "enqueue: song ${song.id} missing after insert")
            return false
        }
        if (stored.isDownloaded && stored.localPath != null && File(stored.localPath).exists()) {
            Log.d(TAG, "enqueue: ${song.id} already downloaded, skipping")
            return false
        }
        ensureDownloadsPlaylist()
        ensureInDownloadsPlaylist(song.id)
        val url = stored.streamUrl?.takeIf { it.isNotBlank() }
            ?: song.streamUrl?.takeIf { it.isNotBlank() }
            ?: "https://www.youtube.com/watch?v=${stored.id}"
        enqueueWork(stored.id, url)
        return true
    }

    /** Enqueue by id using the existing DB row (used by favorites auto-download). */
    suspend fun enqueueById(songId: String): Boolean {
        val song = songDao.getSongById(songId)?.toDomain() ?: run {
            Log.w(TAG, "enqueueById: song $songId not in database")
            return false
        }
        return enqueue(song)
    }

    fun cancel(songId: String) {
        workManager.cancelUniqueWork(uniqueWorkName(songId))
    }

    private suspend fun ensureDownloadsPlaylist() {
        playlistDao.insertPlaylist(
            PlaylistEntity(
                id = DOWNLOADS_PLAYLIST_ID,
                name = "Downloads",
                description = "Your downloaded tracks",
                thumbnailUrl = null
            )
        )
    }

    private suspend fun ensureInDownloadsPlaylist(songId: String) {
        if (!playlistDao.isSongInPlaylist(DOWNLOADS_PLAYLIST_ID, songId)) {
            playlistDao.insertSongToPlaylist(
                PlaylistSongCrossRef(DOWNLOADS_PLAYLIST_ID, songId, System.currentTimeMillis())
            )
        }
    }

    private fun enqueueWork(songId: String, songUrl: String) {
        val inputData = Data.Builder()
            .putString("song_id", songId)
            .putString("song_url", songUrl)
            .build()

        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(inputData)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                15,
                TimeUnit.SECONDS
            )
            .addTag(TAG_DOWNLOAD_TASK)
            .addTag(songTag(songId))
            .build()

        workManager.enqueueUniqueWork(
            uniqueWorkName(songId),
            ExistingWorkPolicy.KEEP,
            request
        )
    }
}
