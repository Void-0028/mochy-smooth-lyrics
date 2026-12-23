package com.mochyy.mochymusic.module.smoothlyrics

import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.LyricsModule
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/**
 * Multi-source word/syllable-synced lyrics provider for Mochy.
 *
 * Queries all major community syllable/word-synced sources in priority order:
 * 1. YouLyPlus / LyricsPlus (multi-mirror: prjktla, vercel, atomix)
 * 2. BetterLyrics / Apple Music TTML (lyrics-api.boidu.dev)
 * 3. lrc.red (word-synced)
 * 4. Paxsenix (Apple Music / Musixmatch / Spotify word-synced)
 * 5. KuGou (word-synced / LRC)
 * 6. NetEase (word-synced YRC / LRC)
 * 7. SimpMusic (synced LRC)
 * 8. LrcLib (synced LRC)
 *
 * Every word-synced result runs through [LyricsTimingFixer] so stretched
 * trailing word timestamps never cause Mochy's default swell effect to
 * linger across pauses. Zero UI changes.
 */
class SmoothLyricsModule : LyricsModule, ModuleFields {
    override val info = ModuleInfo(
        id = "smooth-lyrics",
        name = "Smooth Lyrics (Fixed Timing)",
        description = "13-source word/syllable-synced lyrics with trailing word-timestamp clamping (zero UI changes).",
        version = "1.0.1",
        author = "Community",
        sourceUrl = "https://github.com/Void-0028/mochy-smooth-lyrics",
    )

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = "apple_music_media_user_token",
            label = "Apple Music Media-User-Token",
            kind = FieldKind.Text,
            hint = "Paste media-user-token cookie",
            description = "Optional. Enables direct official Apple Music syllable-synced TTML lyrics.",
        ),
        ModuleField(
            id = "apple_music_dev_token",
            label = "Apple Music Developer Token",
            kind = FieldKind.Text,
            hint = "Paste Apple Music JWT developer token",
            description = "Optional. Used together with Media-User-Token for direct Apple Music lyrics.",
        ),
        ModuleField(
            id = "spotify_sp_dc",
            label = "Spotify sp_dc Cookie",
            kind = FieldKind.Text,
            hint = "Paste sp_dc cookie (optional)",
            description = "Stored securely for future Spotify line-synced fallback.",
        ),
    )

    private val json = Json { ignoreUnknownKeys = true }

    private var host: ModuleHost? = null

    override fun attach(host: ModuleHost) {
        this.host = host
    }

    override fun onFields(values: Map<String, String>) {
        values["apple_music_media_user_token"]?.let { SmoothLyricsConfig.appleMusicMediaUserToken = it }
        values["apple_music_dev_token"]?.let { SmoothLyricsConfig.appleMusicDevToken = it }
        values["spotify_sp_dc"]?.let { SmoothLyricsConfig.spotifySpDc = it }
    }

    override suspend fun lyrics(track: TrackQuery): String? {
        val query = track
        val title = query.title.trim()
        val artist = query.artists.firstOrNull()?.trim().orEmpty()
        val album = query.album?.trim()
        val durationSec = query.durationMs?.div(1000L)?.toInt() ?: 0
        if (title.isEmpty()) return null

        val sources: List<() -> String?> = listOf(
            // Tier 1 / 2: Syllable & Word-synced sources
            { fetchAppleMusicDirect(title, artist, album) },
            { fetchYouLyPlus(title, artist, album, durationSec) },
            { fetchUnison(query.videoId, title, artist, album, durationSec) },
            { fetchBetterLyricsTtml(title, artist, album, durationSec) },
            { fetchAmllTtml(title, artist) },
            { fetchLrcRed(title, artist, album, durationSec) },
            { fetchPaxsenix(title, artist, album, durationSec) },
            { fetchMusixmatchDirect(title, artist, durationSec) },
            { fetchNetEase(title, artist) },
            { fetchKuGou(title, artist, durationSec) },
            { fetchQqMusic(title, artist) },
            // Tier 3 / 4: Line-synced & Plain fallbacks
            { fetchSimpMusic(query.videoId, title, artist, durationSec) },
            { fetchLrcLib(title, artist, album, durationSec) },
        )

        var bestWord: String? = null
        var bestLine: String? = null
        var bestPlain: String? = null

        for (source in sources) {
            val raw = runCatching { source() }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
            val normalized = normalize(raw)
            when (classifySync(normalized)) {
                SyncTier.SYLLABLE -> return normalized
                SyncTier.WORD -> if (bestWord == null) bestWord = normalized
                SyncTier.LINE -> if (bestLine == null) bestLine = normalized
                SyncTier.PLAIN -> if (bestPlain == null) bestPlain = normalized
            }
        }
        return bestWord ?: bestLine ?: bestPlain
    }

    private enum class SyncTier { SYLLABLE, WORD, LINE, PLAIN }

    private fun classifySync(text: String): SyncTier = when {
        text.startsWith("<") && text.contains("<span") -> SyncTier.SYLLABLE
        Regex("""<\d+:\d+(?:\.\d+)?>""").containsMatchIn(text) -> SyncTier.WORD
        Regex("""^\[\d+:\d+(?:\.\d+)?\]""", RegexOption.MULTILINE).containsMatchIn(text) -> SyncTier.LINE
        else -> SyncTier.PLAIN
    }

    private fun normalize(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("<") && trimmed.contains("<span") ->
                LyricsTimingFixer.fixTtml(trimmed)
            Regex("""<\d+:\d+(?:\.\d+)?>""").containsMatchIn(trimmed) ->
                LyricsTimingFixer.fixEnhancedLrc(trimmed)
            else -> trimmed
        }
    }

    // 0. Apple Music Direct (official syllable-synced TTML, requires stored tokens)
    private fun fetchAppleMusicDirect(
        title: String,
        artist: String,
        album: String?,
    ): String? {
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
            val root = json.parseToJsonElement(search).jsonObject
            root["results"]?.jsonObject?.get("songs")?.jsonObject
                ?.get("data")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("id")?.jsonPrimitive?.content
        }.getOrNull() ?: return null

        val lyricResp = httpGet(
            "https://amp-api.music.apple.com/v1/catalog/us/songs/$songId/syllable-lyrics",
            headers,
        ) ?: return null
        return runCatching {
            val root = json.parseToJsonElement(lyricResp).jsonObject
            root["data"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("attributes")?.jsonObject?.get("ttml")?.jsonPrimitive?.content
                ?.takeIf { it.contains("<span") }
        }.getOrNull()
    }

    // 4b. Musixmatch Direct (auto-fetches and caches anonymous usertoken)
    private fun fetchMusixmatchDirect(
        title: String,
        artist: String,
        durationSec: Int,
    ): String? {
        val token = getOrRefreshMusixmatchToken() ?: return null
        val params = buildString {
            append("app_id=web-desktop-app-v1.0")
            append("&usertoken=").append(enc(token))
            append("&q_track=").append(enc(title))
            if (artist.isNotEmpty()) append("&q_artist=").append(enc(artist))
            if (durationSec > 0) append("&q_duration=").append(durationSec)
            append("&format=json")
        }
        val body = httpGet("https://apic-desktop.musixmatch.com/ws/1.1/macro.subtitles.get?$params")
            ?: return null
        return runCatching {
            val calls = json.parseToJsonElement(body).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("macro_calls")?.jsonObject ?: return@runCatching null
            val subtitleBody = calls["track.subtitles.get"]?.jsonObject
                ?.get("message")?.jsonObject?.get("body")?.jsonObject
                ?.get("subtitle_list")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("subtitle")?.jsonObject?.get("subtitle_body")?.jsonPrimitive?.content
            subtitleBody?.takeIf { it.isNotBlank() }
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
        SmoothLyricsConfig.musixmatchTokenExpiryMs = now + 50L * 60L * 1000L // 50 minutes
        return token
    }

    // 1. YouLyPlus / LyricsPlus (multi-mirror)
    private fun fetchYouLyPlus(
        title: String,
        artist: String,
        album: String?,
        durationSec: Int,
    ): String? {
        val endpoints = listOf(
            "https://lyricsplus.prjktla.workers.dev/v2/lyrics/get",
            "https://lyricsplus-seven.vercel.app/v2/lyrics/get",
            "https://lyricsplus.atomix.one/v2/lyrics/get",
        )
        val params = buildString {
            append("title=").append(enc(title))
            if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&album=").append(enc(album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        for (base in endpoints) {
            val body = httpGet("$base?$params") ?: continue
            val lrc = runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                val lyricsArr = root["lyrics"]?.jsonArray ?: return@runCatching null
                buildString {
                    for (el in lyricsArr) {
                        val obj = el.jsonObject
                        val lineTimeMs = obj["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: continue
                        append(fmtBracket(lineTimeMs / 1000.0))
                        val syllabus = obj["syllabus"]?.jsonArray
                        if (!syllabus.isNullOrEmpty()) {
                            for (s in syllabus) {
                                val so = s.jsonObject
                                val sTime = so["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: lineTimeMs
                                val sDur = so["duration"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 300.0
                                val sText = so["text"]?.jsonPrimitive?.content.orEmpty()
                                append(fmtAngle(sTime / 1000.0))
                                append(sText)
                                append(fmtAngle((sTime + sDur) / 1000.0))
                                if (!sText.endsWith(" ")) append(" ")
                            }
                            appendLine()
                        } else {
                            appendLine(obj["text"]?.jsonPrimitive?.content.orEmpty())
                        }
                    }
                }.trim()
            }.getOrNull()
            if (!lrc.isNullOrBlank()) return lrc
        }
        return null
    }

    // 1b. Unison by BetterLyrics (community-curated TTML/LRC)
    private fun fetchUnison(
        videoId: String?,
        title: String,
        artist: String,
        album: String?,
        durationSec: Int,
    ): String? {
        if (!videoId.isNullOrBlank()) {
            val byId = httpGet("https://unison.betterlyrics.org/api/lyrics?videoId=${enc(videoId)}")
            if (byId != null) {
                val parsed = runCatching {
                    val obj = json.parseToJsonElement(byId).jsonObject
                    obj["ttml"]?.jsonPrimitive?.content
                        ?: obj["lyrics"]?.jsonPrimitive?.content
                        ?: obj["syncedLyrics"]?.jsonPrimitive?.content
                }.getOrNull()
                if (!parsed.isNullOrBlank()) return parsed
            }
        }
        val params = buildString {
            append("title=").append(enc(title))
            if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&album=").append(enc(album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val body = httpGet("https://unison.betterlyrics.org/api/lyrics?$params") ?: return null
        return runCatching {
            if (body.trimStart().startsWith("<")) return@runCatching body
            val obj = json.parseToJsonElement(body).jsonObject
            obj["ttml"]?.jsonPrimitive?.content
                ?: obj["lyrics"]?.jsonPrimitive?.content
                ?: obj["syncedLyrics"]?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    // 2. BetterLyrics / Apple Music TTML
    private fun fetchBetterLyricsTtml(
        title: String,
        artist: String,
        album: String?,
        durationSec: Int,
    ): String? {
        val params = buildString {
            append("s=").append(enc(title))
            if (artist.isNotEmpty()) append("&a=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&al=").append(enc(album))
            if (durationSec > 0) append("&d=").append(durationSec)
        }
        val body = httpGet("https://lyrics-api.boidu.dev/getLyrics?$params") ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            obj["ttml"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // 2b. AMLL TTML DB (community Apple Music-like syllable-synced TTML)
    private fun fetchAmllTtml(title: String, artist: String): String? {
        val q = enc("$title $artist".trim())
        val resp = httpGet(
            "https://api.github.com/search/code?q=${q}+repo:Steve-xmh/amll-ttml-db+extension:ttml&per_page=1",
        ) ?: return null
        val path = runCatching {
            val root = json.parseToJsonElement(resp).jsonObject
            root["items"]?.jsonArray?.firstOrNull()?.jsonObject?.get("path")?.jsonPrimitive?.content
        }.getOrNull() ?: return null
        return httpGet("https://raw.githubusercontent.com/Steve-xmh/amll-ttml-db/main/$path")
            ?.takeIf { it.contains("<span") }
    }

    // 3. lrc.red (TTML / enhanced LRC)
    private fun fetchLrcRed(
        title: String,
        artist: String,
        album: String?,
        durationSec: Int,
    ): String? {
        val params = buildString {
            append("title=").append(enc(title))
            if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&album=").append(enc(album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val body = httpGet("https://lrc.red/api/lyrics?$params") ?: return null
        return runCatching {
            if (body.trimStart().startsWith("<")) return@runCatching body
            val obj = json.parseToJsonElement(body).jsonObject
            obj["ttml"]?.jsonPrimitive?.content
                ?: obj["lyrics"]?.jsonPrimitive?.content
                ?: obj["syncedLyrics"]?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    // 4. Paxsenix (Apple Music / Musixmatch / Spotify word-synced)
    private fun fetchPaxsenix(
        title: String,
        artist: String,
        album: String?,
        durationSec: Int,
    ): String? {
        val params = buildString {
            append("t=").append(enc(title))
            if (artist.isNotEmpty()) append("&a=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&al=").append(enc(album))
            if (durationSec > 0) append("&d=").append(durationSec)
        }
        val body = httpGet("https://lyrics.paxsenix.org/lyrics/apple-music?$params") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            root["ttmlContent"]?.jsonPrimitive?.content
                ?: root["elrc"]?.jsonPrimitive?.content
                ?: root["lyrics"]?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    // 5. KuGou (synced LRC fallback)
    private fun fetchKuGou(title: String, artist: String, durationSec: Int): String? {
        val kw = enc("$artist - $title".trim(' ', '-'))
        val durMs = durationSec * 1000
        val search = httpGet("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=$kw&duration=$durMs")
            ?: return null
        val (id, key) = runCatching {
            val root = json.parseToJsonElement(search).jsonObject
            val cand = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@runCatching null
            val cid = cand["id"]?.jsonPrimitive?.content ?: return@runCatching null
            val akey = cand["accesskey"]?.jsonPrimitive?.content ?: return@runCatching null
            cid to akey
        }.getOrNull() ?: return null

        // Prefer KRC (syllable/word-synced via XOR + zlib) then fall back to LRC
        val krcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=krc&charset=utf8")
        if (krcResp != null) {
            val decoded = runCatching {
                val b64 = json.parseToJsonElement(krcResp).jsonObject["content"]?.jsonPrimitive?.content
                    ?: return@runCatching null
                decodeKuGouKrc(java.util.Base64.getDecoder().decode(b64))
            }.getOrNull()
            if (!decoded.isNullOrBlank()) return decoded
        }

        val dl = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8")
            ?: return null
        return runCatching {
            val b64 = json.parseToJsonElement(dl).jsonObject["content"]?.jsonPrimitive?.content
                ?: return@runCatching null
            String(java.util.Base64.getDecoder().decode(b64), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // Decodes KuGou KRC (4-byte header + 16-byte XOR key + zlib deflate) into enhanced LRC
    private fun decodeKuGouKrc(raw: ByteArray): String? {
        if (raw.size <= 4) return null
        val key = byteArrayOf(
            0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
            0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69,
        )
        val xored = ByteArray(raw.size - 4) { i ->
            (raw[i + 4].toInt() xor key[i % key.size].toInt()).toByte()
        }
        val inflater = java.util.zip.Inflater()
        inflater.setInput(xored)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n == 0) break
            out.write(buf, 0, n)
        }
        inflater.end()
        val text = out.toString("UTF-8")
        val lineRegex = Regex("""^\[(\d+),(\d+)\](.*)$""")
        val wordRegex = Regex("""<(\d+),(\d+),\d+>([^<]*)""")
        return buildString {
            for (rawLine in text.lines()) {
                val lm = lineRegex.matchEntire(rawLine.trim()) ?: continue
                val lineStartMs = lm.groupValues[1].toDoubleOrNull() ?: continue
                val words = wordRegex.findAll(lm.groupValues[3]).toList()
                if (words.isEmpty()) continue
                append(fmtBracket(lineStartMs / 1000.0))
                for (wm in words) {
                    val wRelStartMs = wm.groupValues[1].toDoubleOrNull() ?: 0.0
                    val wDurMs = wm.groupValues[2].toDoubleOrNull() ?: 250.0
                    val wStartMs = lineStartMs + wRelStartMs
                    val wText = wm.groupValues[3]
                    append(fmtAngle(wStartMs / 1000.0))
                    append(wText)
                    append(fmtAngle((wStartMs + wDurMs) / 1000.0))
                    if (!wText.endsWith(" ")) append(" ")
                }
                appendLine()
            }
        }.trim().takeIf { it.isNotBlank() }
    }

    // 6. NetEase (LRC / YRC)
    private fun fetchNetEase(title: String, artist: String): String? {
        val q = enc("$title $artist".trim())
        val search = httpGet("https://music.163.com/api/search/get/web?type=1&limit=3&s=$q") ?: return null
        val songId = runCatching {
            val root = json.parseToJsonElement(search).jsonObject
            root["result"]?.jsonObject?.get("songs")?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
        }.getOrNull() ?: return null

        val lrcResp = httpGet("https://music.163.com/api/song/lyric?id=$songId&lv=1&yv=1") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(lrcResp).jsonObject
            // Prefer word/syllable-synced YRC when available
            val yrc = root["yrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content
            if (!yrc.isNullOrBlank()) {
                val converted = parseNetEaseYrc(yrc)
                if (converted.isNotBlank()) return@runCatching converted
            }
            root["lrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // Converts NetEase YRC `[lineStart,lineDur](wordStart,wordDur,0)word...` to enhanced LRC
    private fun parseNetEaseYrc(yrc: String): String {
        val lineRegex = Regex("""^\[(\d+),(\d+)\](.*)$""")
        val wordRegex = Regex("""\((\d+),(\d+),\d+\)([^(]*)""")
        return buildString {
            for (raw in yrc.lines()) {
                val trimmed = raw.trim()
                val lm = lineRegex.matchEntire(trimmed) ?: continue
                val lineStartMs = lm.groupValues[1].toDoubleOrNull() ?: continue
                val words = wordRegex.findAll(lm.groupValues[3]).toList()
                if (words.isEmpty()) continue
                append(fmtBracket(lineStartMs / 1000.0))
                for (wm in words) {
                    val wStartMs = wm.groupValues[1].toDoubleOrNull() ?: lineStartMs
                    val wDurMs = wm.groupValues[2].toDoubleOrNull() ?: 250.0
                    val wText = wm.groupValues[3]
                    append(fmtAngle(wStartMs / 1000.0))
                    append(wText)
                    append(fmtAngle((wStartMs + wDurMs) / 1000.0))
                    if (!wText.endsWith(" ")) append(" ")
                }
                appendLine()
            }
        }.trim()
    }

    // 6b. QQ Music (synced LRC)
    private fun fetchQqMusic(title: String, artist: String): String? {
        val kw = enc("$title $artist".trim())
        val search = httpGet("https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=$kw&p=1&n=3&format=json")
            ?: return null
        val songMid = runCatching {
            val root = json.parseToJsonElement(search).jsonObject
            root["data"]?.jsonObject?.get("song")?.jsonObject?.get("list")?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("songmid")?.jsonPrimitive?.content
        }.getOrNull() ?: return null

        val lrcResp = httpGet(
            "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$songMid&format=json&nobase64=1",
        ) ?: return null
        return runCatching {
            val root = json.parseToJsonElement(lrcResp).jsonObject
            root["lyric"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // 7. SimpMusic
    private fun fetchSimpMusic(
        videoId: String?,
        title: String,
        artist: String,
        durationSec: Int,
    ): String? {
        if (!videoId.isNullOrBlank()) {
            val byId = httpGet("https://api-lyrics.simpmusic.org/v1/$videoId")
            if (byId != null) {
                val synced = runCatching {
                    val arr = json.parseToJsonElement(byId).jsonObject["data"]?.jsonArray
                    arr?.firstOrNull()?.jsonObject?.get("syncedLyrics")?.jsonPrimitive?.content
                }.getOrNull()
                if (!synced.isNullOrBlank()) return synced
            }
        }
        val params = buildString {
            append("title=").append(enc(title))
            if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val body = httpGet("https://api-lyrics.simpmusic.org/v1/search?$params") ?: return null
        return runCatching {
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
            arr?.firstOrNull()?.jsonObject?.get("syncedLyrics")?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    // 8. LrcLib
    private fun fetchLrcLib(
        title: String,
        artist: String,
        album: String?,
        durationSec: Int,
    ): String? {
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
            put("User-Agent", h?.userAgent ?: "MochySmoothLyrics/1.0")
            putAll(headers)
        }
        if (h != null) {
            val resp = h.http(HttpRequest(url = url, headers = allHeaders))
            if (resp.code !in 200..299) return@runCatching null
            resp.body.decodeToString()
        } else {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 7000
            for ((k, v) in allHeaders) conn.setRequestProperty(k, v)
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.bufferedReader().use { it.readText() }
        }
    }.getOrNull()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun fmtBracket(sec: Double): String {
        val m = (sec / 60).toInt()
        val s = sec - m * 60
        return "[%02d:%05.2f]".format(java.util.Locale.US, m, s)
    }

    private fun fmtAngle(sec: Double): String {
        val m = (sec / 60).toInt()
        val s = sec - m * 60
        return "<%02d:%05.2f>".format(java.util.Locale.US, m, s)
    }
}
