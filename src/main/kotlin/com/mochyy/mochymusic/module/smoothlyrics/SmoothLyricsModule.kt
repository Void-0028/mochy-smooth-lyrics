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
import kotlinx.coroutines.withTimeoutOrNull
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
import kotlin.math.roundToLong

/**
 * Smooth Lyrics v3.2.0
 *
 * - 13 individual providers in Mochy's native Lyrics Provider list (MultiLyricsModule):
 *     Apple Music Direct, lrc.red, Unison, LyricsPlus/YouLyPlus, BetterLyrics TTML,
 *     Deezer (anonymous word-by-word!), NetEase YRC, KuGou KRC, QQ Music, Musixmatch,
 *     SimpMusic, LrcLib, Genius Plain.
 * - Fixed BetterLyrics HTTP 401 (dropped strict &al= album mismatch parameter).
 * - Fixed QQ Music req_code 2001 (smartbox_new.fcg primary + no-comm musicu.fcg fallback + credit stripping).
 * - Fixed Musixmatch honeypot poisoning (rejects all-zero tokens & caches negative status; uses macro.subtitles.get + strict TrackMatcher).
 * - Added standalone lrc.red TTML + Deezer anonymous word-by-word lyrics (sharing cached lrc.red ISRCs).
 * - SimpMusic uses official SimpMusicLyrics/1.0 UA + fast-fail negative cache on regional 403.
 * - Major speed boost: removed 22 wasted blocking Deezer ISRC calls per song, deduplicated cleanTrack retries,
 *   added bounded TTL result/search caching, and bounded Test-runner timeout to 6s per provider.
 */
class SmoothLyricsModule : MultiLyricsModule, LyricsModule, ModuleFields, ModuleArt {
    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Lyrics)

    override val icon: String = "https://raw.githubusercontent.com/Void-0028/mochy-smooth-lyrics/main/icons/smooth-lyrics.png"

    override val info = ModuleInfo(
        id = "smooth-lyrics",
        name = "Smooth Lyrics (Multi-Source)",
        description = "13 individual providers (including lrc.red & Deezer word-sync) with fast caching, auto Apple dev token, fixed word end times, and 100+ language hybrid romanization.",
        version = "3.2.0",
        author = "Community",
        sourceUrl = "https://github.com/Void-0028/mochy-smooth-lyrics",
    )

    override val lyricsProviders: List<LyricsProviderDescriptor> = listOf(
        LyricsProviderDescriptor(ID_APPLE_DIRECT, "Apple Music Direct (Fixed)", 10, projectName = "Apple Music", websiteUrl = "https://music.apple.com"),
        LyricsProviderDescriptor(ID_LRCRED, "lrc.red (Fixed)", 15, projectName = "lrc.red", websiteUrl = "https://lrc.red"),
        LyricsProviderDescriptor(ID_UNISON, "Unison (Fixed)", 20, projectName = "Unison by BetterLyrics", websiteUrl = "https://unison.betterlyrics.org"),
        LyricsProviderDescriptor(ID_LYRICSPLUS, "LyricsPlus / YouLyPlus (Fixed)", 30, projectName = "LyricsPlus", websiteUrl = "https://github.com/ibratabian17/LyricsPlus"),
        LyricsProviderDescriptor(ID_BETTERLYRICS, "BetterLyrics TTML (Fixed)", 40, projectName = "BetterLyrics", websiteUrl = "https://better-lyrics.boidu.dev"),
        LyricsProviderDescriptor(ID_DEEZER, "Deezer (Fixed)", 45, projectName = "Deezer", websiteUrl = "https://www.deezer.com"),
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
            description = "Enables Apple Music Direct (Fixed). Requires an active Apple Music subscription; Developer Token is auto-fetched.",
        ),
        ModuleField(
            id = "apple_music_dev_token",
            label = "Apple Music Developer Token (Optional Override)",
            kind = FieldKind.Text,
            hint = "Leave blank to auto-fetch",
            description = "Only fill this if auto-fetch ever fails.",
        ),
    )

    private data class CacheEntry(val value: String?, val expiresAtMs: Long)
    private data class LrcRedHit(val isrc: String, val title: String, val artist: String, val album: String?, val durationMs: Long?)
    private data class LrcRedSearchCache(val hits: List<LrcRedHit>, val expiresAtMs: Long)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val resultCache = ConcurrentHashMap<String, CacheEntry>()
    private val lrcRedSearchCache = ConcurrentHashMap<String, LrcRedSearchCache>()

    @Volatile
    private var deezerJwt: String? = null
    @Volatile
    private var deezerJwtExpiryMs: Long = 0L
    @Volatile
    private var mxmBlockedUntilMs: Long = 0L
    @Volatile
    private var simpMusicBlockedUntilMs: Long = 0L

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
        // Clear cached results when user changes timing/romanization/token settings
        resultCache.clear()
        mxmBlockedUntilMs = 0L
        simpMusicBlockedUntilMs = 0L
    }

    /**
     * Parallel ranked fetch used by Mochy's "Test the module" screen.
     * Fires all 13 providers concurrently with a per-provider 6s deadline so slow
     * or blocked servers never stall the test result.
     */
    override suspend fun lyrics(track: TrackQuery): String? = coroutineScope {
        val priority = listOf(
            ID_APPLE_DIRECT,
            ID_LRCRED,
            ID_UNISON,
            ID_LYRICSPLUS,
            ID_BETTERLYRICS,
            ID_DEEZER,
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
                val res = withTimeoutOrNull(TEST_PROVIDER_TIMEOUT_MS) {
                    runCatching { lyricsFrom(id, track) }.getOrNull()
                }?.takeIf { it.isNotBlank() } ?: return@async null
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
        val syncedLines = text.lines().count { SYNCED_LINE_START_REGEX.containsMatchIn(it.trim()) }
        val tier = when {
            pipeWordLines >= 3 -> 1_000_000 + pipeWordLines * 100
            syncedLines >= 3 -> 500_000 + syncedLines * 50
            else -> 100_000 + lineCount * 5
        }
        return tier + (25 - rankIndex).coerceAtLeast(0)
    }

    override suspend fun lyricsFrom(providerId: String, track: TrackQuery): String? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null

        val modeId = SmoothLyricsConfig.timingMode
        val romModeId = SmoothLyricsConfig.romanizeMode
        val preserveAgents = SmoothLyricsConfig.preserveAgents
        val artistKey = track.artists.firstOrNull().orEmpty().trim().lowercase()
        val durSec = track.durationMs?.div(1000L) ?: 0L
        val cacheKey = "$providerId|${rawTitle.lowercase()}|$artistKey|$durSec|${track.videoId.orEmpty()}|$modeId|$romModeId|$preserveAgents"
        val now = System.currentTimeMillis()
        resultCache[cacheKey]?.let { entry ->
            if (now < entry.expiresAtMs) return entry.value
            resultCache.remove(cacheKey)
        }

        val cleaned = cleanTrackTitle(rawTitle)
        val hasDifferentClean = !cleaned.equals(rawTitle, ignoreCase = true)
        val cleanTrack = if (hasDifferentClean) {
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

        val mode = LyricsTimingFixer.TimingMode.fromId(modeId)
        val romMode = HybridRomanizer.Mode.fromId(romModeId)

        val result = when (providerId) {
            ID_APPLE_DIRECT -> fetchAppleMusicDirect(cleanTrack)?.let { formatTtml(it, mode, romMode, preserveAgents) }
            ID_LRCRED -> fetchLrcRedTtml(cleanTrack, track.takeIf { hasDifferentClean })?.let {
                formatTtml(it, mode, romMode, preserveAgents)
            }
            ID_UNISON -> fetchUnison(track)?.let { (credit, raw) ->
                formatAny(raw, mode, romMode, preserveAgents, listOfNotNull(credit))
            }
            ID_LYRICSPLUS -> {
                val lines = fetchLyricsPlus(cleanTrack)
                    ?: if (hasDifferentClean) fetchLyricsPlus(track) else null
                lines?.let { emitLines(it, mode, romMode, preserveAgents) }
            }
            ID_BETTERLYRICS -> fetchBetterLyricsTtml(cleanTrack)?.let { formatTtml(it, mode, romMode, preserveAgents) }
            ID_DEEZER -> fetchDeezer(cleanTrack, track)?.let { (lines, raw) ->
                when {
                    lines.isNotEmpty() -> emitLines(lines, mode, romMode, preserveAgents)
                    !raw.isNullOrBlank() -> formatAny(raw, mode, romMode, preserveAgents)
                    else -> null
                }
            }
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
            ID_LRCLIB -> {
                val lrc = fetchLrcLib(cleanTrack)
                    ?: if (hasDifferentClean) fetchLrcLib(track) else null
                lrc?.let { formatAny(it, mode, romMode, preserveAgents) }
            }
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

        if (resultCache.size > MAX_RESULT_CACHE) {
            resultCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (resultCache.size > MAX_RESULT_CACHE) resultCache.clear()
        }
        val ttl = if (result != null) HIT_CACHE_TTL_MS else MISS_CACHE_TTL_MS
        resultCache[cacheKey] = CacheEntry(result, now + ttl)
        return result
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
        if (ENHANCED_TAG_REGEX.containsMatchIn(trimmed)) {
            val lines = LyricsConverter.parseEnhancedLrc(trimmed)
            if (lines.isNotEmpty()) return emitLines(lines, mode, romMode, preserveAgents, headers)
        }
        if (romMode != HybridRomanizer.Mode.OFF && SYNCED_LINE_MULTI_REGEX.containsMatchIn(trimmed)) {
            val parsed = parseStandardLrcLines(trimmed)
            if (parsed.isNotEmpty()) return emitLines(parsed, mode, romMode, preserveAgents, headers)
        }
        if (headers.isEmpty()) return trimmed
        return (headers + trimmed).joinToString("\n")
    }

    private fun parseStandardLrcLines(lrc: String): List<LyricsTimingFixer.LyricLine> {
        return lrc.lines().mapNotNull { raw ->
            val m = STANDARD_LRC_REGEX.matchEntire(raw.trim()) ?: return@mapNotNull null
            val sec = m.groupValues[1].toDouble() * 60.0 + m.groupValues[2].toDouble()
            val text = m.groupValues[3].trim()
            if (text.isEmpty()) null else LyricsTimingFixer.LyricLine(sec, text)
        }
    }

    private fun cleanTrackTitle(title: String): String = title
        .replace(CLEAN_BRACKETS_REGEX, "")
        .replace(CLEAN_SUFFIX_REGEX, "")
        .trim()
        .ifEmpty { title.trim() }

    /** Shared lrc.red search (cached 15m) so lrc.red and Deezer reuse verified ISRCs with 1 HTTP call. */
    private fun searchLrcRedHits(track: TrackQuery): List<LrcRedHit> {
        val artist = track.artists.firstOrNull().orEmpty().trim()
        val key = "${track.title.lowercase()}|${artist.lowercase()}"
        val now = System.currentTimeMillis()
        lrcRedSearchCache[key]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.hits
            lrcRedSearchCache.remove(key)
        }

        val primaryQuery = listOfNotNull(track.title, artist.takeIf { it.isNotBlank() }).joinToString(" ")
        var hits = fetchLrcRedQuery(primaryQuery)
        if (hits.isEmpty() && artist.isNotBlank()) {
            hits = fetchLrcRedQuery(track.title)
        }
        if (lrcRedSearchCache.size > MAX_SEARCH_CACHE) {
            lrcRedSearchCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (lrcRedSearchCache.size > MAX_SEARCH_CACHE) lrcRedSearchCache.clear()
        }
        lrcRedSearchCache[key] = LrcRedSearchCache(hits, now + SEARCH_CACHE_TTL_MS)
        return hits
    }

    private fun fetchLrcRedQuery(query: String): List<LrcRedHit> {
        val body = httpGet("https://lrc.red/search.json?q=${enc(query)}") ?: return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(body).jsonObject["hits"]?.jsonArray ?: return@runCatching emptyList()
            arr.mapNotNull { el ->
                val obj = el.jsonObject
                val isrc = obj["isrc"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
                val artist = obj["artist"]?.jsonPrimitive?.content.orEmpty()
                val album = obj["album"]?.jsonPrimitive?.content
                val durMs = obj["duration"]?.jsonPrimitive?.content?.toDoubleOrNull()?.times(1000.0)?.roundToLong()
                LrcRedHit(isrc, title, artist, album, durMs)
            }
        }.getOrDefault(emptyList())
    }

    private fun matchedLrcRedHits(track: TrackQuery): List<LrcRedHit> {
        val hits = searchLrcRedHits(track)
        if (hits.isEmpty()) return emptyList()
        val cands = hits.map { h -> CatalogTrack(h.isrc, h.title, h.artist, h.album, h.durationMs, h.isrc) }
        val hitByIsrc = hits.associateBy { it.isrc }
        val best = TrackMatcher.best(track, cands)?.track
        val ranked = cands.mapNotNull { c ->
            val sc = TrackMatcher.score(track, c)
            if (sc >= 0.65f) c.id to sc else null
        }.sortedByDescending { it.second }.mapNotNull { hitByIsrc[it.first] }
        if (ranked.isNotEmpty()) return ranked
        return best?.let { listOfNotNull(hitByIsrc[it.id]) } ?: emptyList()
    }

    private fun fetchLrcRedTtml(primary: TrackQuery, fallback: TrackQuery?): String? {
        val hit = matchedLrcRedHits(primary).firstOrNull()
            ?: fallback?.let { matchedLrcRedHits(it).firstOrNull() }
            ?: return null
        return httpGet("https://lrc.red/s/${enc(hit.isrc)}.ttml")?.takeIf { it.contains("<p", ignoreCase = true) }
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
        val scripts = APPLE_INDEX_JS_REGEX.findAll(page).map { it.value }.distinct()
        for (path in scripts) {
            val script = httpGet("https://music.apple.com$path") ?: continue
            val token = APPLE_JWT_REGEX.findAll(script)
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

    /**
     * BetterLyrics TTML API (lyrics-api.boidu.dev).
     * Intentionally omits &al= because album name mismatches (e.g. "Divide" vs "÷ (Deluxe)")
     * trigger HTTP 401 on boidu.dev whereas s + a + d returns the exact 200 OK TTML.
     */
    private fun fetchBetterLyricsTtml(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        val params = buildString {
            append("s=").append(enc(track.title))
            if (artist.isNotEmpty()) append("&a=").append(enc(artist))
            if (durationSec > 0) append("&d=").append(durationSec)
        }
        val body = httpGet("https://lyrics-api.boidu.dev/getLyrics?$params") ?: return null
        return runCatching {
            json.parseToJsonElement(body).jsonObject["ttml"]?.jsonPrimitive?.content?.takeIf { it.contains("<p") }
        }.getOrNull()
    }

    /**
     * Deezer anonymous GraphQL lyrics (word-by-word synced when available, line-synced fallback).
     * Note: api.deezer.com/search returns empty in some regions (e.g. India), while
     * api.deezer.com/track/isrc:<isrc> works globally — so we fall back to cached lrc.red ISRCs.
     */
    private fun fetchDeezer(cleanTrack: TrackQuery, rawTrack: TrackQuery): Pair<List<LyricsTimingFixer.LyricLine>, String?>? {
        val trackId = findDeezerTrackId(cleanTrack, rawTrack) ?: return null
        val jwt = getDeezerAnonymousJwt() ?: return null
        val query = """query { track(trackId: "$trackId") { lyrics { text synchronizedLines { milliseconds line } synchronizedWordByWordLines { start words { start end word } } } } }"""
        val payload = buildJsonObject { put("query", query) }.toString()
        val resp = httpPost("https://pipe.deezer.com/api", payload, mapOf("Authorization" to "Bearer $jwt"))
        if (resp == null) {
            deezerJwt = null
            return null
        }
        return runCatching {
            val lyr = json.parseToJsonElement(resp).jsonObject["data"]?.jsonObject
                ?.get("track")?.jsonObject?.get("lyrics")?.jsonObject ?: return@runCatching null

            val wordArr = lyr["synchronizedWordByWordLines"]?.jsonArray
            if (!wordArr.isNullOrEmpty()) {
                val lines = wordArr.mapNotNull { el ->
                    val obj = el.jsonObject
                    val lineStartMs = obj["start"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                    val rawWords = obj["words"]?.jsonArray ?: return@mapNotNull null
                    val words = rawWords.mapNotNull { wEl ->
                        val wo = wEl.jsonObject
                        val wText = wo["word"]?.jsonPrimitive?.content?.trim().orEmpty()
                        if (wText.isEmpty()) return@mapNotNull null
                        val s = (wo["start"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: lineStartMs) / 1000.0
                        val e = (wo["end"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: (s * 1000.0 + 180.0)) / 1000.0
                        LyricsTimingFixer.Word(wText, s, maxOf(s + 0.06, e))
                    }
                    if (words.isEmpty()) return@mapNotNull null
                    LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, joinDeezerWords(words.map { it.text }), words)
                }
                if (lines.isNotEmpty()) return@runCatching lines to null
            }

            val syncArr = lyr["synchronizedLines"]?.jsonArray
            if (!syncArr.isNullOrEmpty()) {
                val lines = syncArr.mapNotNull { el ->
                    val obj = el.jsonObject
                    val ms = obj["milliseconds"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                    val line = obj["line"]?.jsonPrimitive?.content?.trim().orEmpty()
                    if (line.isEmpty()) null else LyricsTimingFixer.LyricLine(ms / 1000.0, line)
                }
                if (lines.isNotEmpty()) return@runCatching lines to null
            }

            val plain = lyr["text"]?.jsonPrimitive?.content?.replace("\r\n", "\n")?.trim()?.takeIf { it.isNotBlank() }
            plain?.let { emptyList<LyricsTimingFixer.LyricLine>() to it }
        }.getOrNull()
    }

    private fun findDeezerTrackId(cleanTrack: TrackQuery, rawTrack: TrackQuery): String? {
        // 1. Direct ISRC if Mochy provided one
        val explicitIsrc = rawTrack.isrc?.takeIf { it.isNotBlank() }
        if (explicitIsrc != null) {
            resolveDeezerIdByIsrc(explicitIsrc, rawTrack)?.let { return it }
        }
        // 2. Shared lrc.red ISRCs (works globally even where api.deezer.com/search is empty)
        val isrcs = matchedLrcRedHits(cleanTrack).map { it.isrc }.distinct().take(3)
        for (isrc in isrcs) {
            if (isrc.equals(explicitIsrc, ignoreCase = true)) continue
            resolveDeezerIdByIsrc(isrc, cleanTrack)?.let { return it }
        }
        // 3. Direct Deezer search fallback (works outside geo-filtered regions)
        val artist = cleanTrack.artists.firstOrNull().orEmpty()
        val body = httpGet("https://api.deezer.com/search?limit=5&q=${enc("${cleanTrack.title} $artist".trim())}") ?: return null
        return runCatching {
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return@runCatching null
            val cands = arr.mapNotNull { el ->
                val obj = el.jsonObject
                val id = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
                val art = obj["artist"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()
                val durMs = obj["duration"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L)
                CatalogTrack(id, title, art, durationMs = durMs)
            }
            TrackMatcher.best(cleanTrack, cands)?.track?.id
        }.getOrNull()
    }

    private fun resolveDeezerIdByIsrc(isrc: String, track: TrackQuery): String? {
        val body = httpGet("https://api.deezer.com/track/isrc:${enc(isrc)}") ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            val id = obj["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" } ?: return@runCatching null
            val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
            val art = obj["artist"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()
            val durMs = obj["duration"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L)
            if (title.isNotBlank()) {
                val cand = CatalogTrack(id, title, art, durationMs = durMs)
                if (track.durationMs != null && durMs != null && abs(track.durationMs!! - durMs) > 6_000L) return@runCatching null
                if (TrackMatcher.score(track, cand) < 0.55f) return@runCatching null
            }
            id
        }.getOrNull()
    }

    private fun getDeezerAnonymousJwt(): String? {
        val now = System.currentTimeMillis()
        deezerJwt?.takeIf { now < deezerJwtExpiryMs }?.let { return it }
        val body = httpGet("https://auth.deezer.com/login/anonymous?jo=p&rto=c") ?: return null
        val jwt = runCatching {
            json.parseToJsonElement(body).jsonObject["jwt"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        val expMs = jwtExpiryMs(jwt).takeIf { it > now } ?: (now + 5L * 60L * 1000L)
        deezerJwt = jwt
        deezerJwtExpiryMs = expMs - 30_000L
        return jwt
    }

    private fun joinDeezerWords(words: List<String>): String = buildString {
        for (raw in words) {
            val w = raw.trim()
            if (w.isEmpty()) continue
            val attached = w.first() in NO_SPACE_BEFORE ||
                (isNotEmpty() && isUnspacedScript(last()) && isUnspacedScript(w.first()))
            if (isNotEmpty() && !attached) append(' ')
            append(w)
        }
    }

    private fun isUnspacedScript(ch: Char): Boolean {
        val sc = Character.UnicodeScript.of(ch.code)
        return sc == Character.UnicodeScript.HAN ||
            sc == Character.UnicodeScript.HIRAGANA ||
            sc == Character.UnicodeScript.KATAKANA ||
            sc == Character.UnicodeScript.THAI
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

    /**
     * QQ Music:
     * 1. Primary: smartbox_new.fcg (avoids intermittent musicu.fcg req_code 2001 throttling).
     * 2. Fallback: musicu.fcg WITHOUT comm object (matches Mochy's legacy QQMusic.kt).
     */
    private fun fetchQqMusic(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val queryStr = "${track.title} $artist".trim()
        val qqHeaders = mapOf("Referer" to "https://y.qq.com/")

        // 1. Primary smartbox GET
        val sbBody = httpGet("https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg?key=${enc(queryStr)}&format=json", qqHeaders)
        val sbMid = sbBody?.let { raw ->
            runCatching {
                val items = json.parseToJsonElement(raw).jsonObject["data"]?.jsonObject
                    ?.get("song")?.jsonObject?.get("itemlist")?.jsonArray ?: return@runCatching null
                val cands = items.mapNotNull { el ->
                    val obj = el.jsonObject
                    val mid = obj["mid"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                    val singer = obj["singer"]?.jsonPrimitive?.content.orEmpty().replace("/", ", ")
                    CatalogTrack(mid, name, singer)
                }
                TrackMatcher.best(track, cands)?.track?.id
            }.getOrNull()
        }
        if (sbMid != null) {
            fetchQqLyricByMid(sbMid, qqHeaders)?.let { return it }
        }

        // 2. Fallback musicu.fcg WITHOUT comm
        val payload = buildJsonObject {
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
        val search = httpPost("https://u.y.qq.com/cgi-bin/musicu.fcg", payload, qqHeaders) ?: return null
        val matched = runCatching {
            val list = json.parseToJsonElement(search).jsonObject["req"]?.jsonObject
                ?.get("data")?.jsonObject?.get("body")?.jsonObject
                ?.get("song")?.jsonObject?.get("list")?.jsonArray ?: return@runCatching null
            val cands = list.mapNotNull { el ->
                val obj = el.jsonObject
                val mid = obj["mid"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                val singers = obj["singer"]?.jsonArray?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }?.joinToString(", ").orEmpty()
                val album = obj["album"]?.jsonObject?.get("name")?.jsonPrimitive?.content
                val durMs = obj["interval"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L)
                CatalogTrack(mid, name, singers, album, durMs)
            }
            TrackMatcher.best(track, cands)?.track?.id
        }.getOrNull() ?: return null
        return fetchQqLyricByMid(matched, qqHeaders)
    }

    private fun fetchQqLyricByMid(mid: String, headers: Map<String, String>): String? {
        val resp = httpGet(
            "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=${enc(mid)}&format=json&nobase64=1",
            headers,
        ) ?: return null
        val raw = runCatching {
            json.parseToJsonElement(resp).jsonObject["lyric"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        return cleanQqLyrics(decodeHtmlEntities(raw))
    }

    private fun cleanQqLyrics(lrc: String): String? {
        val cleaned = lrc.lines().filter { line ->
            val t = line.trim()
            if (t.isEmpty()) return@filter false
            val body = LRC_TIME_PREFIX_REGEX.replace(t, "").trim()
            if (body.isEmpty()) return@filter true
            !QQ_CREDIT_REGEX.containsMatchIn(body)
        }.joinToString("\n").trim()
        return cleaned.takeIf { it.isNotBlank() }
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

    /**
     * Musixmatch macro.subtitles.get with honeypot protection:
     * Musixmatch currently returns an all-zero user_token ("000000...") for unsigned desktop
     * calls, which serves fake tracks ("NOKIA"/"Casual") and gibberish lyrics ("Wob gopini den").
     * We reject zeroed tokens immediately, cache the block briefly, and strictly validate metadata.
     */
    private fun fetchMusixmatch(track: TrackQuery): String? {
        val token = getOrRefreshMusixmatchToken() ?: return null
        val artist = track.artists.firstOrNull().orEmpty()
        val durSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        val params = buildString {
            append("app_id=web-desktop-app-v1.0&usertoken=").append(enc(token))
            append("&q_track=").append(enc(track.title))
            if (artist.isNotEmpty()) append("&q_artist=").append(enc(artist))
            if (durSec > 0) append("&q_duration=").append(durSec)
            append("&subtitle_format=lrc&format=json")
        }
        val headers = mapOf("Cookie" to "x-mxm-user-id=")
        val body = httpGet("https://apic-desktop.musixmatch.com/ws/1.1/macro.subtitles.get?$params", headers) ?: return null
        return runCatching {
            val calls = json.parseToJsonElement(body).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("macro_calls")?.jsonObject ?: return@runCatching null
            val matchedTrack = calls["matcher.track.get"]?.jsonObject?.get("message")?.jsonObject
                ?.get("body")?.jsonObject?.get("track")?.jsonObject ?: return@runCatching null
            val cand = CatalogTrack(
                id = matchedTrack["track_id"]?.jsonPrimitive?.content.orEmpty(),
                title = matchedTrack["track_name"]?.jsonPrimitive?.content.orEmpty(),
                artist = matchedTrack["artist_name"]?.jsonPrimitive?.content.orEmpty(),
                album = matchedTrack["album_name"]?.jsonPrimitive?.content,
                durationMs = matchedTrack["track_length"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L),
            )
            if (cand.title.isBlank() || TrackMatcher.score(track, cand) < 0.68f) return@runCatching null

            val subList = calls["track.subtitles.get"]?.jsonObject?.get("message")?.jsonObject
                ?.get("body")?.jsonObject?.get("subtitle_list")?.jsonArray
            val synced = subList?.firstOrNull()?.jsonObject?.get("subtitle")?.jsonObject
                ?.get("subtitle_body")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            if (synced != null) return@runCatching synced

            calls["track.lyrics.get"]?.jsonObject?.get("message")?.jsonObject
                ?.get("body")?.jsonObject?.get("lyrics")?.jsonObject
                ?.get("lyrics_body")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?.substringBefore("*******")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun getOrRefreshMusixmatchToken(): String? {
        val now = System.currentTimeMillis()
        if (now < mxmBlockedUntilMs) return null
        val cached = SmoothLyricsConfig.musixmatchUserToken
        if (isValidMxmToken(cached) && now < SmoothLyricsConfig.musixmatchTokenExpiryMs) return cached
        val resp = httpGet(
            "https://apic-desktop.musixmatch.com/ws/1.1/token.get?app_id=web-desktop-app-v1.0",
            mapOf("Cookie" to "x-mxm-user-id="),
        ) ?: return null
        val token = runCatching {
            json.parseToJsonElement(resp).jsonObject["message"]?.jsonObject
                ?.get("body")?.jsonObject?.get("user_token")?.jsonPrimitive?.content
        }.getOrNull()
        if (!isValidMxmToken(token)) {
            SmoothLyricsConfig.musixmatchUserToken = ""
            SmoothLyricsConfig.musixmatchTokenExpiryMs = 0L
            mxmBlockedUntilMs = now + 10L * 60L * 1000L
            log("Musixmatch returned invalid/honeypot token; pausing for 10m")
            return null
        }
        SmoothLyricsConfig.musixmatchUserToken = token!!
        SmoothLyricsConfig.musixmatchTokenExpiryMs = now + 50L * 60L * 1000L
        return token
    }

    private fun isValidMxmToken(token: String?): Boolean {
        if (token.isNullOrBlank()) return false
        if (token == "UpgradeOnlyUpgradeOnlyUpgradeOnlyUpgradeOnly") return false
        if (token.all { it == '0' }) return false
        return token.length >= 20
    }

    private fun fetchSimpMusic(track: TrackQuery): String? {
        val now = System.currentTimeMillis()
        if (now < simpMusicBlockedUntilMs) return null
        val vid = track.videoId?.takeIf { it.isNotBlank() } ?: return null
        val res = httpGetWithCode(
            "https://api-lyrics.simpmusic.org/v1/${enc(vid)}",
            mapOf("User-Agent" to "SimpMusicLyrics/1.0"),
        ) ?: return null
        if (res.first == 403) {
            simpMusicBlockedUntilMs = now + 2L * 60L * 1000L
            return null
        }
        val body = res.second ?: return null
        return runCatching {
            val arr = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: return@runCatching null
            arr.firstOrNull()?.jsonObject?.get("syncedLyrics")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: arr.firstOrNull()?.jsonObject?.get("plainLyrics")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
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
        val blocks = GENIUS_CONTAINER_REGEX.findAll(html).map { m ->
            decodeHtmlEntities(
                m.groupValues[1]
                    .replace(BR_TAG_REGEX, "\n")
                    .replace(ANY_HTML_TAG_REGEX, ""),
            )
        }.toList()
        return blocks.joinToString("\n").lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !(it.startsWith("[") && it.endsWith("]") && it.length < 40) }
            .joinToString("\n")
            .takeIf { it.isNotBlank() }
    }

    private fun decodeHtmlEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&#10;", "\n")
        .replace("&#58;", ":")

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
            put("User-Agent", h?.userAgent ?: "Mochy (+https://github.com/realidkroo/Mochy-Music)")
            put("Accept", "application/json, text/plain, */*")
            putAll(headers)
        }
        if (h != null) {
            val resp = h.http(HttpRequest(url = url, headers = allHeaders))
            val body = if (resp.code in 200..299) resp.body.decodeToString() else null
            resp.code to body
        } else {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 3500
                conn.readTimeout = 4500
                for ((k, v) in allHeaders) conn.setRequestProperty(k, v)
                val code = conn.responseCode
                val body = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else null
                code to body
            } finally {
                conn.disconnect()
            }
        }
    }.getOrNull()

    private fun httpPost(url: String, jsonBody: String, headers: Map<String, String> = emptyMap()): String? = runCatching {
        val h = host
        val allHeaders = buildMap {
            put("User-Agent", h?.userAgent ?: "Mochy (+https://github.com/realidkroo/Mochy-Music)")
            put("Content-Type", "application/json")
            putAll(headers)
        }
        if (h != null) {
            val resp = h.http(HttpRequest(url = url, method = "POST", headers = allHeaders, body = jsonBody.toByteArray(Charsets.UTF_8)))
            if (resp.code !in 200..299) return@runCatching null
            resp.body.decodeToString()
        } else {
            val conn = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 3500
                conn.readTimeout = 4500
                for ((k, v) in allHeaders) conn.setRequestProperty(k, v)
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }.getOrNull()

    private fun log(msg: String) {
        runCatching { host?.log("[SmoothLyrics] $msg") }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    companion object {
        const val ID_APPLE_DIRECT = "smooth-apple-music"
        const val ID_LRCRED = "smooth-lrc-red"
        const val ID_UNISON = "smooth-unison"
        const val ID_LYRICSPLUS = "smooth-lyricsplus"
        const val ID_BETTERLYRICS = "smooth-betterlyrics"
        const val ID_DEEZER = "smooth-deezer"
        const val ID_NETEASE = "smooth-netease"
        const val ID_KUGOU = "smooth-kugou"
        const val ID_QQMUSIC = "smooth-qqmusic"
        const val ID_MUSIXMATCH = "smooth-musixmatch"
        const val ID_SIMPMUSIC = "smooth-simpmusic"
        const val ID_LRCLIB = "smooth-lrclib"
        const val ID_GENIUS = "smooth-genius"

        private const val TEST_PROVIDER_TIMEOUT_MS = 6_000L
        private const val HIT_CACHE_TTL_MS = 30L * 60L * 1000L
        private const val MISS_CACHE_TTL_MS = 2L * 60L * 1000L
        private const val SEARCH_CACHE_TTL_MS = 15L * 60L * 1000L
        private const val MAX_RESULT_CACHE = 200
        private const val MAX_SEARCH_CACHE = 150
        private const val NO_SPACE_BEFORE = ",.!?;:)]}…"

        private val SYNCED_LINE_START_REGEX = Regex("""^\[\d{1,2}:\d{2}\.\d{2,3}\]""")
        private val SYNCED_LINE_MULTI_REGEX = Regex("""^\[\d{1,2}:\d{2}\.\d{2,3}\]""", RegexOption.MULTILINE)
        private val STANDARD_LRC_REGEX = Regex("""^\[(\d{1,2}):(\d{2}\.\d{2,3})\](.*)$""")
        private val ENHANCED_TAG_REGEX = Regex("""<\d{1,2}:\d{2}\.\d{2,3}>""")
        private val CLEAN_BRACKETS_REGEX = Regex("""\s*[(\[]\s*(?:from|feat\.?|ft\.?|featuring|original motion picture|soundtrack|official|lyric|audio|video|anniversary edition)[^)\]]*[)\]]""", RegexOption.IGNORE_CASE)
        private val CLEAN_SUFFIX_REGEX = Regex("""\s*-\s*(?:from\s+".*"|single|remaster(?:ed)?(?:\s+\d{4})?)\s*$""", RegexOption.IGNORE_CASE)
        private val APPLE_INDEX_JS_REGEX = Regex("""/assets/index(?:-legacy)?[~-][a-zA-Z0-9_-]+\.js""")
        private val APPLE_JWT_REGEX = Regex("""eyJ[a-zA-Z0-9_-]+\.eyJ[a-zA-Z0-9_-]+\.[a-zA-Z0-9_-]+""")
        private val LRC_TIME_PREFIX_REGEX = Regex("""^(?:\[\d{1,2}:\d{2}(?:\.\d{1,3})?\])+""")
        private val QQ_CREDIT_REGEX = Regex("""^(?:(?:Lyrics|Composed|Arranged|Produced|Mixed|Mastered|Vocal|Music|Words)\s+by\s*[:：]|(?:作?词|作?曲|编曲|制作人?|混音|母带|录音|监制|发行|出品|OP|SP)\s*[:：])""", RegexOption.IGNORE_CASE)
        private val GENIUS_CONTAINER_REGEX = Regex("""data-lyrics-container="true"[^>]*>(.*?)</div>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        private val BR_TAG_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val ANY_HTML_TAG_REGEX = Regex("""<[^>]+>""")
    }
}
