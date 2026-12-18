package dev.musicandroid.net

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException

/**
 * YouTube and YouTube Music through [InnerTube]: search (songs or videos),
 * the audio stream behind a video, and YouTube Music's "start radio" mix.
 * Anonymous: no account, no API key.
 */
object YouTube {
    data class Candidate(
        val id: String,
        val title: String,
        val channel: String,
        val durationSecs: Long?,
        /// From a YouTube Music songs search: an audio upload, not a music video.
        val song: Boolean,
        val thumbnail: String = "",
        /// The YouTube Music album, for an artist's own uploads.
        val album: String = "",
    )

    /** A stream to read with [userAgent]: a direct file, or ([hls]) an HLS media playlist. */
    data class Audio(
        val url: String,
        val mime: String,
        val ext: String,
        val bitrate: Int,
        val expiresAt: Long,
        val userAgent: String,
        val size: Long? = null,
        val hls: Boolean = false,
    )

    private fun InnerTube.Song.candidate() = Candidate(
        id = id,
        title = title,
        channel = artists.joinToString(", "),
        durationSecs = duration?.toLong(),
        song = true,
        thumbnail = thumbnail ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg",
        album = album.orEmpty(),
    )

    fun searchSongs(query: String, count: Int = 5): List<Candidate> =
        runCatching { InnerTube.musicSearch(query).take(count).map { it.candidate() } }.getOrDefault(emptyList())

    /** Videos for a query, no live streams or shorts. */
    fun searchVideos(query: String, count: Int = 5): List<Candidate> = runCatching {
        InnerTube.search(query).filter { !it.live && !it.short }.take(count).map {
            Candidate(it.id, it.title, it.channel, it.duration?.toLong(), song = false, thumbnail = "https://i.ytimg.com/vi/${it.id}/hqdefault.jpg")
        }
    }.getOrDefault(emptyList())

    fun videoId(url: String?): String? {
        if (url == null) return null
        Regex("(?:v=|youtu\\.be/|/shorts/|/embed/)([A-Za-z0-9_-]{11})").find(url)?.let { return it.groupValues[1] }
        return url.takeIf { it.length == 11 && it.all { c -> c.isLetterOrDigit() || c == '_' || c == '-' } }
    }

    /** Lookups by video id: finished ones until they expire, and ones under way (a second asker waits for the first). */
    private val lookups = ConcurrentHashMap<String, CompletableFuture<Audio>>()

    /**
     * The best audio-only stream: Opus (YouTube's best), else AAC; from
     * VISIONOS's HLS when the TV client can't play the video. The first
     * lookup of a video can take up to 30 s (YouTube's ad-length hold).
     */
    fun audio(videoId: String): Audio {
        val mine = CompletableFuture<Audio>()
        val f = lookups.compute(videoId) { _, old ->
            val stale = old != null && old.isDone && (old.isCompletedExceptionally || old.getNow(null).expiresAt < System.currentTimeMillis() + 10 * 60_000)
            if (old == null || stale) mine else old
        }!!
        if (f === mine) {
            try {
                mine.complete(lookup(videoId))
            } catch (e: Exception) {
                lookups.remove(videoId, mine)
                mine.completeExceptionally(e)
            }
        }
        try {
            return f.get()
        } catch (e: ExecutionException) {
            throw (e.cause as? IOException) ?: IOException(e.cause?.message ?: "no audio for $videoId", e.cause)
        }
    }

    /** Start a lookup now, so a later [audio] finds it done. */
    fun prefetch(videoId: String) {
        if (lookups[videoId]?.let { !it.isCompletedExceptionally } == true) return
        Thread { runCatching { audio(videoId) } }.start()
    }

    /** Forget a looked-up stream (it stopped working). */
    fun forget(videoId: String) { lookups.remove(videoId) }

    private fun expiry(url: String) =
        Regex("[?&]expire=(\\d+)").find(url)?.groupValues?.get(1)?.toLongOrNull()?.times(1000) ?: (System.currentTimeMillis() + 3 * 3600_000L)

    private fun lookup(videoId: String): Audio {
        val p = InnerTube.player(videoId)
        if (p.live) throw IOException("this video is a live stream")
        p.bestAudio()?.let { s ->
            return Audio(
                url = s.url,
                mime = if (s.isOpus) "audio/webm" else "audio/mp4",
                ext = s.ext,
                bitrate = ((s.bitrate ?: 0) / 1000).toInt(),
                expiresAt = expiry(s.url),
                userAgent = p.userAgent,
                size = s.size,
            )
        }
        val hls = p.hls ?: throw IOException("no audio stream for $videoId")
        val media = InnerTube.hlsAudio(hls, p.userAgent)
        return Audio(media, "application/x-mpegURL", "m4a", 0, expiry(hls), p.userAgent, hls = true)
    }

    /** YouTube Music's radio for a video: songs with a similar sound and mood. */
    fun mix(videoId: String, count: Int): List<Candidate> = runCatching {
        InnerTube.radio(videoId).filter { it.id != videoId }.distinctBy { it.id }.take(count).map { it.candidate() }
    }.getOrDefault(emptyList())
}
