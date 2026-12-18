package dev.musicandroid.net

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * YouTube and YouTube Music through InnerTube, YouTube's own JSON API: the
 * Kotlin side of yt-innertube, which music-tui and media-center use. No
 * account, no API key.
 *
 * Streams are asked for as the TV client, which serves every format (Opus
 * included) once the player JavaScript's challenges are solved; yt-dlp's EJS
 * solver does that in [engine]. Live streams, and anything the TV client
 * can't play, come from the VISIONOS client's HLS (AAC).
 *
 * Every call blocks.
 */
object InnerTube {
    private const val WEB_VERSION = "2.20260101.00.00"
    private const val MUSIC_VERSION = "1.20260101.01.00"
    private const val TV_VERSION = "5.20260707"
    const val TV_UA = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"
    const val VISION_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15"

    /** Runs a script and returns its last expression, a string. Set before the first [player]. */
    @Volatile var engine: ((String) -> String)? = null

    /** The solver's two scripts (lib, core). */
    @Volatile var scripts: (() -> Pair<String, String>)? = null

    /** Where preprocessed player scripts are kept between runs. */
    @Volatile var cacheDir: File = File(System.getProperty("java.io.tmpdir") ?: "/tmp", "yt-innertube")

    private val client: OkHttpClient = Http.client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build()
    private val probeClient: OkHttpClient = Http.client.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    private val JSON_TYPE = "application/json".toMediaType()

    private fun getText(url: String): String {
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("GET $url: HTTP ${r.code}")
            return r.body.string()
        }
    }

    private fun postJson(url: String, headers: Map<String, String>, body: JSONObject): JSONObject {
        val req = Request.Builder().url(url).post(body.toString().toRequestBody(JSON_TYPE))
        headers.forEach { (k, v) -> req.header(k, v) }
        client.newCall(req.build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("POST $url: HTTP ${r.code}")
            return JSONObject(r.body.string())
        }
    }

    /** An InnerTube call as the plain web client ([music]: YouTube Music's). */
    private fun innertube(music: Boolean, endpoint: String, body: JSONObject): JSONObject {
        val host = if (music) "music.youtube.com" else "www.youtube.com"
        body.put("context", JSONObject().put("client", JSONObject()
            .put("clientName", if (music) "WEB_REMIX" else "WEB")
            .put("clientVersion", if (music) MUSIC_VERSION else WEB_VERSION)
            .put("hl", "en").put("gl", "US")))
        return postJson("https://$host/youtubei/v1/$endpoint?prettyPrint=false", mapOf("Origin" to "https://$host"), body)
    }

    private var visitorId: Pair<String, Long>? = null

    /** A visitor id, without which the player endpoints answer LOGIN_REQUIRED. Kept for 6 hours. */
    @Synchronized private fun visitor(): String {
        visitorId?.takeIf { System.currentTimeMillis() - it.second < 6 * 3600_000L }?.let { return it.first }
        val v = innertube(false, "visitor_id", JSONObject())
        val id = v.optJSONObject("responseContext")?.optString("visitorData").orEmpty().ifEmpty { throw IOException("no visitor id") }
        visitorId = id to System.currentTimeMillis()
        return id
    }

    // --- lists ---------------------------------------------------------------

    data class Video(
        val id: String,
        val title: String,
        val channel: String,
        /** Seconds; null for live streams and when YouTube doesn't say. */
        val duration: Int?,
        val live: Boolean,
        val short: Boolean,
        val thumbnail: String?,
    )

    /** A YouTube Music song. */
    data class Song(
        val id: String,
        val title: String,
        val artists: List<String>,
        val album: String?,
        val duration: Int?,
        val thumbnail: String?,
    )

    private const val SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"

    private fun Any?.obj(key: String): JSONObject? = (this as? JSONObject)?.optJSONObject(key)
    private fun Any?.arr(key: String): JSONArray? = (this as? JSONObject)?.optJSONArray(key)
    private fun Any?.str(key: String): String? = (this as? JSONObject)?.opt(key) as? String
    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun text(v: JSONObject?): String? {
        v ?: return null
        v.str("simpleText")?.let { return it }
        v.str("content")?.let { return it }
        val runs = v.optJSONArray("runs") ?: return null
        return runs.objects().joinToString("") { it.optString("text") }
    }

    private fun isClock(s: String) = s.isNotEmpty() && ':' in s && s.all { it.isDigit() || it == ':' }

    fun clock(s: String): Int? {
        if (!isClock(s)) return null
        return s.split(':').fold(0 as Int?) { t, p -> p.toIntOrNull()?.let { n -> t?.times(60)?.plus(n) } }
    }

    /** Visit every (key, value); [f] returns true to not descend into that value. */
    private fun walk(v: Any?, f: (String, Any) -> Boolean) {
        when (v) {
            is JSONObject -> for (k in v.keys()) { val x = v.get(k); if (!f(k, x)) walk(x, f) }
            is JSONArray -> for (i in 0 until v.length()) walk(v.get(i), f)
        }
    }

    /** The biggest thumbnail listed; YouTube Music's covers are resized by their URL, to 544 px. */
    private fun largest(list: JSONArray?): String? {
        val url = list.objects().maxByOrNull { it.optInt("width") }?.str("url") ?: return null
        val cut = url.lastIndexOf("=w")
        return if (cut > 0 && "googleusercontent.com/" in url) url.substring(0, cut) + "=w544-h544-l90-rj" else url
    }

    private fun video(kind: String, v: JSONObject): Video? = when (kind) {
        "videoRenderer", "playlistVideoRenderer" -> v.str("videoId")?.let { id ->
            val owner = v.obj("ownerText").arr("runs")?.optJSONObject(0) ?: v.obj("shortBylineText").arr("runs")?.optJSONObject(0)
            val live = v.arr("badges").objects().any { it.obj("metadataBadgeRenderer").str("style") == "BADGE_STYLE_TYPE_LIVE_NOW" } ||
                v.arr("thumbnailOverlays").objects().any { it.obj("thumbnailOverlayTimeStatusRenderer").str("style") == "LIVE" }
            val url = v.obj("navigationEndpoint").obj("commandMetadata").obj("webCommandMetadata").str("url").orEmpty()
            Video(
                id = id,
                title = text(v.obj("title")).orEmpty(),
                channel = owner.str("text").orEmpty(),
                duration = text(v.obj("lengthText"))?.let(::clock) ?: v.str("lengthSeconds")?.toIntOrNull(),
                live = live,
                short = url.startsWith("/shorts/"),
                thumbnail = largest(v.obj("thumbnail").arr("thumbnails")),
            )
        }
        "lockupViewModel" -> if (v.str("contentType") != "LOCKUP_CONTENT_TYPE_VIDEO") null else v.str("contentId")?.let { id ->
            val meta = v.obj("metadata").obj("lockupMetadataViewModel")
            val rows = meta.obj("metadata").obj("contentMetadataViewModel").arr("metadataRows").objects()
                .map { r -> r.arr("metadataParts").objects().mapNotNull { it.obj("text").str("content") } }
            var badge: String? = null
            walk(v.opt("contentImage")) { k, b -> if (k == "thumbnailBadgeViewModel" && badge == null) badge = b.str("text"); false }
            Video(
                id = id,
                title = meta.obj("title").str("content").orEmpty(),
                channel = if (rows.size > 1) rows[0].firstOrNull().orEmpty() else "",
                duration = badge?.let(::clock),
                live = badge.equals("live", ignoreCase = true),
                short = false,
                thumbnail = largest(v.obj("contentImage").obj("thumbnailViewModel").obj("image").arr("sources")),
            )
        }
        else -> null
    }

    /** Artists and album from an "Artist • Album • 3:45" byline. */
    private fun credits(runs: List<JSONObject>): Pair<List<String>, String?> {
        fun page(r: JSONObject) = r.obj("navigationEndpoint").obj("browseEndpoint").obj("browseEndpointContextSupportedConfigs")
            .obj("browseEndpointContextMusicConfig").str("pageType")
        val artists = runs.filter { page(it) == "MUSIC_PAGE_TYPE_ARTIST" }.mapNotNull { it.str("text") }.toMutableList()
        if (artists.isEmpty()) runs.firstOrNull()?.str("text")?.takeIf { !isClock(it) }?.let { artists += it }
        val album = runs.firstOrNull { page(it) == "MUSIC_PAGE_TYPE_ALBUM" }?.str("text")
        return artists to album
    }

    private fun song(kind: String, v: JSONObject): Song? = when (kind) {
        "musicResponsiveListItemRenderer" -> {
            fun col(i: Int) = v.arr("flexColumns")?.optJSONObject(i).obj("musicResponsiveListItemFlexColumnRenderer").obj("text")
            val id = v.obj("playlistItemData").str("videoId")
                ?: col(0).arr("runs")?.optJSONObject(0).obj("navigationEndpoint").obj("watchEndpoint").str("videoId")
            id?.let {
                val runs = col(1).arr("runs").objects()
                val (artists, album) = credits(runs)
                Song(it, text(col(0)).orEmpty(), artists, album, runs.reversed().mapNotNull { r -> r.str("text")?.let(::clock) }.firstOrNull(),
                    largest(v.obj("thumbnail").obj("musicThumbnailRenderer").obj("thumbnail").arr("thumbnails")))
            }
        }
        "playlistPanelVideoRenderer" -> v.str("videoId")?.let {
            val (artists, album) = credits(v.obj("longBylineText").arr("runs").objects())
            Song(it, text(v.obj("title")).orEmpty(), artists, album, text(v.obj("lengthText"))?.let(::clock), largest(v.obj("thumbnail").arr("thumbnails")))
        }
        else -> null
    }

    private fun videos(v: JSONObject): List<Video> {
        val out = LinkedHashMap<String, Video>()
        walk(v) { k, x -> (x as? JSONObject)?.let { video(k, it) }?.also { out.putIfAbsent(it.id, it) } != null }
        return out.values.toList()
    }

    private fun songs(v: JSONObject): List<Song> {
        val out = LinkedHashMap<String, Song>()
        walk(v) { k, x -> (x as? JSONObject)?.let { song(k, it) }?.also { out.putIfAbsent(it.id, it) } != null }
        return out.values.toList()
    }

    /** YouTube video search, first page (videos only; shorts and live streams are marked, not dropped). */
    fun search(query: String): List<Video> = videos(innertube(false, "search", JSONObject().put("query", query).put("params", "EgIQAQ==")))

    /** YouTube Music song search: its first page, about 20 songs. */
    fun musicSearch(query: String): List<Song> = songs(innertube(true, "search", JSONObject().put("query", query).put("params", SONGS)))

    /** YouTube Music's "start radio" for a song: the song, then about 50 like it. */
    fun radio(video: String): List<Song> =
        songs(innertube(true, "next", JSONObject().put("playlistId", "RDAMVM$video").put("videoId", video).put("isAudioOnly", true)))

    // --- streams -------------------------------------------------------------

    enum class Client { Tv, VisionOs }

    data class Stream(
        val itag: Int,
        val url: String,
        /** "audio/webm", "video/mp4"… */
        val mime: String,
        /** "opus", "vp9", "mp4a.40.2"… */
        val codec: String,
        val video: Boolean,
        /** bit/s */
        val bitrate: Long?,
        val size: Long?,
        /** "ORIGINAL" or "OTHER", for videos with several audio tracks. */
        val audioTrack: String?,
    ) {
        val isOpus get() = codec == "opus"
        val ext get() = if (mime.endsWith("/webm")) "webm" else if (video) "mp4" else "m4a"
    }

    data class Player(
        val id: String,
        val title: String,
        val author: String?,
        val duration: Int?,
        val live: Boolean,
        val client: Client,
        /** Direct streams (TV client); empty for VISIONOS. */
        val streams: List<Stream>,
        /** The HLS master playlist (VISIONOS client). */
        val hls: String?,
        /** The User-Agent every request for these streams must carry. */
        val userAgent: String,
    ) {
        /** The best audio: original-language tracks, Opus over AAC, then the highest bitrate. */
        fun bestAudio(): Stream? {
            val audio = streams.filter { !it.video }
            val original = audio.filter { it.audioTrack == null || it.audioTrack == "ORIGINAL" }.ifEmpty { audio }
            return original.maxWithOrNull(compareBy<Stream>({ it.isOpus }, { it.bitrate ?: 0 }))
        }
    }

    /**
     * A video's details and streams. Asks as the TV client first (Opus); live
     * streams and anything it can't play come from VISIONOS (AAC). YouTube
     * holds the TV streams back for as long as the pre-roll ad would have
     * run, typically 5 to 30 seconds: this waits that out.
     */
    fun player(id: String): Player = try {
        tv(id)
    } catch (tvErr: Exception) {
        try {
            vision(id)
        } catch (e: Exception) {
            throw IOException("TV client: ${tvErr.message}; VISIONOS client: ${e.message}", tvErr)
        }
    }

    private fun clientContext(name: String, version: String, make: String, model: String, ua: String, os: String, osVersion: String, vd: String) =
        JSONObject().put("client", JSONObject()
            .put("clientName", name).put("clientVersion", version).put("deviceMake", make).put("deviceModel", model)
            .put("userAgent", ua).put("osName", os).put("osVersion", osVersion).put("hl", "en").put("gl", "US").put("visitorData", vd))

    private fun playable(v: JSONObject) {
        val st = v.optJSONObject("playabilityStatus")
        if (st.str("status") != "OK") throw IOException(st.str("reason") ?: st.str("status") ?: "unplayable")
    }

    private fun details(id: String, d: JSONObject?, client: Client, streams: List<Stream>, hls: String?, ua: String) = Player(
        id = id,
        title = d.str("title") ?: id,
        author = d.str("author"),
        duration = d.str("lengthSeconds")?.toIntOrNull()?.takeIf { it > 0 },
        live = d?.optBoolean("isLive") == true,
        client = client,
        streams = streams,
        hls = hls,
        userAgent = ua,
    )

    private fun form(s: String): Map<String, String> = s.split('&').mapNotNull { p ->
        val i = p.indexOf('=')
        if (i < 0) null else URLDecoder.decode(p.substring(0, i), "UTF-8") to URLDecoder.decode(p.substring(i + 1), "UTF-8")
    }.toMap()

    private fun tv(id: String): Player {
        val vd = visitor()
        val js = Solver.player()
        val body = JSONObject()
            .put("context", clientContext("TVHTML5", TV_VERSION, "Samsung", "UKS9800", TV_UA, "Tizen", "2.4.0", vd))
            .put("videoId", id)
            .put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS").put("signatureTimestamp", js.sts)))
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
        val v = postJson(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            mapOf("User-Agent" to TV_UA, "X-YouTube-Client-Name" to "7", "X-YouTube-Client-Version" to TV_VERSION, "X-Goog-Visitor-Id" to vd, "Origin" to "https://www.youtube.com"),
            body,
        )
        playable(v)
        val adaptive = v.obj("streamingData").arr("adaptiveFormats").objects().ifEmpty { throw IOException("no formats") }
        if (v.obj("videoDetails")?.optBoolean("isLive") == true || adaptive.any { it.has("targetDurationSec") }) throw IOException("live stream")

        class Raw(val f: JSONObject, val url: HttpUrl, val sig: Pair<String, String>?)
        val raws = adaptive.mapNotNull { f ->
            if (f.has("drmFamilies")) return@mapNotNull null
            val (link, sig) = f.str("url")?.let { it to null } ?: f.str("signatureCipher")?.let { c ->
                val q = form(c)
                val u = q["url"] ?: return@mapNotNull null
                val s = q["s"] ?: return@mapNotNull null
                u to (s to (q["sp"] ?: "signature"))
            } ?: return@mapNotNull null
            link.toHttpUrlOrNull()?.let { Raw(f, it, sig) }
        }.ifEmpty { throw IOException("no formats") }
        val ns = raws.mapNotNull { it.url.queryParameter("n") }.distinct().sorted()
        val sigs = raws.mapNotNull { it.sig?.first }.distinct().sorted()
        val (nAns, sAns) = Solver.solve(js, ns, sigs)
        val streams = raws.map { r ->
            val b = r.url.newBuilder().query(null)
            for (i in 0 until r.url.querySize) {
                val k = r.url.queryParameterName(i)
                val value = r.url.queryParameterValue(i).orEmpty()
                b.addQueryParameter(k, if (k == "n") nAns[value] ?: throw IOException("n challenge unsolved") else value)
            }
            r.sig?.let { (s, sp) -> b.addQueryParameter(sp, sAns[s] ?: throw IOException("signature unsolved")) }
            val mime = r.f.optString("mimeType")
            Stream(
                itag = r.f.optInt("itag"),
                url = b.build().toString(),
                mime = mime.substringBefore(';'),
                codec = mime.substringAfter("codecs=\"", "").substringBefore('"'),
                video = mime.startsWith("video/"),
                bitrate = r.f.optLong("averageBitrate").takeIf { it > 0 } ?: r.f.optLong("bitrate").takeIf { it > 0 },
                size = r.f.str("contentLength")?.toLongOrNull(),
                audioTrack = r.f.obj("audioTrack")?.let { t -> if (t.optBoolean("audioIsDefault")) "ORIGINAL" else "OTHER" },
            )
        }
        val wait = adWait(v)
        if (wait > 0) Thread.sleep(((wait + 1) * 1000).toLong())
        val probe = streams.firstOrNull { !it.video } ?: streams.first()
        if (!pastFirstChunk(probe.url)) throw IOException("YouTube refused the TV client's streams")
        val d = v.optJSONObject("videoDetails")?.takeIf { it.has("title") }
            ?: runCatching { innertube(false, "player", JSONObject().put("videoId", id).put("contentCheckOk", true).put("racyCheckOk", true)).optJSONObject("videoDetails") }.getOrNull()
        return details(id, d, Client.Tv, streams, null, TV_UA)
    }

    private fun vision(id: String): Player {
        val vd = visitor()
        val body = JSONObject()
            .put("context", clientContext("VISIONOS", "1.02", "Apple", "RealityDevice17,1", VISION_UA, "visionOS", "26.5.23O471", vd))
            .put("videoId", id)
            .put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS")))
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
        val v = postJson(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            mapOf("User-Agent" to VISION_UA, "X-YouTube-Client-Name" to "101", "X-YouTube-Client-Version" to "1.02", "X-Goog-Visitor-Id" to vd, "Origin" to "https://www.youtube.com"),
            body,
        )
        playable(v)
        val hls = v.obj("streamingData").str("hlsManifestUrl") ?: throw IOException("no HLS manifest")
        return details(id, v.optJSONObject("videoDetails"), Client.VisionOs, emptyList(), hls, VISION_UA)
    }

    /** Seconds YouTube keeps streams unavailable: its pre-roll ads' length, or their skip time. */
    private fun adWait(v: JSONObject): Double {
        val ads = mutableListOf<Any?>()
        for (p in v.arr("adPlacements").objects()) {
            val r = p.obj("adPlacementRenderer")
            if (r.obj("config").obj("adPlacementConfig").str("kind") == "AD_PLACEMENT_KIND_START") ads += r?.opt("renderer")
        }
        for (s in v.arr("adSlots").objects()) {
            val r = s.obj("adSlotRenderer")
            if (r.obj("adSlotMetadata").str("triggerEvent") == "SLOT_TRIGGER_EVENT_BEFORE_CONTENT") ads += r?.opt("fulfillmentContent")
        }
        var total = 0.0
        for (a in ads) walk(a) { k, r ->
            if (k != "instreamVideoAdRenderer") return@walk false
            val length = r.str("playerVars")?.let { form(it)["length_seconds"]?.toDoubleOrNull() }
            val skip = (r as? JSONObject)?.takeIf { it.has("skipOffsetMilliseconds") }?.optDouble("skipOffsetMilliseconds")?.div(1000)
            total += skip ?: length ?: 0.0
            true
        }
        return total
    }

    /** Streams that would be cut off serve their first kilobytes only; ask for a later piece. */
    private fun pastFirstChunk(url: String): Boolean = runCatching {
        probeClient.newCall(Request.Builder().url(url).header("Range", "bytes=1048576-1049599").header("User-Agent", TV_UA).build()).execute().use {
            it.code == 200 || it.code == 206 || it.code == 416
        }
    }.getOrDefault(false)

    /** The audio rendition of an HLS master playlist that its highest-bandwidth variant uses. */
    fun hlsAudio(master: String, ua: String): String {
        val body = client.newCall(Request.Builder().url(master).header("User-Agent", ua).build()).execute().use { it.body.string() }
        val lines = body.lines()
        fun attr(line: String, key: String): String? {
            val at = Regex("(?:^|[:,])$key=(\"[^\"]*\"|[^,]*)").find(line) ?: return null
            return at.groupValues[1].trim('"')
        }
        val best = lines.filter { it.startsWith("#EXT-X-STREAM-INF") }.maxByOrNull { attr(it, "BANDWIDTH")?.toLongOrNull() ?: 0 }
        val group = best?.let { attr(it, "AUDIO") }
        return lines.filter { it.startsWith("#EXT-X-MEDIA") && "TYPE=AUDIO" in it }
            .firstOrNull { group == null || attr(it, "GROUP-ID") == group }
            ?.let { attr(it, "URI") } ?: throw IOException("no audio playlist")
    }

    // --- the player JavaScript's challenges ----------------------------------

    /**
     * Stream signatures and the `n` parameter, solved by yt-dlp's EJS solver
     * (github.com/yt-dlp/ejs 0.8.0, plus its unreleased fix #81).
     */
    object Solver {
        class Js(val id: String, val sts: Int, var code: String, var preprocessed: Boolean)

        private fun between(s: String, a: String, b: String): String? {
            val i = s.indexOf(a).takeIf { it >= 0 } ?: return null
            val rest = s.substring(i + a.length)
            val j = rest.indexOf(b).takeIf { it >= 0 } ?: return null
            return rest.substring(0, j)
        }

        /** The current web player: its id, signature timestamp and code (preprocessed once cached). */
        fun player(): Js {
            val iframe = getText("https://www.youtube.com/iframe_api")
            val id = (between(iframe, "player\\/", "\\/") ?: between(iframe, "player/", "/"))
                ?.takeIf { it.length == 8 && it.all { c -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' } }
                ?: throw IOException("no player version in iframe_api")
            val dir = File(cacheDir, "player/$id")
            runCatching {
                return Js(id, File(dir, "sts").readText().trim().toInt(), File(dir, "pre.js").readText(), true)
            }
            val code = getText("https://www.youtube.com/s/player/$id/player_ias.vflset/en_US/base.js")
            val sts = listOf("signatureTimestamp:", "sts:").firstNotNullOfOrNull { k ->
                code.split(k).getOrNull(1)?.trimStart()?.takeWhile { it.isDigit() }?.takeIf { it.length == 5 }
            }?.toInt() ?: throw IOException("no signature timestamp in player $id")
            return Js(id, sts, code, false)
        }

        private val solving = Any()

        /** Answers to `n` and signature challenges: (n → n', s → signature). */
        fun solve(p: Js, n: List<String>, sig: List<String>): Pair<Map<String, String>, Map<String, String>> {
            val requests = JSONArray()
            if (n.isNotEmpty()) requests.put(JSONObject().put("type", "n").put("challenges", JSONArray(n)))
            if (sig.isNotEmpty()) requests.put(JSONObject().put("type", "sig").put("challenges", JSONArray(sig)))
            if (requests.length() == 0) return emptyMap<String, String>() to emptyMap()
            val run = engine ?: throw IOException("no JavaScript engine")
            val (lib, core) = scripts?.invoke() ?: throw IOException("no solver scripts")
            // One solve at a time: the first one after a player update preprocesses (and caches) it.
            synchronized(solving) {
                val input = if (p.preprocessed) JSONObject().put("type", "preprocessed").put("preprocessed_player", p.code).put("requests", requests)
                else JSONObject().put("type", "player").put("player", p.code).put("requests", requests).put("output_preprocessed", true)
                val out = JSONObject(run("$lib\nObject.assign(globalThis, lib);\n$core\nJSON.stringify(jsc($input));"))
                if (out.optString("type") != "result") throw IOException("JS solver: ${out.optString("error", "failed")}")
                out.str("preprocessed_player")?.let { pre ->
                    val dir = File(cacheDir, "player/${p.id}")
                    if (dir.mkdirs() || dir.isDirectory) runCatching {
                        File(dir, "pre.js").writeText(pre)
                        File(dir, "sts").writeText(p.sts.toString())
                    }
                    p.code = pre
                    p.preprocessed = true
                }
                val answers = listOf(HashMap<String, String>(), HashMap<String, String>())
                val responses = out.optJSONArray("responses") ?: JSONArray()
                for (i in 0 until requests.length()) {
                    val req = requests.getJSONObject(i)
                    val resp = responses.optJSONObject(i) ?: continue
                    if (resp.optString("type") != "result") throw IOException("JS solver (${req.optString("type")}): ${resp.optString("error", "failed")}")
                    val slot = if (req.optString("type") == "n") answers[0] else answers[1]
                    val data = resp.optJSONObject("data") ?: continue
                    for (k in data.keys()) (data.opt(k) as? String)?.let { slot[k] = it }
                }
                return answers[0] to answers[1]
            }
        }
    }
}
