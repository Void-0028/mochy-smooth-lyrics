package com.mochyy.mochymusic.module.smoothlyrics

import com.mochyy.mochymusic.module.CatalogTrack
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.LyricsModule
import com.mochyy.mochymusic.module.ModuleArt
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Smooth Lyrics v3.1.0
 *
 * - 11 individual providers in Mochy's native Lyrics Provider list (MultiLyricsModule)
 *   so parallel fetching, dynamic sorting, and manual swapping all work natively.
 * - Parallel ranked lyrics() for Mochy's "Test the module" screen.
 * - Auto-fetches & permanently caches Apple Music's public Developer Token JWT
 *   from music.apple.com (matching Mochy's official AppleMusicModule logic),
 *   so only Media-User-Token is needed.
 * - Automatic ISRC resolution via Deezer/iTunes to tighten TrackMatcher accuracy.
 * - Hybrid 100+ language romanizer (Google dt=rm online + offline Unicode fallback)
 *   keeping exact word/line timestamps intact.
 * - Emits Mochy's exact pipe-delimited format (<word:start:end|...>) so Mochy never
 *   stretches the final word across pauses.
 */
class SmoothLyricsModule : MultiLyricsModule, LyricsModule, ModuleFields, ModuleArt {
    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Lyrics)

    override val icon: String = "https://raw.githubusercontent.com/Void-0028/mochy-smooth-lyrics/main/icons/smooth-lyrics.png"

    override val info = ModuleInfo(
        id = "smooth-lyrics",
        name = "Smooth Lyrics (Multi-Source)",
        description = "11 individual providers with auto Apple dev token, ISRC matching, fixed word end times, and 100+ language hybrid romanization.",
        version = "3.1.1",
        author = "Community",
        sourceUrl = "https://github.com/Void-0028/mochy-smooth-lyrics",
    )

    override val lyricsProviders: List<LyricsProviderDescriptor> = listOf(
        LyricsProviderDescriptor(ID_APPLE_DIRECT, "Apple Music Direct (Fixed)", 10, projectName = "Apple Music", websiteUrl = "https://music.apple.com"),
        LyricsProviderDescriptor(ID_UNISON, "Unison (Fixed)", 20, projectName = "Unison by BetterLyrics", websiteUrl = "https://unison.betterlyrics.org"),
        LyricsProviderDescriptor(ID_LYRICSPLUS, "LyricsPlus / lrc.red (Fixed)", 30, projectName = "LyricsPlus", websiteUrl = "https://github.com/ibratabian17/LyricsPlus"),
        LyricsProviderDescriptor(ID_BETTERLYRICS, "BetterLyrics TTML (Fixed)", 40, projectName = "BetterLyrics", websiteUrl = "https://better-lyrics.boidu.dev"),
        LyricsProviderDescriptor(ID_NETEASE, "NetEase YRC (Fixed)", 50, projectName = "NetEase Cloud Music", websiteUrl = "https://music.163.com"),
        LyricsProviderDescriptor(ID_KUGOU, "KuGou KRC (Fixed)", 60, projectName = "KuGou", websiteUrl = "https://www.kugou.com"),
        LyricsProviderDescriptor(ID_QQMUSIC, "QQ Music (Fixed)", 70, projectName = "QQ Music", websiteUrl = "https://y.qq.com"),
        LyricsProviderDescriptor(ID_MUSIXMATCH, "Musixmatch (Fixed)", 80, projectName = "Musixmatch", websiteUrl = "https://www.musixmatch.com"),
        LyricsProviderDescriptor(ID_SIMPMUSIC, "SimpMusic (Fixed)", 90, projectName = "SimpMusic", websiteUrl = "https://github.com/maxrave-dev/SimpMusic"),
        LyricsProviderDescriptor(ID_LRCLIB, "LrcLib (Fixed)", 100, projectName = "LRCLIB", websiteUrl = "https://lrclib.net"),
        LyricsProviderDescriptor(ID_GENIUS, "Genius Plain (Fixed)", 110, isLastResort = true, projectName = "Genius", websiteUrl = "https://genius.com"),
    )

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = "timing_mode",
            label = "Trailing Word Timing",
            kind = FieldKind.Select,
            default = "exact",
            description = "Exact keeps real sung stretches and stops cleanly at silence (fixes Mochy's line-end stretch bug).",
            options = listOf(
                StreamOption("exact", "Exact (Unclamped)", "Recommended: stretches only when the singer stretches, stops at silence."),
                StreamOption("natural", "Natural", "Keeps longer sustained notes; caps extreme 3-5s stretches."),
                StreamOption("balanced", "Balanced", "Natural ballad feel; caps trailing words at 0.6-1.15s."),
                StreamOption("snappy", "Snappy", "Crisp short endings; minimizes Style 1 held-note swell."),
            ),
        ),
        ModuleField(
            id = "romanize_mode",
            label = "Auto-Romanize Non-Latin Lyrics",
            kind = FieldKind.Select,
            default = "off",
            description = "Converts non-English scripts (Malayalam, Tamil, Hindi, JP, KR, CN, Arabic, etc.) into English letters while keeping sync.",
            options = listOf(
                StreamOption("off", "Off", "Keep original script (use Mochy's built-in romanizer)."),
                StreamOption("auto", "Auto (Online + Offline)", "100+ languages via Google dt=rm with instant offline fallback."),
                StreamOption("offline", "Offline Only", "Instant <5ms Unicode tables (no network request)."),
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
            hint = "Paste media-user-token cookie",
            description = "Enables Apple Music Direct (Fixed). Developer Token is fetched & saved automatically.",
        ),
        ModuleField(
            id = "apple_music_dev_token",
            label = "Apple Music Developer Token (Optional Override)",
            kind = FieldKind.Text,
            hint = "Leave blank to auto-fetch",
            description = "Only fill this if auto-fetch ever fails.",
        ),
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val isrcCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var host: ModuleHost? = null

    override fun attach(host: ModuleHost) {
        this.host = host
        SmoothLyricsConfig.attach(host.storage)
    }

    override fun onFields(values: Map<String, String>) {
        values["timing_mode"]?.let { SmoothLyricsConfig.timingMode = it }
        values["romanize_mode"]?.let { SmoothLyricsConfig.romanizeMode = it }
        values["preserve_agents"]?.let { SmoothLyricsConfig.preserveAgents = it.equals("true", ignoreCase = true) }
        values["apple_music_media_user_token"]?.let { SmoothLyricsConfig.appleMusicMediaUserToken = it }
        values["apple_music_dev_token"]?.let { SmoothLyricsConfig.appleMusicDevTokenOverride = it }
    }

    /**
     * Parallel ranked fetch used by Mochy's "Test the module" screen.
     * Fires all providers concurrently and picks the best result by:
     *   1. Sync tier: word/syllable-synced > line-synced > plain
     *   2. Word coverage ratio & provider quality rank
     */
    override suspend fun lyrics(track: TrackQuery): String? = coroutineScope {
        val priority = listOf(
            ID_APPLE_DIRECT,
            ID_UNISON,
            ID_LYRICSPLUS,
            ID_BETTERLYRICS,
            ID_NETEASE,
            ID_KUGOU,
            ID_QQMUSIC,
            ID_MUSIXMATCH,
            ID_SIMPMUSIC,
            ID_LRCLIB,
            ID_GENIUS,
        )
        val jobs = priority.mapIndexed { rank, id ->
            async(Dispatchers.IO) {
                val res = runCatching { lyricsFrom(id, track) }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: return@async null
                val score = scoreLyricsQuality(res, rank)
                Triple(id, score, res)
            }
        }
        val winner = jobs.awaitAll().filterNotNull().maxByOrNull { it.second }
        if (winner != null) {
            log("Winner for '${track.title}': ${winner.first} (score=${winner.second})")
        }
        winner?.third
    }

    private fun scoreLyricsQuality(text: String, rankIndex: Int): Int {
        val lineCount = text.lines().count { it.isNotBlank() }
        val pipeWordLines = text.lines().count { it.startsWith("<") && it.endsWith(">") && ":" in it && "|" in it }
        val syncedLines = text.lines().count { Regex("""^\[\d{1,2}:\d{2}\.\d{2,3}\]""").containsMatchIn(it.trim()) }
        val tier = when {
            pipeWordLines >= 3 -> 1_000_000 + pipeWordLines * 100
            syncedLines >= 3 -> 500_000 + syncedLines * 50
            else -> 100_000 + lineCount * 5
        }
        // Small tie-breaker favoring higher-priority sources
        return tier + (20 - rankIndex).coerceAtLeast(0)
    }

    override suspend fun lyricsFrom(providerId: String, track: TrackQuery): String? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null

        val cleaned = cleanTrackTitle(rawTitle)
        val resolvedIsrc = track.isrc?.takeIf { it.isNotBlank() } ?: resolveIsrc(cleaned, track)
        val cleanTrack = TrackQuery(
            title = cleaned.ifEmpty { rawTitle },
            artists = track.artists,
            album = track.album,
            durationMs = track.durationMs,
            isrc = resolvedIsrc,
            videoId = track.videoId,
        )
        val mode = LyricsTimingFixer.TimingMode.fromId(SmoothLyricsConfig.timingMode)
        val romMode = HybridRomanizer.Mode.fromId(SmoothLyricsConfig.romanizeMode)
        val preserveAgents = SmoothLyricsConfig.preserveAgents

        return when (providerId) {
            ID_APPLE_DIRECT -> fetchAppleMusicDirect(cleanTrack)?.let { formatTtml(it, mode, romMode, preserveAgents) }
            ID_UNISON -> fetchUnison(track)?.let { (credit, raw) ->
                formatAny(raw, mode, romMode, preserveAgents, listOfNotNull(credit))
            }
            ID_LYRICSPLUS -> (fetchLyricsPlus(track) ?: fetchLyricsPlus(cleanTrack))?.let { lines ->
                emitLines(lines, mode, romMode, preserveAgents)
            }
            ID_BETTERLYRICS -> fetchBetterLyricsTtml(cleanTrack)?.let { formatTtml(it, mode, romMode, preserveAgents) }
            ID_NETEASE -> fetchNetEase(cleanTrack)?.let { (isYrc, payload) ->
                if (isYrc) emitLines(LyricsConverter.parseNetEaseYrc(payload), mode, romMode, preserveAgents)
                else formatAny(payload, mode, romMode, preserveAgents)
            }
            ID_KUGOU -> fetchKuGou(cleanTrack)?.let { (lines, rawLrc) ->
                when {
                    lines.isNotEmpty() -> emitLines(lines, mode, romMode, preserveAgents)
                    !rawLrc.isNullOrBlank() -> formatAny(rawLrc, mode, romMode, preserveAgents)
                    else -> null
                }
            }
            ID_QQMUSIC -> fetchQqMusic(cleanTrack)?.let { formatAny(it, mode, romMode, preserveAgents) }
            ID_MUSIXMATCH -> fetchMusixmatch(cleanTrack)?.let { formatAny(it, mode, romMode, preserveAgents) }
            ID_SIMPMUSIC -> fetchSimpMusic(track)?.let { formatAny(it, mode, romMode, preserveAgents) }
            ID_LRCLIB -> (fetchLrcLib(track) ?: fetchLrcLib(cleanTrack))?.let { formatAny(it, mode, romMode, preserveAgents) }
            ID_GENIUS -> fetchGeniusPlain(cleanTrack)?.let { plain ->
                if (romMode == HybridRomanizer.Mode.OFF) plain
                else {
                    val lines = plain.lines().map { LyricsTimingFixer.LyricLine(0.0, it) }
                    HybridRomanizer.romanizeLines(lines, romMode) { httpGet(it) }
                        .joinToString("\n") { it.text }.takeIf { it.isNotBlank() }
                }
            }
            else -> null
        }
    }

    private fun emitLines(
        lines: List<LyricsTimingFixer.LyricLine>,
        mode: LyricsTimingFixer.TimingMode,
        romMode: HybridRomanizer.Mode,
        preserveAgents: Boolean,
        headers: List<String> = emptyList(),
    ): String? {
        if (lines.isEmpty()) return null
        val fixed = LyricsTimingFixer.fixLines(lines, mode)
        val processed = if (romMode == HybridRomanizer.Mode.OFF) fixed
        else HybridRomanizer.romanizeLines(fixed, romMode) { httpGet(it) }
        return LyricsTimingFixer.toMochyFormat(processed, LyricsTimingFixer.TimingMode.EXACT, preserveAgents, headers)
            .takeIf { it.isNotBlank() }
    }

    private fun formatTtml(
        ttml: String,
        mode: LyricsTimingFixer.TimingMode,
        romMode: HybridRomanizer.Mode,
        preserveAgents: Boolean,
        headers: List<String> = emptyList(),
    ): String? = emitLines(LyricsConverter.parseTtml(ttml), mode, romMode, preserveAgents, headers)

    private fun formatAny(
        raw: String,
        mode: LyricsTimingFixer.TimingMode,
        romMode: HybridRomanizer.Mode,
        preserveAgents: Boolean,
        headers: List<String> = emptyList(),
    ): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.contains("<p", ignoreCase = true) && trimmed.contains("begin=", ignoreCase = true)) {
            return formatTtml(trimmed, mode, romMode, preserveAgents, headers)
        }
        if (Regex("""<\d{1,2}:\d{2}\.\d{2,3}>""").containsMatchIn(trimmed)) {
            val lines = LyricsConverter.parseEnhancedLrc(trimmed)
            if (lines.isNotEmpty()) return emitLines(lines, mode, romMode, preserveAgents, headers)
        }
        if (romMode != HybridRomanizer.Mode.OFF && Regex("""^\[\d{1,2}:\d{2}\.\d{2,3}\]""", RegexOption.MULTILINE).containsMatchIn(trimmed)) {
            val parsed = parseStandardLrcLines(trimmed)
            if (parsed.isNotEmpty()) return emitLines(parsed, mode, romMode, preserveAgents, headers)
        }
        if (headers.isEmpty()) return trimmed
        return (headers + trimmed).joinToString("\n")
    }

    private fun parseStandardLrcLines(lrc: String): List<LyricsTimingFixer.LyricLine> {
        val re = Regex("""^\[(\d{1,2}):(\d{2}\.\d{2,3})\](.*)$""")
        return lrc.lines().mapNotNull { raw ->
            val m = re.matchEntire(raw.trim()) ?: return@mapNotNull null
            val sec = m.groupValues[1].toDouble() * 60.0 + m.groupValues[2].toDouble()
            val text = m.groupValues[3].trim()
            if (text.isEmpty()) null else LyricsTimingFixer.LyricLine(sec, text)
        }
    }

    private fun cleanTrackTitle(title: String): String = title
        .replace(Regex("""\s*[(\[]\s*(?:from|feat\.?|ft\.?|featuring|original motion picture|soundtrack|official|lyric|audio|video|anniversary edition)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""\s*-\s*(?:from\s+".*"|single|remaster(?:ed)?(?:\s+\d{4})?)\s*$""", RegexOption.IGNORE_CASE), "")
        .trim()
        .ifEmpty { title.trim() }

    /** Automatic ISRC resolution via Deezer / iTunes (cached, zero user setup). */
    private fun resolveIsrc(cleanedTitle: String, track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val cacheKey = "${cleanedTitle.lowercase()}|${artist.lowercase()}"
        isrcCache[cacheKey]?.let { return it.ifEmpty { null } }
        val q = enc("$cleanedTitle $artist".trim())
        val body = httpGet("https://api.deezer.com/search?limit=3&q=$q") ?: return null
        val isrc = runCatching {
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return@runCatching null
            val cands = arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
                val art = obj["artist"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()
                val dur = obj["duration"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L)
                CatalogTrack(id, title, art, durationMs = dur)
            }
            val best = TrackMatcher.best(track, cands)?.track ?: return@runCatching null
            val detail = httpGet("https://api.deezer.com/track/${best.id}") ?: return@runCatching null
            json.parseToJsonElement(detail).jsonObject["isrc"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull()
        isrcCache[cacheKey] = isrc.orEmpty()
        return isrc
    }

    /** Returns manual override or auto-fetched Apple Music public JWT (permanently cached in host.storage). */
    private fun getAppleDevToken(forceRefresh: Boolean = false): String? {
        val override = SmoothLyricsConfig.appleMusicDevTokenOverride
        if (override.isNotBlank()) return override
        if (!forceRefresh) {
            val cached = SmoothLyricsConfig.cachedAppleDevToken
            if (cached.isNotBlank() && jwtExpiryMs(cached) > System.currentTimeMillis() + 60_000L) {
                return cached
            }
        }
        val page = httpGet("https://music.apple.com/us/new") ?: return null
        val scripts = Regex("""/assets/index(?:-legacy)?[~-][a-zA-Z0-9_-]+\.js""").findAll(page).map { it.value }.distinct()
        for (path in scripts) {
            val script = httpGet("https://music.apple.com$path") ?: continue
            val token = Regex("""eyJ[a-zA-Z0-9_-]+\.eyJ[a-zA-Z0-9_-]+\.[a-zA-Z0-9_-]+""").findAll(script)
                .map { it.value }
                .filter { jwtExpiryMs(it) > System.currentTimeMillis() }
                .sortedByDescending { jwtPayload(it)?.contains("AMPWebPlay") == true }
                .firstOrNull()
            if (token != null) {
                SmoothLyricsConfig.cachedAppleDevToken = token
                log("Auto-fetched & cached Apple Music Developer Token")
                return token
            }
        }
        return null
    }

    private fun jwtPayload(token: String): String? = runCatching {
        val part = token.split('.').getOrNull(1) ?: return@runCatching null
        String(Base64.getUrlDecoder().decode(part), Charsets.UTF_8)
    }.getOrNull()

    private fun jwtExpiryMs(token: String): Long = runCatching {
        val payload = jwtPayload(token) ?: return@runCatching 0L
        val exp = json.parseToJsonElement(payload).jsonObject["exp"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        exp * 1000L
    }.getOrDefault(0L)

    private fun fetchAppleMusicDirect(track: TrackQuery, retried: Boolean = false): String? {
        val mediaUserToken = SmoothLyricsConfig.appleMusicMediaUserToken
        if (mediaUserToken.isBlank()) return null
        val devToken = getAppleDevToken(forceRefresh = retried) ?: return null

        val artist = track.artists.firstOrNull().orEmpty()
        val term = enc(listOfNotNull(track.title, artist.takeIf { it.isNotBlank() }).joinToString(" "))
        val headers = mapOf(
            "Authorization" to "Bearer $devToken",
            "Media-User-Token" to mediaUserToken,
            "Origin" to "https://music.apple.com",
        )
        val searchRes = httpGetWithCode("https://amp-api.music.apple.com/v1/catalog/us/search?term=$term&types=songs&limit=5", headers)
            ?: return null
        if (searchRes.first == 401 && !retried && SmoothLyricsConfig.appleMusicDevTokenOverride.isBlank()) {
            return fetchAppleMusicDirect(track, retried = true)
        }
        val search = searchRes.second ?: return null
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
            if (!track.isrc.isNullOrBlank()) append("&isrc=").append(enc(track.isrc!!))
        }
        val body = httpGet("https://lyricsplus.binimum.org/v2/lyrics/get?$params") ?: return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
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
                if (TrackMatcher.score(track, cand) < 0.50f) return@runCatching null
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
                val artists = obj["ar"]?.jsonArray?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }?.joinToString(", ").orEmpty()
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
            root["lrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { false to it }
        }.getOrNull()
    }

    private fun fetchQqMusic(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val queryStr = "${track.title} $artist".trim()
        val payload = buildJsonObject {
            put("comm", buildJsonObject { put("ct", "19"); put("cv", "1859") })
            put("req", buildJsonObject {
                put("method", "DoSearchForQQMusicDesktop")
                put("module", "music.search.SearchCgiService")
                put("param", buildJsonObject {
                    put("query", queryStr)
                    put("num_per_page", 5)
                    put("page_num", 1)
                    put("search_type", 0)
                })
            })
        }.toString()
        val search = httpPost("https://u.y.qq.com/cgi-bin/musicu.fcg", payload, mapOf("Referer" to "https://y.qq.com/"))
            ?: return null
        val candidates = runCatching {
            val list = json.parseToJsonElement(search).jsonObject["req"]?.jsonObject
                ?.get("data")?.jsonObject?.get("body")?.jsonObject
                ?.get("song")?.jsonObject?.get("list")?.jsonArray ?: return@runCatching emptyList()
            list.mapNotNull { el ->
                val obj = el.jsonObject
                val mid = obj["mid"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                val singers = obj["singer"]?.jsonArray?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }?.joinToString(", ").orEmpty()
                val album = obj["album"]?.jsonObject?.get("name")?.jsonPrimitive?.content
                val durMs = obj["interval"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L)
                CatalogTrack(mid, name, singers, album, durMs)
            }
        }.getOrDefault(emptyList())

        val matched = TrackMatcher.best(track, candidates)?.track ?: return null
        val resp = httpGet(
            "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=${matched.id}&format=json&nobase64=1",
            mapOf("Referer" to "https://y.qq.com/"),
        ) ?: return null
        return runCatching {
            json.parseToJsonElement(resp).jsonObject["lyric"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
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
                CatalogTrack("$id|$key", obj["song"]?.jsonPrimitive?.content.orEmpty(), obj["singer"]?.jsonPrimitive?.content.orEmpty(), durationMs = obj["duration"]?.jsonPrimitive?.content?.toLongOrNull())
            }
        }.getOrDefault(emptyList())

        val matched = TrackMatcher.best(track, candidateList)?.track ?: return null
        val (id, key) = matched.id.split('|', limit = 2).takeIf { it.size == 2 } ?: return null

        val krcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=krc&charset=utf8")
        if (krcResp != null) {
            val lines = runCatching {
                val b64 = json.parseToJsonElement(krcResp).jsonObject["content"]?.jsonPrimitive?.content ?: return@runCatching emptyList()
                LyricsConverter.decodeKuGouKrc(Base64.getDecoder().decode(b64))
            }.getOrDefault(emptyList())
            if (lines.isNotEmpty()) return lines to null
        }

        val lrcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8") ?: return null
        val lrc = runCatching {
            val b64 = json.parseToJsonElement(lrcResp).jsonObject["content"]?.jsonPrimitive?.content ?: return@runCatching null
            String(Base64.getDecoder().decode(b64), Charsets.UTF_8).takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        return emptyList<LyricsTimingFixer.LyricLine>() to lrc
    }

    private fun fetchMusixmatch(track: TrackQuery): String? {
        val token = getOrRefreshMusixmatchToken() ?: return null
        val artist = track.artists.firstOrNull().orEmpty()
        val searchParams = buildString {
            append("app_id=web-desktop-app-v1.0&usertoken=").append(enc(token))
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
                CatalogTrack(tid, t["track_name"]?.jsonPrimitive?.content.orEmpty(), t["artist_name"]?.jsonPrimitive?.content.orEmpty(), t["album_name"]?.jsonPrimitive?.content, t["track_length"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L))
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
        if (cached.isNotBlank() && now < SmoothLyricsConfig.musixmatchTokenExpiryMs) return cached
        val resp = httpGet("https://apic-desktop.musixmatch.com/ws/1.1/token.get?app_id=web-desktop-app-v1.0") ?: return null
        val token = runCatching {
            json.parseToJsonElement(resp).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("user_token")?.jsonPrimitive?.content
        }.getOrNull()?.takeIf { it.isNotBlank() && it != "UpgradeOnlyUpgradeOnlyUpgradeOnlyUpgradeOnly" } ?: return null
        SmoothLyricsConfig.musixmatchUserToken = token
        SmoothLyricsConfig.musixmatchTokenExpiryMs = now + 50L * 60L * 1000L
        return token
    }

    private fun fetchSimpMusic(track: TrackQuery): String? {
        val vid = track.videoId?.takeIf { it.isNotBlank() } ?: return null
        val body = httpGet("https://api-lyrics.simpmusic.org/v1/${enc(vid)}") ?: return null
        return runCatching {
            json.parseToJsonElement(body).jsonObject["data"]?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("syncedLyrics")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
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

    /** Cleanest plain-only fallback via Genius verified search endpoint + TrackMatcher. */
    private fun fetchGeniusPlain(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val searchBody = httpGet("https://genius.com/api/search/song?q=${enc("${track.title} $artist".trim())}") ?: return null
        val candidates = runCatching {
            val sections = json.parseToJsonElement(searchBody).jsonObject["response"]?.jsonObject?.get("sections")?.jsonArray ?: return@runCatching emptyList()
            sections.flatMap { sec ->
                if (sec.jsonObject["type"]?.jsonPrimitive?.content != "song") emptyList()
                else sec.jsonObject["hits"]?.jsonArray.orEmpty().mapNotNull { h ->
                    val r = h.jsonObject["result"]?.jsonObject ?: return@mapNotNull null
                    val url = r["url"]?.jsonPrimitive?.content ?: return@mapNotNull null
                    val title = r["title"]?.jsonPrimitive?.content.orEmpty()
                    val art = r["primary_artist"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()
                    CatalogTrack(url, title, art)
                }
            }
        }.getOrDefault(emptyList())

        val matched = TrackMatcher.best(track, candidates)?.track ?: return null
        val html = httpGet(matched.id) ?: return null
        return extractGeniusLyrics(html)
    }

    private fun extractGeniusLyrics(html: String): String? {
        val containerRegex = Regex("""data-lyrics-container="true"[^>]*>(.*?)</div>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        val blocks = containerRegex.findAll(html).map { m ->
            m.groupValues[1]
                .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("""<[^>]+>"""), "")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'").replace("&apos;", "'")
        }.toList()
        return blocks.joinToString("\n").lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !(it.startsWith("[") && it.endsWith("]") && it.length < 40) }
            .joinToString("\n")
            .takeIf { it.isNotBlank() }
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

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): String? =
        httpGetWithCode(url, headers)?.second

    private fun httpGetWithCode(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String?>? = runCatching {
        val h = host
        val allHeaders = buildMap {
            put("User-Agent", h?.userAgent ?: "Mozilla/5.0 (Linux; Android 14) Mochy/10.3.0")
            put("Accept", "application/json, text/plain, */*")
            putAll(headers)
        }
        if (h != null) {
            val resp = h.http(HttpRequest(url = url, headers = allHeaders))
            val body = if (resp.code in 200..299) resp.body.decodeToString() else null
            resp.code to body
        } else {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 5000
            for ((k, v) in allHeaders) conn.setRequestProperty(k, v)
            val code = conn.responseCode
            val body = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else null
            code to body
        }
    }.getOrNull()

    private fun httpPost(url: String, jsonBody: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val h = host
        val allHeaders = buildMap {
            put("User-Agent", h?.userAgent ?: "Mozilla/5.0 (Linux; Android 14) Mochy/10.3.0")
            put("Content-Type", "application/json")
            putAll(headers)
        }
        if (h != null) {
            val resp = h.http(HttpRequest(url = url, method = "POST", headers = allHeaders, body = jsonBody.toByteArray(Charsets.UTF_8)))
            if (resp.code !in 200..299) return@runCatching null
            resp.body.decodeToString()
        } else {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 4000
            conn.readTimeout = 5000
            for ((k, v) in allHeaders) conn.setRequestProperty(k, v)
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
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
        const val ID_LYRICSPLUS = "smooth-lyricsplus"
        const val ID_BETTERLYRICS = "smooth-betterlyrics"
        const val ID_NETEASE = "smooth-netease"
        const val ID_KUGOU = "smooth-kugou"
        const val ID_QQMUSIC = "smooth-qqmusic"
        const val ID_MUSIXMATCH = "smooth-musixmatch"
        const val ID_SIMPMUSIC = "smooth-simpmusic"
        const val ID_LRCLIB = "smooth-lrclib"
        const val ID_GENIUS = "smooth-genius"
    }
}
