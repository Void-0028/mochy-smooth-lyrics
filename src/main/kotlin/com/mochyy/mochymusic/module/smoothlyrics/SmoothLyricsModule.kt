package com.mochyy.mochymusic.module.smoothlyrics

import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.LyricsModule
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.StreamOption
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Base64

/**
 * Smooth Lyrics v2.0.0 — verified multi-source word/syllable-synced lyrics
 * module for Mochy.
 *
 * Key fixes over v1:
 * 1. Emits Mochy's EXACT pipe-delimited word timing format (<word:start:end|...>)
 *    so LyricsUtils.parseLyrics() preserves real word end times instead of
 *    stretching the last word to nextLineStartTime (LyricsUtils.kt:630).
 * 2. Properly parses TTML XML (which Mochy's built-in LyricsUtils does NOT parse).
 * 3. Uses only live-verified API endpoints (removed dead prjktla/vercel/atomix,
 *    fixed Unison to /lyrics?v=, NetEase to /api/cloudsearch/pc + YRC, added
 *    live-verified lyricsplus.binimum.org + lyrics-api.boidu.dev).
 * 4. Persists all settings inside Mochy's ModuleStorage (host.storage).
 */
class SmoothLyricsModule : LyricsModule, ModuleFields {
    override val info = ModuleInfo(
        id = "smooth-lyrics",
        name = "Smooth Lyrics (Fixed Timing)",
        description = "Verified multi-source word/syllable-synced lyrics in Mochy's exact <word:start:end|...> format.",
        version = "2.0.0",
        author = "Community",
        sourceUrl = "https://github.com/Void-0028/mochy-smooth-lyrics",
    )

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = "timing_mode",
            label = "Trailing Word Timing",
            kind = FieldKind.Select,
            default = "balanced",
            description = "How tightly stretched trailing words before pauses are clamped.",
            options = listOf(
                StreamOption("balanced", "Balanced", "Natural ballad feel, fixes 2-4s stretched gaps."),
                StreamOption("snappy", "Snappy", "Crisp short endings; reduces Style 1 held-note swell."),
                StreamOption("natural", "Natural", "Keeps longer sustained notes; caps extreme stretches."),
                StreamOption("exact", "Exact (Unclamped)", "Keeps exact source end times without Mochy's line-end stretch."),
            ),
        ),
        ModuleField(
            id = "preserve_agents",
            label = "Preserve Duet / Backing Tags",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Keeps {agent:v1}/{agent:v2} and {bg} tags for duet alignment.",
        ),
        ModuleField(
            id = "apple_music_media_user_token",
            label = "Apple Music Media-User-Token",
            kind = FieldKind.Text,
            hint = "Optional media-user-token cookie",
            description = "Enables direct Apple Music syllable-synced TTML lyrics.",
        ),
        ModuleField(
            id = "apple_music_dev_token",
            label = "Apple Music Developer Token",
            kind = FieldKind.Text,
            hint = "Optional Apple Music JWT",
            description = "Used together with Media-User-Token for direct Apple Music lyrics.",
        ),
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var host: ModuleHost? = null

    override fun attach(host: ModuleHost) {
        this.host = host
        SmoothLyricsConfig.attach(host.storage)
    }

    override fun onFields(values: Map<String, String>) {
        values["timing_mode"]?.let { SmoothLyricsConfig.timingMode = it }
        values["preserve_agents"]?.let { SmoothLyricsConfig.preserveAgents = it.equals("true", ignoreCase = true) }
        values["apple_music_media_user_token"]?.let { SmoothLyricsConfig.appleMusicMediaUserToken = it }
        values["apple_music_dev_token"]?.let { SmoothLyricsConfig.appleMusicDevToken = it }
    }

    override suspend fun lyrics(track: TrackQuery): String? {
        val title = track.title.trim()
        val artist = track.artists.firstOrNull()?.trim().orEmpty()
        val album = track.album?.trim()
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        if (title.isEmpty()) return null

        val mode = LyricsTimingFixer.TimingMode.fromId(SmoothLyricsConfig.timingMode)
        val preserveAgents = SmoothLyricsConfig.preserveAgents
        log("Searching '$title' by '$artist' (${durationSec}s) mode=${mode.name}")

        var bestLine: String? = null
        var bestPlain: String? = null

        fun handleLines(sourceName: String, lines: List<LyricsTimingFixer.LyricLine>, headers: List<String> = emptyList()): String? {
            if (lines.isEmpty()) return null
            val hasWords = lines.any { it.words.isNotEmpty() }
            if (hasWords) {
                val out = LyricsTimingFixer.toMochyFormat(lines, mode, preserveAgents, headers)
                log("HIT word/syllable-synced from $sourceName (${lines.size} lines)")
                return out
            }
            if (bestLine == null) {
                bestLine = LyricsTimingFixer.toMochyFormat(lines, mode, preserveAgents, headers)
                log("Stashed line-synced fallback from $sourceName (${lines.size} lines)")
            }
            return null
        }

        fun handleRawLrc(sourceName: String, raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.contains("<p", ignoreCase = true) && trimmed.contains("begin=", ignoreCase = true)) {
                return handleLines(sourceName, LyricsConverter.parseTtml(trimmed))
            }
            if (Regex("""<\d{1,2}:\d{2}\.\d{2,3}>""").containsMatchIn(trimmed)) {
                return handleLines(sourceName, LyricsConverter.parseEnhancedLrc(trimmed))
            }
            if (Regex("""^\[\d{1,2}:\d{2}\.\d{2,3}\]""", RegexOption.MULTILINE).containsMatchIn(trimmed)) {
                if (bestLine == null) {
                    bestLine = trimmed
                    log("Stashed line-synced fallback from $sourceName")
                }
            } else if (bestPlain == null) {
                bestPlain = trimmed
                log("Stashed plain fallback from $sourceName")
            }
            return null
        }

        // 1. Apple Music Direct (only when user provided tokens)
        fetchAppleMusicDirect(title, artist, album)?.let { ttml ->
            handleLines("Apple Music Direct", LyricsConverter.parseTtml(ttml))?.let { return it }
        }

        // 2. Unison by BetterLyrics (verified /lyrics?v=<videoId>)
        fetchUnison(track.videoId)?.let { (creditHeader, ttml) ->
            val headers = listOfNotNull(creditHeader)
            handleLines("Unison", LyricsConverter.parseTtml(ttml), headers)?.let { return it }
        }

        // 3. BetterLyrics TTML (verified lyrics-api.boidu.dev/getLyrics)
        fetchBetterLyricsTtml(title, artist, album, durationSec)?.let { ttml ->
            handleLines("BetterLyrics TTML", LyricsConverter.parseTtml(ttml))?.let { return it }
        }

        // 4. LyricsPlus / YouLyPlus (verified lyricsplus.binimum.org/v2/lyrics/get)
        fetchLyricsPlus(title, artist, album, durationSec)?.let { (sourceUrl, lines) ->
            val label = if (sourceUrl?.contains("lrc.red") == true) "YouLyPlus/lrc.red" else "LyricsPlus"
            handleLines(label, lines)?.let { return it }
        }

        // 5. NetEase Cloud (verified /api/cloudsearch/pc + YRC word-sync)
        fetchNetEase(title, artist)?.let { (isYrc, payload) ->
            if (isYrc) {
                handleLines("NetEase YRC", LyricsConverter.parseNetEaseYrc(payload))?.let { return it }
            } else {
                handleRawLrc("NetEase LRC", payload)?.let { return it }
            }
        }

        // 6. KuGou (verified search + KRC syllable XOR/zlib or LRC)
        fetchKuGou(title, artist, durationSec)?.let { (isKrc, lines, rawLrc) ->
            if (isKrc && lines.isNotEmpty()) {
                handleLines("KuGou KRC", lines)?.let { return it }
            } else if (!rawLrc.isNullOrBlank()) {
                handleRawLrc("KuGou LRC", rawLrc)?.let { return it }
            }
        }

        // 7. Musixmatch Direct (auto-cached anonymous token)
        fetchMusixmatch(title, artist, durationSec)?.let { raw ->
            handleRawLrc("Musixmatch", raw)?.let { return it }
        }

        // 8. SimpMusic (line-synced by YouTube videoId)
        fetchSimpMusic(track.videoId)?.let { raw ->
            handleRawLrc("SimpMusic", raw)?.let { return it }
        }

        // 9. LrcLib (line-synced / plain fallback)
        fetchLrcLib(title, artist, album, durationSec)?.let { raw ->
            handleRawLrc("LrcLib", raw)?.let { return it }
        }

        return bestLine ?: bestPlain
    }

    private fun fetchAppleMusicDirect(title: String, artist: String, album: String?): String? {
        val devToken = SmoothLyricsConfig.appleMusicDevToken
        val mediaUserToken = SmoothLyricsConfig.appleMusicMediaUserToken
        if (devToken.isBlank() || mediaUserToken.isBlank()) return null

        val term = enc(listOfNotNull(title, artist.takeIf { it.isNotBlank() }, album).joinToString(" "))
        val headers = mapOf(
            "Authorization" to "Bearer $devToken",
            "Media-User-Token" to mediaUserToken,
            "Origin" to "https://music.apple.com",
        )
        val search = httpGet("https://amp-api.music.apple.com/v1/catalog/us/search?term=$term&types=songs&limit=1", headers)
            ?: return null
        val songId = runCatching {
            json.parseToJsonElement(search).jsonObject["results"]?.jsonObject
                ?.get("songs")?.jsonObject?.get("data")?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
        }.getOrNull() ?: return null

        val resp = httpGet("https://amp-api.music.apple.com/v1/catalog/us/songs/$songId/syllable-lyrics", headers)
            ?: return null
        return runCatching {
            json.parseToJsonElement(resp).jsonObject["data"]?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("attributes")?.jsonObject
                ?.get("ttml")?.jsonPrimitive?.content?.takeIf { it.contains("<p") }
        }.getOrNull()
    }

    private fun fetchUnison(videoId: String?): Pair<String?, String>? {
        val vid = videoId?.takeIf { it.isNotBlank() } ?: return null
        val body = httpGet("https://unison.betterlyrics.org/lyrics?v=${enc(vid)}") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            if (root["success"]?.jsonPrimitive?.content != "true") return@runCatching null
            val data = root["data"]?.jsonObject ?: return@runCatching null
            val lyr = data["lyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val curator = data["curator"]?.jsonObject
            val submitterId = curator?.get("id")?.jsonPrimitive?.content.orEmpty()
            val submitterName = curator?.get("name")?.jsonPrimitive?.content.orEmpty()
            val credit = if (submitterName.isNotBlank()) "[unison:$vid|$submitterId|$submitterName]" else null
            credit to lyr
        }.getOrNull()
    }

    private fun fetchBetterLyricsTtml(title: String, artist: String, album: String?, durationSec: Int): String? {
        val params = buildString {
            append("s=").append(enc(title))
            if (artist.isNotEmpty()) append("&a=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&al=").append(enc(album))
            if (durationSec > 0) append("&d=").append(durationSec)
        }
        val body = httpGet("https://lyrics-api.boidu.dev/getLyrics?$params") ?: return null
        return runCatching {
            json.parseToJsonElement(body).jsonObject["ttml"]?.jsonPrimitive?.content?.takeIf { it.contains("<p") }
        }.getOrNull()
    }

    private fun fetchLyricsPlus(
        title: String,
        artist: String,
        album: String?,
        durationSec: Int,
    ): Pair<String?, List<LyricsTimingFixer.LyricLine>>? {
        val params = buildString {
            append("title=").append(enc(title))
            if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&album=").append(enc(album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val body = httpGet("https://lyricsplus.binimum.org/v2/lyrics/get?$params") ?: return null
        return runCatching {
            LyricsConverter.parseLyricsPlusJson(body).takeIf { it.second.isNotEmpty() }
        }.getOrNull()
    }

    private fun fetchNetEase(title: String, artist: String): Pair<Boolean, String>? {
        val kw = enc("$title $artist".trim())
        val search = httpGet("https://music.163.com/api/cloudsearch/pc?s=$kw&type=1&limit=3") ?: return null
        val songId = runCatching {
            json.parseToJsonElement(search).jsonObject["result"]?.jsonObject
                ?.get("songs")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("id")?.jsonPrimitive?.content
        }.getOrNull() ?: return null

        val resp = httpGet("https://music.163.com/api/song/lyric?id=$songId&lv=1&yv=1&tv=1") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(resp).jsonObject
            val yrc = root["yrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            if (yrc != null) return@runCatching true to yrc
            val lrc = root["lrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            lrc?.let { false to it }
        }.getOrNull()
    }

    private fun fetchKuGou(title: String, artist: String, durationSec: Int): Triple<Boolean, List<LyricsTimingFixer.LyricLine>, String?>? {
        val kw = enc("$artist - $title".trim(' ', '-'))
        val durMs = durationSec * 1000
        val search = httpGet("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=$kw&duration=$durMs")
            ?: return null
        val (id, key) = runCatching {
            val cand = json.parseToJsonElement(search).jsonObject["candidates"]?.jsonArray
                ?.firstOrNull()?.jsonObject ?: return@runCatching null
            val cid = cand["id"]?.jsonPrimitive?.content ?: return@runCatching null
            val akey = cand["accesskey"]?.jsonPrimitive?.content ?: return@runCatching null
            cid to akey
        }.getOrNull() ?: return null

        val krcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=krc&charset=utf8")
        if (krcResp != null) {
            val lines = runCatching {
                val b64 = json.parseToJsonElement(krcResp).jsonObject["content"]?.jsonPrimitive?.content
                    ?: return@runCatching emptyList()
                LyricsConverter.decodeKuGouKrc(Base64.getDecoder().decode(b64))
            }.getOrDefault(emptyList())
            if (lines.isNotEmpty()) return Triple(true, lines, null)
        }

        val lrcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8")
            ?: return null
        val lrc = runCatching {
            val b64 = json.parseToJsonElement(lrcResp).jsonObject["content"]?.jsonPrimitive?.content
                ?: return@runCatching null
            String(Base64.getDecoder().decode(b64), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        return Triple(false, emptyList(), lrc)
    }

    private fun fetchMusixmatch(title: String, artist: String, durationSec: Int): String? {
        val token = getOrRefreshMusixmatchToken() ?: return null
        val params = buildString {
            append("app_id=web-desktop-app-v1.0")
            append("&usertoken=").append(enc(token))
            append("&q_track=").append(enc(title))
            if (artist.isNotEmpty()) append("&q_artist=").append(enc(artist))
            if (durationSec > 0) append("&q_duration=").append(durationSec)
            append("&format=json")
        }
        val body = httpGet("https://apic-desktop.musixmatch.com/ws/1.1/macro.subtitles.get?$params") ?: return null
        return runCatching {
            val calls = json.parseToJsonElement(body).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("macro_calls")?.jsonObject ?: return@runCatching null
            calls["track.subtitles.get"]?.jsonObject
                ?.get("message")?.jsonObject?.get("body")?.jsonObject
                ?.get("subtitle_list")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("subtitle")?.jsonObject?.get("subtitle_body")?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun getOrRefreshMusixmatchToken(): String? {
        val now = System.currentTimeMillis()
        val cached = SmoothLyricsConfig.musixmatchUserToken
        if (cached.isNotBlank() && now < SmoothLyricsConfig.musixmatchTokenExpiryMs) {
            return cached
        }
        val resp = httpGet("https://apic-desktop.musixmatch.com/ws/1.1/token.get?app_id=web-desktop-app-v1.0")
            ?: return null
        val token = runCatching {
            json.parseToJsonElement(resp).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("user_token")?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "UpgradeOnlyUpgradeOnlyUpgradeOnlyUpgradeOnly" }
            ?: return null
        SmoothLyricsConfig.musixmatchUserToken = token
        SmoothLyricsConfig.musixmatchTokenExpiryMs = now + 50L * 60L * 1000L
        return token
    }

    private fun fetchSimpMusic(videoId: String?): String? {
        val vid = videoId?.takeIf { it.isNotBlank() } ?: return null
        val body = httpGet("https://api-lyrics.simpmusic.org/v1/${enc(vid)}") ?: return null
        return runCatching {
            json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("syncedLyrics")?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun fetchLrcLib(title: String, artist: String, album: String?, durationSec: Int): String? {
        val params = buildString {
            append("track_name=").append(enc(title))
            if (artist.isNotEmpty()) append("&artist_name=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&album_name=").append(enc(album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val body = httpGet("https://lrclib.net/api/get?$params") ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            obj["syncedLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: obj["plainLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val h = host
        val allHeaders = buildMap {
            put("User-Agent", h?.userAgent ?: "Mozilla/5.0 (Linux; Android 14) Mochy/10.3.0")
            put("Accept", "application/json, text/plain, */*")
            putAll(headers)
        }
        if (h != null) {
            val resp = h.http(HttpRequest(url = url, headers = allHeaders))
            if (resp.code !in 200..299) {
                h.log("HTTP ${resp.code} $url")
                return@runCatching null
            }
            resp.body.decodeToString()
        } else {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 5000
            for ((k, v) in allHeaders) conn.setRequestProperty(k, v)
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.bufferedReader().use { it.readText() }
        }
    }.getOrNull()

    private fun log(msg: String) {
        runCatching { host?.log("[SmoothLyrics] $msg") }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
