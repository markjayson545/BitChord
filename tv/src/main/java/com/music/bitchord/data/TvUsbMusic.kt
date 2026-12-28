package com.music.bitchord.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.music.bitchord.data.DebugLog as Log
import com.music.bitchord.data.model.Song
import java.io.File
import java.util.Locale

/**
 * Music on USB drives and other mounted storage, which MediaStore on a TV box
 * often does not index. Plugged into [LocalMediaRepository.extraLocalMusic], so
 * the phone's MediaStore scan stays the single source for everything else.
 */
object TvUsbMusic {
    private const val TAG = "BitChord"
    private const val MAX_DEPTH = 4

    private val audioExtensions = setOf(
        "mp3", "m4a", "flac", "wav", "ogg", "opus", "aac", "webm", "3gp",
    )

    fun install() {
        LocalMediaRepository.extraLocalMusic = ::withUsbDrives
    }

    private data class CachedMeta(
        val lastModified: Long,
        val length: Long,
        val title: String,
        val artist: String,
        val albumName: String?,
        val durationText: String?,
    )

    private val metadataCache = java.util.concurrent.ConcurrentHashMap<String, CachedMeta>()

    /** [found] (what MediaStore knows) plus any audio files on mounted storage it missed. */
    private fun withUsbDrives(context: Context, found: List<Song>): List<Song> {
        val songs = found.toMutableList()
        val knownPaths = found.mapNotNullTo(mutableSetOf()) { it.localPath }
        val visitedDirs = HashSet<String>()
        val retriever = runCatching { MediaMetadataRetriever() }.getOrNull()
        try {
            runCatching {
                File("/storage").takeIf { it.isDirectory }?.listFiles()?.forEach { volume ->
                    if (volume.isDirectory && volume.canRead() && volume.name != "self") {
                        scan(context, volume, songs, knownPaths, visitedDirs, retriever, MAX_DEPTH)
                    }
                }
            }.onFailure { Log.w(TAG, "Failed scanning /storage/ for USB drives: ${it.message}") }

            // Drives the app can reach through its own per-volume directories.
            runCatching {
                context.getExternalFilesDirs(null)?.forEach { externalDir ->
                    var root: File = externalDir ?: return@forEach
                    while (root.parentFile != null &&
                        root.parentFile?.name != "storage" &&
                        root.parentFile?.name != "Android"
                    ) {
                        root = root.parentFile ?: break
                    }
                    if (root.canRead() && root.name != "self") {
                        scan(context, root, songs, knownPaths, visitedDirs, retriever, MAX_DEPTH)
                    }
                }
            }
        } finally {
            runCatching { retriever?.release() }
        }

        return songs.distinctBy { it.localPath ?: it.localUri ?: it.videoId }
    }

    private fun scan(
        context: Context,
        dir: File,
        results: MutableList<Song>,
        knownPaths: MutableSet<String>,
        visitedDirs: MutableSet<String>,
        retriever: MediaMetadataRetriever?,
        maxDepth: Int,
    ) {
        if (maxDepth <= 0 || !dir.canRead() || dir.name.startsWith(".")) return
        val parentName = dir.parentFile?.name
        if (parentName == "Android" && (dir.name == "data" || dir.name == "obb")) return
        val canonical = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
        if (!visitedDirs.add(canonical)) return

        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                scan(context, file, results, knownPaths, visitedDirs, retriever, maxDepth - 1)
            } else if (file.isFile && file.extension.lowercase(Locale.ROOT) in audioExtensions) {
                if (knownPaths.add(file.absolutePath)) {
                    results.add(songFromFile(context, file, retriever))
                }
            }
        }
    }

    private fun songFromFile(
        context: Context,
        file: File,
        retriever: MediaMetadataRetriever?,
    ): Song {
        val uri = Uri.fromFile(file).toString()
        val path = file.absolutePath
        val lastMod = file.lastModified()
        val size = file.length()
        val cached = metadataCache[path]
        if (cached != null && cached.lastModified == lastMod && cached.length == size) {
            return Song(
                videoId = uri,
                title = cached.title,
                thumbnailUrl = null,
                artist = cached.artist,
                durationText = cached.durationText,
                albumName = cached.albumName,
                localUri = uri,
                localPath = path,
                fromAutoplay = false,
            )
        }

        var title = file.nameWithoutExtension
        var artist = "Unknown Artist"
        var albumName: String? = null
        var durationText: String? = null

        if (retriever != null) {
            runCatching {
                retriever.setDataSource(context, Uri.parse(uri))
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.takeIf { it.isNotBlank() }?.let { title = it }
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.takeIf { it.isNotBlank() }?.let { artist = it }
                albumName = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.takeUnless { it.isBlank() || it == "<unknown>" }
                durationText = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.takeIf { it > 0 }?.let(::formatDuration)
            }
        }

        metadataCache[path] = CachedMeta(lastMod, size, title, artist, albumName, durationText)
        return Song(
            videoId = uri,
            title = title,
            thumbnailUrl = null,
            artist = artist,
            durationText = durationText,
            albumName = albumName,
            localUri = uri,
            localPath = path,
            fromAutoplay = false,
        )
    }

    private fun formatDuration(ms: Long): String {
        val totalSecs = ms / 1000
        return String.format(Locale.ROOT, "%d:%02d", totalSecs / 60, totalSecs % 60)
    }
}
