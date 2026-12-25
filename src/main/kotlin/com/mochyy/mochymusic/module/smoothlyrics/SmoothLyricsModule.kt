package com.mochyy.mochymusic.module.smoothlyrics

import com.mochyy.mochymusic.module.CatalogTrack
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.LyricsModule
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.MultiLyricsModule
import com.mochyy.mochymusic.module.StreamOption
import com.mochyy.mochymusic.module.TrackMatcher
import com.mochyy.mochymusic.module.TrackQuery
import com.mochyy.mochymusic.module.catalog.LyricsProviderDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import kotlin.math.abs

/**
 * Smooth Lyrics v3.0.0 — MultiLyricsModule exposing 9 individual lyrics
 * providers directly in Mochy's native Lyrics Provider list.
 *
 * - Parallel fetching, dynamic "Best lyrics win", "Your order decides",
 *   enable/disable per source, and manual swapping ALL work natively again.
 * - Uses Mochy's own TrackMatcher (title/artist/album/duration/version scoring)
 *   to reject wrong songs, covers, remixes, and live versions.
 * - Emits Mochy's exact pipe-delimited format (<word:start:end|...>) so
 *   LyricsUtils preserves real word end times instead of stretching the last
 *   word to nextLineStartTime (LyricsUtils.kt:630).
 * - Uses only live-verified endpoints + Mochy's persistent host.storage.
 */
class SmoothLyricsModule : MultiLyricsModule, LyricsModule, ModuleFields {
    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Lyrics)

    override val info = ModuleInfo(
        id = "smooth-lyrics",
        name = "Smooth Lyrics (Multi-Source)",
        description = "9 individual word/syllable-synced providers with TrackMatcher scoring and fixed trailing word end times.",
        version = "3.0.2",
        author = "Community",
        sourceUrl = "https://github.com/Void-0028/mochy-smooth-lyrics",
    )

    override val lyricsProviders: List<LyricsProviderDescriptor> = listOf(
        LyricsProviderDescriptor(
            id = ID_APPLE_DIRECT,
            displayName = "Apple Music Direct (Fixed)",
            defaultOrder = 10,
            projectName = "Apple Music",
            websiteUrl = "https://music.apple.com",
        ),
        LyricsProviderDescriptor(
            id = ID_UNISON,
            displayName = "Unison (Fixed)",
            defaultOrder = 20,
            projectName = "Unison by BetterLyrics",
            websiteUrl = "https://unison.betterlyrics.org",
        ),
        LyricsProviderDescriptor(
            id = ID_BETTERLYRICS,
            displayName = "BetterLyrics TTML (Fixed)",
            defaultOrder = 30,
            projectName = "BetterLyrics",
            websiteUrl = "https://better-lyrics.boidu.dev",
        ),
        LyricsProviderDescriptor(
            id = ID_LYRICSPLUS,
            displayName = "LyricsPlus / lrc.red (Fixed)",
            defaultOrder = 40,
            projectName = "LyricsPlus",
            websiteUrl = "https://github.com/ibratabian17/LyricsPlus",
        ),
        LyricsProviderDescriptor(
            id = ID_NETEASE,
            displayName = "NetEase YRC (Fixed)",
            defaultOrder = 50,
            projectName = "NetEase Cloud Music",
            websiteUrl = "https://music.163.com",
        ),
        LyricsProviderDescriptor(
            id = ID_KUGOU,
            displayName = "KuGou KRC (Fixed)",
            defaultOrder = 60,
            projectName = "KuGou",
            websiteUrl = "https://www.kugou.com",
        ),
        LyricsProviderDescriptor(
            id = ID_MUSIXMATCH,
            displayName = "Musixmatch (Fixed)",
            defaultOrder = 70,
            projectName = "Musixmatch",
            websiteUrl = "https://www.musixmatch.com",
        ),
        LyricsProviderDescriptor(
            id = ID_SIMPMUSIC,
            displayName = "SimpMusic (Fixed)",
            defaultOrder = 80,
            projectName = "SimpMusic",
            websiteUrl = "https://github.com/maxrave-dev/SimpMusic",
        ),
        LyricsProviderDescriptor(
            id = ID_LRCLIB,
            displayName = "LrcLib (Fixed)",
            defaultOrder = 90,
            projectName = "LRCLIB",
            websiteUrl = "https://lrclib.net",
        ),
    )

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = "timing_mode",
            label = "Trailing Word Timing",
            kind = FieldKind.Select,
            default = "balanced",
            description = "Applied to every word/syllable-synced source in this pack.",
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
            description = "Enables Apple Music Direct (Fixed).",
        ),
        ModuleField(
            id = "apple_music_dev_token",
            label = "Apple Music Developer Token",
            kind = FieldKind.Text,
            hint = "Optional Apple Music JWT",
            description = "Used together with Media-User-Token for Apple Music Direct (Fixed).",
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

    /**
     * Used by Mochy's "Test the module" runner (ModuleSide.kt:148 calls LyricsModule.lyrics).
     * Tries the verified providers in priority order so testing always shows real results.
     */
    override suspend fun lyrics(track: TrackQuery): String? {
        val order = listOf(
            ID_APPLE_DIRECT,
            ID_UNISON,
            ID_LYRICSPLUS,
            ID_BETTERLYRICS,
            ID_NETEASE,
            ID_KUGOU,
            ID_MUSIXMATCH,
            ID_SIMPMUSIC,
            ID_LRCLIB,
        )
        var bestLine: String? = null
        for (id in order) {
            val res = runCatching { lyricsFrom(id, track) }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
            log("lyrics($id) HIT (${res.length} chars)")
            if (res.contains("|") && res.contains("<")) return res
            if (bestLine == null) bestLine = res
        }
        return bestLine
    }

    override suspend fun lyricsFrom(providerId: String, track: TrackQuery): String? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null
        val cleaned = cleanTrackTitle(rawTitle)
        val cleanTrack = if (cleaned != rawTitle && cleaned.isNotEmpty()) {
            TrackQuery(
                title = cleaned,
                artists = track.artists,
                album = track.album,
                durationMs = track.durationMs,
                isrc = track.isrc,
                videoId = track.videoId,
            )
        } else {
            track
        }
        val mode = LyricsTimingFixer.TimingMode.fromId(SmoothLyricsConfig.timingMode)
        val preserveAgents = SmoothLyricsConfig.preserveAgents

        return when (providerId) {
            ID_APPLE_DIRECT -> fetchAppleMusicDirect(cleanTrack)?.let { formatTtml(it, mode, preserveAgents) }
            ID_UNISON -> fetchUnison(track)?.let { (credit, raw) ->
                formatAny(raw, mode, preserveAgents, listOfNotNull(credit))
            }
            ID_BETTERLYRICS -> fetchBetterLyricsTtml(cleanTrack)?.let { formatTtml(it, mode, preserveAgents) }
            ID_LYRICSPLUS -> (fetchLyricsPlus(track) ?: fetchLyricsPlus(cleanTrack))?.let { lines ->
                LyricsTimingFixer.toMochyFormat(lines, mode, preserveAgents).takeIf { it.isNotBlank() }
            }
            ID_NETEASE -> fetchNetEase(cleanTrack)?.let { (isYrc, payload) ->
                if (isYrc) {
                    val lines = LyricsConverter.parseNetEaseYrc(payload)
                    LyricsTimingFixer.toMochyFormat(lines, mode, preserveAgents).takeIf { it.isNotBlank() }
                } else {
                    formatAny(payload, mode, preserveAgents)
                }
            }
            ID_KUGOU -> fetchKuGou(cleanTrack)?.let { (lines, rawLrc) ->
                when {
                    lines.isNotEmpty() -> LyricsTimingFixer.toMochyFormat(lines, mode, preserveAgents).takeIf { it.isNotBlank() }
                    !rawLrc.isNullOrBlank() -> formatAny(rawLrc, mode, preserveAgents)
                    else -> null
                }
            }
            ID_MUSIXMATCH -> fetchMusixmatch(cleanTrack)?.let { formatAny(it, mode, preserveAgents) }
            ID_SIMPMUSIC -> fetchSimpMusic(track)?.let { formatAny(it, mode, preserveAgents) }
            ID_LRCLIB -> (fetchLrcLib(track) ?: fetchLrcLib(cleanTrack))?.let { formatAny(it, mode, preserveAgents) }
            else -> null
        }
    }

    /** Strips soundtrack/release suffixes like `(From "Guru")`, `[Official Video]`, `- Single`. */
    private fun cleanTrackTitle(title: String): String = title
        .replace(Regex("""\s*[(\[]\s*(?:from|feat\.?|ft\.?|featuring|original motion picture|soundtrack|official|lyric|audio|video)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*-\s*(?:from\s+".*"|single|remaster(?:ed)?(?:\s+\d{4})?)\s*$""", RegexOption.IGNORE_CASE), "")
        .trim()
        .ifEmpty { title.trim() }

    private fun formatTtml(
        ttml: String,
        mode: LyricsTimingFixer.TimingMode,
        preserveAgents: Boolean,
        headers: List<String> = emptyList(),
    ): String? {
        val lines = LyricsConverter.parseTtml(ttml)
        if (lines.isEmpty()) return null
        return LyricsTimingFixer.toMochyFormat(lines, mode, preserveAgents, headers).takeIf { it.isNotBlank() }
    }

    private fun formatAny(
        raw: String,
        mode: LyricsTimingFixer.TimingMode,
        preserveAgents: Boolean,
        headers: List<String> = emptyList(),
    ): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.contains("<p", ignoreCase = true) && trimmed.contains("begin=", ignoreCase = true)) {
            return formatTtml(trimmed, mode, preserveAgents, headers)
        }
        if (Regex("""<\d{1,2}:\d{2}\.\d{2,3}>""").containsMatchIn(trimmed)) {
            val lines = LyricsConverter.parseEnhancedLrc(trimmed)
            if (lines.isNotEmpty()) {
                return LyricsTimingFixer.toMochyFormat(lines, mode, preserveAgents, headers).takeIf { it.isNotBlank() }
            }
        }
        if (headers.isEmpty()) return trimmed
        return (headers + trimmed).joinToString("\n")
    }

    private fun fetchAppleMusicDirect(track: TrackQuery): String? {
        val devToken = SmoothLyricsConfig.appleMusicDevToken
        val mediaUserToken = SmoothLyricsConfig.appleMusicMediaUserToken
        if (devToken.isBlank() || mediaUserToken.isBlank()) return null

        val artist = track.artists.firstOrNull().orEmpty()
        val term = enc(listOfNotNull(track.title, artist.takeIf { it.isNotBlank() }).joinToString(" "))
        val headers = mapOf(
            "Authorization" to "Bearer $devToken",
            "Media-User-Token" to mediaUserToken,
            "Origin" to "https://music.apple.com",
        )
        val search = httpGet("https://amp-api.music.apple.com/v1/catalog/us/search?term=$term&types=songs&limit=5", headers)
            ?: return null
        val candidates = runCatching {
            val arr = json.parseToJsonElement(search).jsonObject["results"]?.jsonObject
                ?.get("songs")?.jsonObject?.get("data")?.jsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val attrs = obj["attributes"]?.jsonObject ?: return@mapNotNull null
                CatalogTrack(
                    id = id,
                    title = attrs["name"]?.jsonPrimitive?.content.orEmpty(),
                    artist = attrs["artistName"]?.jsonPrimitive?.content.orEmpty(),
                    album = attrs["albumName"]?.jsonPrimitive?.content,
                    durationMs = attrs["durationInMillis"]?.jsonPrimitive?.content?.toLongOrNull(),
                    isrc = attrs["isrc"]?.jsonPrimitive?.content,
                )
            }
        }.getOrDefault(emptyList())

        val matched = TrackMatcher.best(track, candidates)?.track ?: return null
        val resp = httpGet("https://amp-api.music.apple.com/v1/catalog/us/songs/${matched.id}/syllable-lyrics", headers)
            ?: return null
        return runCatching {
            json.parseToJsonElement(resp).jsonObject["data"]?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("attributes")?.jsonObject
                ?.get("ttml")?.jsonPrimitive?.content?.takeIf { it.contains("<p") }
        }.getOrNull()
    }

    private fun fetchUnison(track: TrackQuery): Pair<String?, String>? {
        val vid = track.videoId?.takeIf { it.isNotBlank() } ?: return null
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

    private fun fetchBetterLyricsTtml(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        val params = buildString {
            append("s=").append(enc(track.title))
            if (artist.isNotEmpty()) append("&a=").append(enc(artist))
            if (!track.album.isNullOrBlank()) append("&al=").append(enc(track.album!!))
            if (durationSec > 0) append("&d=").append(durationSec)
        }
        val body = httpGet("https://lyrics-api.boidu.dev/getLyrics?$params") ?: return null
        return runCatching {
            json.parseToJsonElement(body).jsonObject["ttml"]?.jsonPrimitive?.content?.takeIf { it.contains("<p") }
        }.getOrNull()
    }

    private fun fetchLyricsPlus(track: TrackQuery): List<LyricsTimingFixer.LyricLine>? {
        val artist = track.artists.firstOrNull().orEmpty()
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        val params = buildString {
            append("title=").append(enc(track.title))
            if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
            if (!track.album.isNullOrBlank()) append("&album=").append(enc(track.album!!))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val body = httpGet("https://lyricsplus.binimum.org/v2/lyrics/get?$params") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            // Guard against wrong-track matches when metadata is returned
            val meta = root["metadata"]?.jsonObject
            val metaTitle = meta?.get("title")?.jsonPrimitive?.content
            val metaArtist = meta?.get("artist")?.jsonPrimitive?.content
            if (!metaTitle.isNullOrBlank() && !metaArtist.isNullOrBlank()) {
                val cand = CatalogTrack(
                    id = "lp",
                    title = metaTitle,
                    artist = metaArtist,
                    album = meta["album"]?.jsonPrimitive?.content,
                    durationMs = parseClockDurationMs(meta["totalDuration"]?.jsonPrimitive?.content),
                )
                if (TrackMatcher.score(track, cand) < 0.50f) {
                    log("LyricsPlus rejected mismatch: '$metaTitle' by '$metaArtist'")
                    return@runCatching null
                }
            }
            LyricsConverter.parseLyricsPlusJson(body).second.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun fetchNetEase(track: TrackQuery): Pair<Boolean, String>? {
        val artist = track.artists.firstOrNull().orEmpty()
        val kw = enc("${track.title} $artist".trim())
        val search = httpGet("https://music.163.com/api/cloudsearch/pc?s=$kw&type=1&limit=5") ?: return null
        val candidates = runCatching {
            val songs = json.parseToJsonElement(search).jsonObject["result"]?.jsonObject
                ?.get("songs")?.jsonArray ?: return@runCatching emptyList()
            songs.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                val artists = obj["ar"]?.jsonArray?.mapNotNull {
                    it.jsonObject["name"]?.jsonPrimitive?.content
                }?.joinToString(", ").orEmpty()
                val album = obj["al"]?.jsonObject?.get("name")?.jsonPrimitive?.content
                val durMs = obj["dt"]?.jsonPrimitive?.content?.toLongOrNull()
                CatalogTrack(id, name, artists, album, durMs)
            }
        }.getOrDefault(emptyList())

        val matched = TrackMatcher.best(track, candidates)?.track ?: return null
        val resp = httpGet("https://music.163.com/api/song/lyric?id=${matched.id}&lv=1&yv=1&tv=1") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(resp).jsonObject
            val yrc = root["yrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            if (yrc != null) return@runCatching true to yrc
            val lrc = root["lrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            lrc?.let { false to it }
        }.getOrNull()
    }

    private fun fetchKuGou(track: TrackQuery): Pair<List<LyricsTimingFixer.LyricLine>, String?>? {
        val artist = track.artists.firstOrNull().orEmpty()
        val durMs = track.durationMs ?: 0L
        val kw = enc("$artist - ${track.title}".trim(' ', '-'))
        val search = httpGet("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=$kw&duration=$durMs")
            ?: return null
        val candidateList = runCatching {
            val arr = json.parseToJsonElement(search).jsonObject["candidates"]?.jsonArray ?: return@runCatching emptyList()
            arr.take(5).mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val key = obj["accesskey"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val song = obj["song"]?.jsonPrimitive?.content.orEmpty()
                val singer = obj["singer"]?.jsonPrimitive?.content.orEmpty()
                val cDur = obj["duration"]?.jsonPrimitive?.content?.toLongOrNull()
                CatalogTrack("$id|$key", song, singer, durationMs = cDur)
            }
        }.getOrDefault(emptyList())

        val matched = TrackMatcher.best(track, candidateList)?.track ?: return null
        val (id, key) = matched.id.split('|', limit = 2).takeIf { it.size == 2 } ?: return null

        val krcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=krc&charset=utf8")
        if (krcResp != null) {
            val lines = runCatching {
                val b64 = json.parseToJsonElement(krcResp).jsonObject["content"]?.jsonPrimitive?.content
                    ?: return@runCatching emptyList()
                LyricsConverter.decodeKuGouKrc(Base64.getDecoder().decode(b64))
            }.getOrDefault(emptyList())
            if (lines.isNotEmpty()) return lines to null
        }

        val lrcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8")
            ?: return null
        val lrc = runCatching {
            val b64 = json.parseToJsonElement(lrcResp).jsonObject["content"]?.jsonPrimitive?.content
                ?: return@runCatching null
            String(Base64.getDecoder().decode(b64), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        return emptyList<LyricsTimingFixer.LyricLine>() to lrc
    }

    private fun fetchMusixmatch(track: TrackQuery): String? {
        val token = getOrRefreshMusixmatchToken() ?: return null
        val artist = track.artists.firstOrNull().orEmpty()
        val searchParams = buildString {
            append("app_id=web-desktop-app-v1.0")
            append("&usertoken=").append(enc(token))
            append("&q_track=").append(enc(track.title))
            if (artist.isNotEmpty()) append("&q_artist=").append(enc(artist))
            append("&page_size=5&s_track_rating=desc&format=json")
        }
        val searchBody = httpGet("https://apic-desktop.musixmatch.com/ws/1.1/track.search?$searchParams") ?: return null
        val candidates = runCatching {
            val list = json.parseToJsonElement(searchBody).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("track_list")?.jsonArray ?: return@runCatching emptyList()
            list.mapNotNull { el ->
                val t = el.jsonObject["track"]?.jsonObject ?: return@mapNotNull null
                val tid = t["track_id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val name = t["track_name"]?.jsonPrimitive?.content.orEmpty()
                val art = t["artist_name"]?.jsonPrimitive?.content.orEmpty()
                val alb = t["album_name"]?.jsonPrimitive?.content
                val lenSec = t["track_length"]?.jsonPrimitive?.content?.toLongOrNull()
                CatalogTrack(tid, name, art, alb, lenSec?.times(1000L))
            }
        }.getOrDefault(emptyList())

        val matched = TrackMatcher.best(track, candidates)?.track ?: return null
        val subParams = "app_id=web-desktop-app-v1.0&usertoken=${enc(token)}&track_id=${matched.id}&subtitle_format=lrc&format=json"
        val subBody = httpGet("https://apic-desktop.musixmatch.com/ws/1.1/track.subtitle.get?$subParams") ?: return null
        return runCatching {
            json.parseToJsonElement(subBody).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("subtitle")?.jsonObject
                ?.get("subtitle_body")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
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

    private fun fetchSimpMusic(track: TrackQuery): String? {
        val vid = track.videoId?.takeIf { it.isNotBlank() } ?: return null
        val body = httpGet("https://api-lyrics.simpmusic.org/v1/${enc(vid)}") ?: return null
        return runCatching {
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return@runCatching null
            arr.firstOrNull()?.jsonObject?.get("syncedLyrics")?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun fetchLrcLib(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        val params = buildString {
            append("track_name=").append(enc(track.title))
            if (artist.isNotEmpty()) append("&artist_name=").append(enc(artist))
            if (!track.album.isNullOrBlank()) append("&album_name=").append(enc(track.album!!))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val body = httpGet("https://lrclib.net/api/get?$params") ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            val respDur = obj["duration"]?.jsonPrimitive?.content?.toDoubleOrNull()
            if (respDur != null && durationSec > 0 && abs(respDur - durationSec) > 4.0) return@runCatching null
            obj["syncedLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: obj["plainLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun parseClockDurationMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().split(':')
        return runCatching {
            val sec = when (parts.size) {
                3 -> parts[0].toDouble() * 3600.0 + parts[1].toDouble() * 60.0 + parts[2].toDouble()
                2 -> parts[0].toDouble() * 60.0 + parts[1].toDouble()
                else -> raw.toDouble()
            }
            (sec * 1000.0).toLong()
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
                h.log("[SmoothLyrics] HTTP ${resp.code} $url")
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

    companion object {
        const val ID_APPLE_DIRECT = "smooth-apple-music"
        const val ID_UNISON = "smooth-unison"
        const val ID_BETTERLYRICS = "smooth-betterlyrics"
        const val ID_LYRICSPLUS = "smooth-lyricsplus"
        const val ID_NETEASE = "smooth-netease"
        const val ID_KUGOU = "smooth-kugou"
        const val ID_MUSIXMATCH = "smooth-musixmatch"
        const val ID_SIMPMUSIC = "smooth-simpmusic"
        const val ID_LRCLIB = "smooth-lrclib"
    }
}
