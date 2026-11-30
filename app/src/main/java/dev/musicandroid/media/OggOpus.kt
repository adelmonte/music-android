package dev.musicandroid.media

import android.media.MediaExtractor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rewraps YouTube's Opus (in WebM) as a tagged `.opus` file: the same packets,
 * no re-encoding, in Ogg pages after an OpusHead and an OpusTags carrying the
 * Vorbis comments and the cover (METADATA_BLOCK_PICTURE).
 */
object OggOpus {
    fun fromWebm(src: File, tags: Mp4Tags.Tags): ByteArray {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(src.path)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString("mime") == "audio/opus" }
                ?: throw IOException("no Opus track")
            ex.selectTrack(track)
            val head = ex.getTrackFormat(track).getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) } }
                ?.takeIf { it.size >= 19 && String(it, 0, 8, Charsets.ISO_8859_1) == "OpusHead" }
                ?: throw IOException("no OpusHead")
            val buf = ByteBuffer.allocate(1 shl 16)
            val packets = generateSequence {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n <= 0) null else ByteArray(n).also { buf.get(it, 0, n); ex.advance() }
            }
            return write(head, packets, tags)
        } finally {
            ex.release()
        }
    }

    /** An Ogg Opus file from an OpusHead and the stream's packets. */
    fun write(head: ByteArray, packets: Sequence<ByteArray>, tags: Mp4Tags.Tags): ByteArray {
        val w = Writer()
        w.page(listOf(head), 0, bos = true)
        w.packet(comments(tags), 0)
        w.flush()
        var granule = 0L
        for (p in packets) {
            granule += samples(p)
            w.packet(p, granule)
        }
        w.flush(eos = true)
        if (granule == 0L) throw IOException("no audio")
        return w.out.toByteArray()
    }

    /** 48 kHz samples in one packet, from its TOC byte (RFC 6716 §3.1). */
    private fun samples(p: ByteArray): Int {
        val config = (p[0].toInt() and 0xFF) shr 3
        val frame = when {
            config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
            config < 16 -> intArrayOf(480, 960)[config and 1]
            else -> intArrayOf(120, 240, 480, 960)[config and 3]
        }
        val frames = when (p[0].toInt() and 3) {
            0 -> 1
            3 -> if (p.size > 1) p[1].toInt() and 0x3F else 1
            else -> 2
        }
        return frame * frames
    }

    private fun comments(t: Mp4Tags.Tags): ByteArray {
        val list = buildList {
            add("TITLE=${t.title}")
            if (t.artist.isNotEmpty()) add("ARTIST=${t.artist}")
            if (t.albumArtist.isNotEmpty()) add("ALBUMARTIST=${t.albumArtist}")
            if (t.album.isNotEmpty()) add("ALBUM=${t.album}")
            t.year?.let { add("DATE=$it") }
            t.trackNo?.let { add("TRACKNUMBER=$it") }
            t.discNo?.let { add("DISCNUMBER=$it") }
            t.cover?.let { add("METADATA_BLOCK_PICTURE=" + java.util.Base64.getEncoder().encodeToString(picture(it))) }
        }
        val o = ByteArrayOutputStream()
        o.write("OpusTags".toByteArray())
        val vendor = "music-android".toByteArray()
        o.write(le32(vendor.size)); o.write(vendor)
        o.write(le32(list.size))
        for (c in list) {
            val b = c.toByteArray()
            o.write(le32(b.size)); o.write(b)
        }
        return o.toByteArray()
    }

    /** A FLAC PICTURE block: front cover. */
    private fun picture(img: ByteArray): ByteArray {
        val mime = (if (img.size > 3 && img[0] == 0x89.toByte() && img[1] == 'P'.code.toByte()) "image/png" else "image/jpeg").toByteArray()
        val b = ByteBuffer.allocate(32 + mime.size + img.size)
        b.putInt(3).putInt(mime.size).put(mime).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0).putInt(img.size).put(img)
        return b.array()
    }

    private fun le32(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private class Writer {
        val out = ByteArrayOutputStream()
        private val serial = (System.nanoTime() and 0x7FFFFFFF).toInt()
        private var seq = 0
        private val pending = mutableListOf<ByteArray>()
        private var pendingSegs = 0
        private var pendingBytes = 0
        private var granule = 0L

        private fun segs(p: ByteArray) = p.size / 255 + 1

        /** Whole packets per page, about 4 KB each; a packet too big for one page (the tags with a cover) spans several. */
        fun packet(p: ByteArray, endGranule: Long) {
            if (pending.isNotEmpty() && (pendingSegs + segs(p) > 255 || pendingBytes + p.size > 4096)) flush()
            pending += p
            pendingSegs += segs(p)
            pendingBytes += p.size
            granule = endGranule
        }

        fun flush(eos: Boolean = false) {
            if (pending.isEmpty() && !eos) return
            page(pending.toList(), granule, eos = eos)
            pending.clear(); pendingSegs = 0; pendingBytes = 0
        }

        fun page(packets: List<ByteArray>, granule: Long, bos: Boolean = false, eos: Boolean = false) {
            val lacing = mutableListOf<Int>()
            for (p in packets) {
                repeat(p.size / 255) { lacing += 255 }
                lacing += p.size % 255
            }
            val body = ByteArrayOutputStream().apply { packets.forEach { write(it) } }.toByteArray()
            // Split the lacing table into pages of at most 255 segments.
            var seg = 0
            var at = 0
            var first = true
            do {
                val n = minOf(255, lacing.size - seg)
                val part = lacing.subList(seg, seg + n)
                val len = part.sum()
                val last = seg + n == lacing.size
                // A page where no packet ends carries granule -1.
                val ends = last || part.any { it < 255 }
                var type = 0
                if (!first) type = type or 1
                if (bos && first) type = type or 2
                if (eos && last) type = type or 4
                val h = ByteBuffer.allocate(27 + n).order(ByteOrder.LITTLE_ENDIAN)
                h.put("OggS".toByteArray()).put(0).put(type.toByte()).putLong(if (ends) granule else -1L).putInt(serial).putInt(seq++).putInt(0).put(n.toByte())
                part.forEach { h.put(it.toByte()) }
                val pageBytes = h.array() + body.copyOfRange(at, at + len)
                val crc = crc(pageBytes)
                pageBytes[22] = crc.toByte(); pageBytes[23] = (crc shr 8).toByte(); pageBytes[24] = (crc shr 16).toByte(); pageBytes[25] = (crc shr 24).toByte()
                out.write(pageBytes)
                seg += n; at += len; first = false
            } while (seg < lacing.size)
        }
    }

    private val table = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04C11DB7 else r shl 1 }
        r
    }

    private fun crc(b: ByteArray): Int {
        var c = 0
        for (x in b) c = (c shl 8) xor table[((c ushr 24) xor (x.toInt() and 0xFF)) and 0xFF]
        return c
    }
}
