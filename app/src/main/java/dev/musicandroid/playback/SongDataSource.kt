package dev.musicandroid.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import dev.musicandroid.data.Store
import dev.musicandroid.media.Downloads
import dev.musicandroid.net.Http
import dev.musicandroid.net.Matcher
import dev.musicandroid.net.YouTube
import java.io.IOException

/**
 * Everything the player reads. `music://song/<key>` is the downloaded file,
 * else the song's YouTube stream: read in ranged pieces with the User-Agent
 * of the client that asked for it (googlevideo throttles one long request),
 * or, from VISIONOS, its HLS segments one after another (MPEG-TS, which
 * plays as one stream). Anything else goes to the usual sources.
 */
class SongDataSource(private val context: Context, private val default: DataSource, private val http: HttpDataSource) : DataSource {
    class Factory(context: Context) : DataSource.Factory {
        private val context = context.applicationContext
        private val http = OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(mapOf("User-Agent" to Http.USER_AGENT))

        override fun createDataSource(): DataSource =
            SongDataSource(context, DefaultDataSource.Factory(context, http).createDataSource(), http.createDataSource())
    }

    companion object {
        private const val SCHEME = "music"
        private const val CHUNK = 4L shl 20

        fun uri(key: String): Uri = Uri.Builder().scheme(SCHEME).authority("song").appendPath(key).build()
    }

    private var uri: Uri? = null
    private var mode = 0 // 0 closed, 1 default, 2 ranged, 3 hls

    // Ranged: the stream, where reading is, where this read ends (-1: unknown), and whether the open piece is the last.
    private var url = ""
    private var headers = emptyMap<String, String>()
    private var pos = 0L
    private var end = -1L
    private var lastPiece = false
    private var pieceOpen = false

    // HLS: the segments left, and bytes still to skip to reach the asked-for position.
    private var segments = ArrayDeque<String>()
    private var skip = 0L

    override fun addTransferListener(transferListener: TransferListener) {
        default.addTransferListener(transferListener)
        http.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        if (dataSpec.uri.scheme != SCHEME) {
            mode = 1
            return default.open(dataSpec)
        }
        val key = dataSpec.uri.lastPathSegment ?: throw IOException("bad song")
        Downloads.file(context, key)?.let {
            mode = 1
            return default.open(dataSpec.withUri(Uri.parse(it.uri)))
        }
        val t = Store.known[key] ?: throw IOException("unknown song")
        val video = Matcher.videoFor(t) ?: throw IOException("Couldn't find “${t.title}” on YouTube")
        val audio = try {
            YouTube.audio(video)
        } catch (e: IOException) {
            // That upload is gone or blocked: try the next match.
            if (t.key.startsWith("yt:")) throw e
            Matcher.reject(t)
            val next = Matcher.videoFor(t) ?: throw IOException("No playable match for “${t.title}”")
            YouTube.audio(next)
        }
        url = audio.url
        headers = mapOf("User-Agent" to audio.userAgent)
        if (audio.hls) {
            mode = 3
            val body = String(Http.bytes(audio.url, headers))
            val base = java.net.URI(audio.url)
            segments = ArrayDeque(body.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { base.resolve(it).toString() })
            skip = dataSpec.position
            pieceOpen = false
            return C.LENGTH_UNSET.toLong()
        }
        mode = 2
        pos = dataSpec.position
        end = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> pos + dataSpec.length
            audio.size != null -> audio.size
            else -> -1
        }
        openPiece()
        return if (end >= 0) end - pos else C.LENGTH_UNSET.toLong()
    }

    private fun openPiece() {
        val want = if (end >= 0) minOf(CHUNK, end - pos) else CHUNK
        val opened = http.open(DataSpec.Builder().setUri(url).setPosition(pos).setLength(want).setHttpRequestHeaders(headers).build())
        pieceOpen = true
        lastPiece = (end >= 0 && pos + want >= end) || opened == C.LENGTH_UNSET.toLong() || opened < want
    }

    private fun nextSegment(): Boolean {
        val next = segments.removeFirstOrNull() ?: return false
        http.open(DataSpec.Builder().setUri(next).setHttpRequestHeaders(headers).build())
        pieceOpen = true
        return true
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = when {
        length == 0 -> 0
        mode == 1 -> default.read(buffer, offset, length)
        mode == 2 -> readRanged(buffer, offset, length)
        mode == 3 -> readHls(buffer, offset, length)
        else -> C.RESULT_END_OF_INPUT
    }

    private fun readRanged(buffer: ByteArray, offset: Int, length: Int): Int {
        while (end !in 0..pos) {
            if (!pieceOpen) openPiece()
            val n = http.read(buffer, offset, if (end >= 0) minOf(length.toLong(), end - pos).toInt() else length)
            if (n != C.RESULT_END_OF_INPUT) {
                pos += n
                return n
            }
            http.close()
            pieceOpen = false
            if (lastPiece) break
        }
        return C.RESULT_END_OF_INPUT
    }

    private fun readHls(buffer: ByteArray, offset: Int, length: Int): Int {
        while (pieceOpen || nextSegment()) {
            val n = http.read(buffer, offset, length)
            if (n == C.RESULT_END_OF_INPUT) {
                http.close()
                pieceOpen = false
                continue
            }
            if (skip == 0L) return n
            val drop = minOf(skip, n.toLong()).toInt()
            skip -= drop
            if (drop < n) {
                System.arraycopy(buffer, offset + drop, buffer, offset, n - drop)
                return n - drop
            }
        }
        return C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = uri

    override fun getResponseHeaders(): Map<String, List<String>> = if (mode == 1) default.responseHeaders else emptyMap()

    override fun close() {
        try {
            if (mode == 1) default.close() else if (pieceOpen) http.close()
        } finally {
            mode = 0
            pieceOpen = false
            uri = null
        }
    }
}
