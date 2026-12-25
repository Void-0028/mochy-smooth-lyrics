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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Smooth Lyrics v3.3.0
 *
 * - 16 providers (1 Smart Auto Parallel + 15 individual sources):
 *     Smooth Auto (Parallel), Apple Music Direct, lrc.red, Unison, LyricsPlus/YouLyPlus,
 *     BetterLyrics TTML, amll-ttml-db, Deezer (anonymous word-sync), NetEase YRC, KuGou KRC,
 *     QQ Music, Musixmatch, SimpMusic, LrcLib, Genius Plain, lyrics.ovh Plain.
 * - Parallel-first engine: Smooth Auto (Parallel) races all healthy providers simultaneously,
 *   returns the highest-priority word-synced hit quickly (with short grace window for top tier),
 *   and lets every other provider keep finishing into resultCache so Switch Provider is instant (0ms).
 * - Fixed Apple Music Direct: full Chrome web-player headers (Origin + Referer + Chrome UA),
 *   Media-User-Token cleanup/URL-decoding, auto-detected user storefront (/v1/me/storefront),
 *   %20 encoding, /syllable-lyrics -> /lyrics fallback, and 401 refresh retry.
 * - Fixed Genius Plain parser: real <div>-depth walker + strips data-exclude-from-selection headers
 *   (fixes "46 ContributorsTranslationsPortuguês..." bug).
 * - Added lyrics.ovh Plain fallback #2 (live-verified English, Hindi, Malayalam).
 * - Added amll-ttml-db syllable-synced TTML (3,540-song index cached 6h in memory).
 * - Parallelized Deezer cold-start anonymous JWT fetch alongside ISRC lookup.
 */
class SmoothLyricsModule : MultiLyricsModule, LyricsModule, ModuleFields, ModuleArt {
    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Lyrics)

    override val icon: String = "https://raw.githubusercontent.com/Void-0028/mochy-smooth-lyrics/main/icons/smooth-lyrics.png"

    override val info = ModuleInfo(
        id = "smooth-lyrics",
        name = "Smooth Lyrics (Multi-Source)",
        description = "Parallel auto-picker + 15 individual providers (Apple Music, lrc.red, Deezer, AMLL, BetterLyrics, LyricsPlus, Unison, NetEase, KuGou, QQ, LrcLib, Genius, lyrics.ovh) with fixed word end times & hybrid romanization.",
        version = "3.3.0",
        author = "Community",
        sourceUrl = "https://github.com/Void-0028/mochy-smooth-lyrics",
    )

    override val lyricsProviders: List<LyricsProviderDescriptor> = listOf(
        LyricsProviderDescriptor(ID_AUTO_PARALLEL, "Smooth Auto (Parallel)", 5, projectName = "Smooth Lyrics", websiteUrl = "https://github.com/Void-0028/mochy-smooth-lyrics"),
        LyricsProviderDescriptor(ID_APPLE_DIRECT, "Apple Music Direct (Fixed)", 10, projectName = "Apple Music", websiteUrl = "https://music.apple.com"),
        LyricsProviderDescriptor(ID_LRCRED, "lrc.red (Fixed)", 15, projectName = "lrc.red", websiteUrl = "https://lrc.red"),
        LyricsProviderDescriptor(ID_UNISON, "Unison (Fixed)", 20, projectName = "Unison by BetterLyrics", websiteUrl = "https://unison.betterlyrics.org"),
        LyricsProviderDescriptor(ID_LYRICSPLUS, "LyricsPlus / YouLyPlus (Fixed)", 30, projectName = "LyricsPlus", websiteUrl = "https://github.com/ibratabian17/LyricsPlus"),
        LyricsProviderDescriptor(ID_BETTERLYRICS, "BetterLyrics TTML (Fixed)", 40, projectName = "BetterLyrics", websiteUrl = "https://better-lyrics.boidu.dev"),
        LyricsProviderDescriptor(ID_AMLL_TTML, "AMLL TTML DB (Fixed)", 42, projectName = "AMLL TTML DB", websiteUrl = "https://github.com/Steve-xmh/amll-ttml-db"),
        LyricsProviderDescriptor(ID_DEEZER, "Deezer (Fixed)", 45, projectName = "Deezer", websiteUrl = "https://www.deezer.com"),
        LyricsProviderDescriptor(ID_NETEASE, "NetEase YRC (Fixed)", 50, projectName = "NetEase Cloud Music", websiteUrl = "https://music.163.com"),
        LyricsProviderDescriptor(ID_KUGOU, "KuGou KRC (Fixed)", 60, projectName = "KuGou", websiteUrl = "https://www.kugou.com"),
        LyricsProviderDescriptor(ID_QQMUSIC, "QQ Music (Fixed)", 70, projectName = "QQ Music", websiteUrl = "https://y.qq.com"),
        LyricsProviderDescriptor(ID_MUSIXMATCH, "Musixmatch (Fixed)", 80, projectName = "Musixmatch", websiteUrl = "https://www.musixmatch.com"),
        LyricsProviderDescriptor(ID_SIMPMUSIC, "SimpMusic (Fixed)", 90, projectName = "SimpMusic", websiteUrl = "https://github.com/maxrave-dev/SimpMusic"),
        LyricsProviderDescriptor(ID_LRCLIB, "LrcLib (Fixed)", 100, projectName = "LRCLIB", websiteUrl = "https://lrclib.net"),
        LyricsProviderDescriptor(ID_GENIUS, "Genius Plain (Fixed)", 110, isLastResort = true, projectName = "Genius", websiteUrl = "https://genius.com"),
        LyricsProviderDescriptor(ID_LYRICS_OVH, "lyrics.ovh Plain (Fixed)", 115, isLastResort = true, projectName = "lyrics.ovh", websiteUrl = "https://lyrics.ovh"),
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
            description = "Enables Apple Music Direct (Fixed). Auto-detects your storefront (e.g. IN/US) and auto-fetches Developer Token.",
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
    private data class AmllEntry(val file: String, val title: String, val artist: String, val album: String?)
    private data class RaceOutcome(val id: String, val tier: Int, val rank: Int, val text: String?)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val resultCache = ConcurrentHashMap<String, CacheEntry>()
    private val lrcRedSearchCache = ConcurrentHashMap<String, LrcRedSearchCache>()
    private val prefetchedSongs = ConcurrentHashMap<String, Long>()
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var amllIndex: List<AmllEntry> = emptyList()
    @Volatile
    private var amllIndexExpiresAtMs: Long = 0L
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
        values["apple_music_media_user_token"]?.let {
            SmoothLyricsConfig.appleMusicMediaUserToken = normalizeCookieToken(it)
            SmoothLyricsConfig.appleStorefront = ""
        }
        values["apple_music_dev_token"]?.let { SmoothLyricsConfig.appleMusicDevTokenOverride = it.trim() }
        resultCache.clear()
        prefetchedSongs.clear()
        mxmBlockedUntilMs = 0L
        simpMusicBlockedUntilMs = 0L
    }

    /** "Test the module" delegates directly to our parallel priority-race engine. */
    override suspend fun lyrics(track: TrackQuery): String? = fetchAutoParallel(track)

    override suspend fun lyricsFrom(providerId: String, track: TrackQuery): String? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null

        if (providerId == ID_AUTO_PARALLEL) {
            return fetchAutoParallel(track)
        }

        // Kick off non-blocking parallel prefetch for all sibling providers so
        // Mochy's sequential fallback & Switch Provider picker hit cache in 0ms.
        launchBackgroundPrefetch(track, skipId = providerId)
        return fetchSingleCached(providerId, track)
    }

    /**
     * Launches all 15 individual providers simultaneously on [prefetchScope] (so slower
     * providers keep finishing into [resultCache] even after the winner returns early).
     * Picks the best hit quickly by priority tier:
     *   - Tier 3 (word/syllable-synced) > Tier 2 (line-synced) > Tier 1 (plain)
     *   - High-priority word-sync returns immediately; mid-tier word-sync waits up to 350ms
     *     for higher-priority sources to land.
     *   - Line-sync waits up to 2.5s for any word-sync before returning.
     */
    private suspend fun fetchAutoParallel(track: TrackQuery): String? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null

        val autoCacheKey = buildCacheKey(ID_AUTO_PARALLEL, track)
        val now = System.currentTimeMillis()
        resultCache[autoCacheKey]?.let { entry ->
            if (now < entry.expiresAtMs) return entry.value
            resultCache.remove(autoCacheKey)
        }

        val channel = Channel<RaceOutcome>(capacity = Channel.UNLIMITED)
        val activeIds = INDIVIDUAL_PRIORITY
        var remaining = activeIds.size

        for ((rank, id) in activeIds.withIndex()) {
            prefetchScope.launch {
                val res = withTimeoutOrNull(PER_PROVIDER_TIMEOUT_MS) {
                    runCatching { fetchSingleCached(id, track) }.getOrNull()
                }?.takeIf { it.isNotBlank() }
                val tier = if (res != null) syncTierOf(res) else 0
                channel.trySend(RaceOutcome(id, tier, rank, res))
            }
        }

        var bestWord: RaceOutcome? = null
        var bestLine: RaceOutcome? = null
        var bestPlain: RaceOutcome? = null
        val startMs = System.currentTimeMillis()
        var wordGraceDeadlineMs = Long.MAX_VALUE

        while (remaining > 0) {
            val elapsedMs = System.currentTimeMillis() - startMs
            val hardLeft = (AUTO_HARD_TIMEOUT_MS - elapsedMs).coerceAtLeast(1L)
            val waitMs = when {
                bestWord != null -> (wordGraceDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L).coerceAtMost(hardLeft)
                bestLine != null && elapsedMs < AUTO_WORD_WAIT_MS -> (AUTO_WORD_WAIT_MS - elapsedMs).coerceAtMost(hardLeft)
                bestLine != null -> 0L
                else -> hardLeft
            }
            if (waitMs <= 0L) break

            val event = withTimeoutOrNull(waitMs) { channel.receive() } ?: break
            remaining--
            val txt = event.text ?: continue
            when (event.tier) {
                3 -> {
                    val cur = bestWord
                    if (cur == null || event.rank < cur.rank) bestWord = event
                    // Top-tier word sync (Apple Direct / lrc.red / Unison / LyricsPlus / BetterLyrics)
                    // with rank <= 4 returns instantly once Apple Direct isn't expected or already done
                    if (event.rank == 0 || (event.rank <= 2 && SmoothLyricsConfig.appleMusicMediaUserToken.isBlank())) {
                        break
                    }
                    if (wordGraceDeadlineMs == Long.MAX_VALUE) {
                        wordGraceDeadlineMs = System.currentTimeMillis() + WORD_GRACE_WINDOW_MS
                    }
                }
                2 -> {
                    val cur = bestLine
                    if (cur == null || event.rank < cur.rank) bestLine = event
                }
                1 -> {
                    val cur = bestPlain
                    if (cur == null || event.rank < cur.rank) bestPlain = event
                }
            }
        }

        val winner = bestWord ?: bestLine ?: bestPlain
        if (winner != null) {
            log("AutoParallel winner for '${track.title}': ${winner.id} (tier=${winner.tier}, ${System.currentTimeMillis() - startMs}ms)")
            putResultCache(autoCacheKey, winner.text)
        } else if (remaining == 0) {
            putResultCache(autoCacheKey, null)
        }
        return winner?.text
    }

    private fun launchBackgroundPrefetch(track: TrackQuery, skipId: String) {
        val songKey = songPrefetchKey(track)
        val now = System.currentTimeMillis()
        val prev = prefetchedSongs[songKey]
        if (prev != null && now < prev) return
        if (prefetchedSongs.size > MAX_SEARCH_CACHE) {
            prefetchedSongs.entries.removeIf { now >= it.value }
        }
        prefetchedSongs[songKey] = now + PREFETCH_COOLDOWN_MS

        // Pre-warm all healthy non-last-resort providers + Genius in parallel (skip slow lyrics.ovh unless needed)
        for (id in INDIVIDUAL_PRIORITY) {
            if (id == skipId || id == ID_LYRICS_OVH) continue
            prefetchScope.launch {
                withTimeoutOrNull(PER_PROVIDER_TIMEOUT_MS) {
                    runCatching { fetchSingleCached(id, track) }
                }
            }
        }
    }

    private suspend fun fetchSingleCached(providerId: String, track: TrackQuery): String? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null

        val modeId = SmoothLyricsConfig.timingMode
        val romModeId = SmoothLyricsConfig.romanizeMode
        val preserveAgents = SmoothLyricsConfig.preserveAgents
        val cacheKey = buildCacheKey(providerId, track)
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
            ID_AMLL_TTML -> fetchAmllTtml(cleanTrack)?.let { formatTtml(it, mode, romMode, preserveAgents) }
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
            ID_GENIUS -> fetchGeniusPlain(cleanTrack)?.let { romanizePlainIfNeeded(it, romMode) }
            ID_LYRICS_OVH -> fetchLyricsOvhPlain(cleanTrack)?.let { romanizePlainIfNeeded(it, romMode) }
            else -> null
        }

        putResultCache(cacheKey, result)
        return result
    }

    private fun romanizePlainIfNeeded(plain: String, romMode: HybridRomanizer.Mode): String? {
        if (romMode == HybridRomanizer.Mode.OFF) return plain
        val lines = plain.lines().map { LyricsTimingFixer.LyricLine(0.0, it) }
        return HybridRomanizer.romanizeLines(lines, romMode) { httpGet(it) }
            .joinToString("\n") { it.text }.takeIf { it.isNotBlank() }
    }

    private fun syncTierOf(text: String): Int {
        val lines = text.lines()
        val pipeWordLines = lines.count { it.startsWith("<") && it.endsWith(">") && ":" in it && "|" in it }
        if (pipeWordLines >= 3) return 3
        val syncedLines = lines.count { SYNCED_LINE_START_REGEX.containsMatchIn(it.trim()) }
        if (syncedLines >= 3) return 2
        return 1
    }

    private fun buildCacheKey(providerId: String, track: TrackQuery): String {
        val artistKey = track.artists.firstOrNull().orEmpty().trim().lowercase()
        val durSec = track.durationMs?.div(1000L) ?: 0L
        return "$providerId|${track.title.trim().lowercase()}|$artistKey|$durSec|${track.videoId.orEmpty()}|${SmoothLyricsConfig.timingMode}|${SmoothLyricsConfig.romanizeMode}|${SmoothLyricsConfig.preserveAgents}"
    }

    private fun songPrefetchKey(track: TrackQuery): String {
        val artistKey = track.artists.firstOrNull().orEmpty().trim().lowercase()
        val durSec = track.durationMs?.div(1000L) ?: 0L
        return "${track.title.trim().lowercase()}|$artistKey|$durSec|${track.videoId.orEmpty()}"
    }

    private fun putResultCache(key: String, value: String?) {
        val now = System.currentTimeMillis()
        if (resultCache.size > MAX_RESULT_CACHE) {
            resultCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (resultCache.size > MAX_RESULT_CACHE) resultCache.clear()
        }
        val ttl = if (value != null) HIT_CACHE_TTL_MS else MISS_CACHE_TTL_MS
        resultCache[key] = CacheEntry(value, now + ttl)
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

    /** Strips quotes/whitespace, optional cookie prefix, and URL-decodes copied cookie values. */
    private fun normalizeCookieToken(raw: String): String {
        var t = raw.trim().trim('"', '\'')
        if (t.startsWith("media-user-token=", ignoreCase = true)) {
            t = t.substringAfter('=').trim().trim('"', '\'')
        }
        if ('%' in t) {
            t = runCatching { URLDecoder.decode(t.replace("+", "%2B"), "UTF-8") }.getOrDefault(t)
        }
        return t
    }

    /** Returns manual override or auto-fetched Apple Music public JWT using Chrome web headers. */
    private fun getAppleDevToken(forceRefresh: Boolean = false): String? {
        val override = SmoothLyricsConfig.appleMusicDevTokenOverride
        if (override.isNotBlank()) return override
        if (!forceRefresh) {
            val cached = SmoothLyricsConfig.cachedAppleDevToken
            if (cached.isNotBlank() && jwtExpiryMs(cached) > System.currentTimeMillis() + 60_000L) {
                return cached
            }
        }
        val page = httpGet("https://music.apple.com/us/new", APPLE_WEB_HEADERS) ?: return null
        val scripts = APPLE_INDEX_JS_REGEX.findAll(page).map { it.value }.distinct()
        for (path in scripts) {
            val script = httpGet("https://music.apple.com$path", APPLE_WEB_HEADERS) ?: continue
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
        log("Apple Music Developer Token auto-fetch failed")
        return null
    }

    private fun resolveAppleStorefront(headers: Map<String, String>): String? {
        SmoothLyricsConfig.appleStorefront.takeIf { it.length == 2 }?.let { return it }
        val res = httpGetWithCode("https://amp-api.music.apple.com/v1/me/storefront", headers) ?: return null
        if (res.first != 200 || res.second == null) {
            log("Apple Music storefront lookup HTTP ${res.first}")
            return null
        }
        val sf = runCatching {
            json.parseToJsonElement(res.second!!).jsonObject["data"]?.jsonArray
                ?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content?.lowercase()
        }.getOrNull()?.takeIf { it.length == 2 }
        if (sf != null) {
            SmoothLyricsConfig.appleStorefront = sf
            log("Apple Music storefront detected: ${sf.uppercase()}")
        }
        return sf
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

    /**
     * Apple Music Direct TTML (syllable-lyrics -> lyrics fallback).
     * Mirrors Mochy's official AppleMusicModule headers (Origin + Referer + Chrome UA),
     * normalizes Media-User-Token, resolves the user's real storefront (/v1/me/storefront),
     * tries [userStorefront, "us"], and refreshes the public JWT once on 401.
     */
    private fun fetchAppleMusicDirect(track: TrackQuery, retried: Boolean = false): String? {
        val mediaUserToken = normalizeCookieToken(SmoothLyricsConfig.appleMusicMediaUserToken)
        if (mediaUserToken.isBlank()) return null
        val devToken = getAppleDevToken(forceRefresh = retried) ?: return null

        val headers = APPLE_WEB_HEADERS + mapOf(
            "Authorization" to "Bearer $devToken",
            "Media-User-Token" to mediaUserToken,
            "Accept-Language" to "en-US,en;q=0.9",
        )

        val userSf = resolveAppleStorefront(headers)
        val storefronts = listOfNotNull(userSf, "us").distinct()
        val artist = track.artists.firstOrNull().orEmpty()
        val term = enc20(listOfNotNull(track.title, artist.takeIf { it.isNotBlank() }).joinToString(" "))

        for (sf in storefronts) {
            val searchUrl = "https://amp-api.music.apple.com/v1/catalog/$sf/search?term=$term&types=songs&limit=5&l=en-US"
            val searchRes = httpGetWithCode(searchUrl, headers) ?: continue
            if (searchRes.first == 401) {
                log("Apple Music search HTTP 401 (sf=$sf)")
                if (!retried && SmoothLyricsConfig.appleMusicDevTokenOverride.isBlank()) {
                    return fetchAppleMusicDirect(track, retried = true)
                }
                return null
            }
            if (searchRes.first != 200 || searchRes.second == null) {
                log("Apple Music search HTTP ${searchRes.first} (sf=$sf)")
                continue
            }

            val candidates = runCatching {
                val arr = json.parseToJsonElement(searchRes.second!!).jsonObject["results"]?.jsonObject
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

            val matched = TrackMatcher.best(track, candidates)?.track ?: continue
            for (endpoint in listOf("syllable-lyrics", "lyrics")) {
                val lyrUrl = "https://amp-api.music.apple.com/v1/catalog/$sf/songs/${matched.id}/$endpoint?l=en-US"
                val lyrRes = httpGetWithCode(lyrUrl, headers) ?: continue
                if (lyrRes.first == 401 && !retried && SmoothLyricsConfig.appleMusicDevTokenOverride.isBlank()) {
                    return fetchAppleMusicDirect(track, retried = true)
                }
                if (lyrRes.first != 200 || lyrRes.second == null) {
                    if (endpoint == "syllable-lyrics" && lyrRes.first != 404) {
                        log("Apple Music $endpoint HTTP ${lyrRes.first} (sf=$sf, id=${matched.id})")
                    }
                    continue
                }
                val ttml = runCatching {
                    json.parseToJsonElement(lyrRes.second!!).jsonObject["data"]?.jsonArray
                        ?.firstOrNull()?.jsonObject?.get("attributes")?.jsonObject
                        ?.get("ttml")?.jsonPrimitive?.content?.takeIf { it.contains("<p", ignoreCase = true) }
                }.getOrNull()
                if (ttml != null) return ttml
            }
        }
        return null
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

    /** BetterLyrics TTML API — omits &al= to avoid HTTP 401 on album name mismatches. */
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

    /** AMLL TTML DB (3,540 syllable-synced TTML files, index cached 6h in memory). */
    private fun loadAmllIndex(): List<AmllEntry> {
        val now = System.currentTimeMillis()
        val current = amllIndex
        if (current.isNotEmpty() && now < amllIndexExpiresAtMs) return current
        val body = httpGet("https://raw.githubusercontent.com/Steve-xmh/amll-ttml-db/main/metadata/raw-lyrics-index.jsonl")
            ?: return current
        val parsed = runCatching {
            body.lineSequence().mapNotNull { line ->
                val t = line.trim()
                if (t.isEmpty()) return@mapNotNull null
                val obj = json.parseToJsonElement(t).jsonObject
                val file = obj["rawLyricFile"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val meta = obj["metadata"]?.jsonArray ?: return@mapNotNull null
                var title = ""
                var album: String? = null
                val artists = mutableListOf<String>()
                for (pairEl in meta) {
                    val pair = pairEl.jsonArray
                    val k = pair.getOrNull(0)?.jsonPrimitive?.content ?: continue
                    val vals = pair.getOrNull(1)?.jsonArray ?: continue
                    when (k) {
                        "musicName" -> title = vals.firstOrNull()?.jsonPrimitive?.content.orEmpty()
                        "artists" -> vals.forEach { v -> v.jsonPrimitive.content.takeIf { it.isNotBlank() }?.let(artists::add) }
                        "album" -> album = vals.firstOrNull()?.jsonPrimitive?.content
                    }
                }
                if (title.isBlank()) null else AmllEntry(file, title, artists.joinToString(", "), album)
            }.toList()
        }.getOrDefault(emptyList())
        if (parsed.isNotEmpty()) {
            amllIndex = parsed
            amllIndexExpiresAtMs = now + AMLL_INDEX_TTL_MS
        }
        return parsed
    }

    private fun fetchAmllTtml(track: TrackQuery): String? {
        val index = loadAmllIndex()
        if (index.isEmpty()) return null
        val normTitle = track.title.lowercase()
        val normArtist = track.artists.firstOrNull().orEmpty().lowercase()
        // Fast pre-filter before full TrackMatcher scoring
        val shortlisted = index.filter { e ->
            val et = e.title.lowercase()
            et == normTitle || et.contains(normTitle) || normTitle.contains(et)
        }.ifEmpty {
            if (normArtist.length < 3) return null
            index.filter { it.artist.lowercase().contains(normArtist) }
        }.take(20)
        if (shortlisted.isEmpty()) return null

        val cands = shortlisted.map { e -> CatalogTrack(e.file, e.title, e.artist, e.album) }
        val matched = TrackMatcher.best(track, cands)?.track ?: return null
        return httpGet("https://raw.githubusercontent.com/Steve-xmh/amll-ttml-db/main/raw-lyrics/${enc20(matched.id)}")
            ?.takeIf { it.contains("<p", ignoreCase = true) }
    }

    /**
     * Deezer anonymous GraphQL lyrics (word-by-word synced when available).
     * Parallelizes cold-start JWT fetch alongside track ID lookup to shave ~400-600ms.
     */
    private suspend fun fetchDeezer(cleanTrack: TrackQuery, rawTrack: TrackQuery): Pair<List<LyricsTimingFixer.LyricLine>, String?>? = coroutineScope {
        val jwtDeferred = async(Dispatchers.IO) { getDeezerAnonymousJwt() }
        val trackId = findDeezerTrackId(cleanTrack, rawTrack) ?: run {
            jwtDeferred.cancel()
            return@coroutineScope null
        }
        val jwt = jwtDeferred.await() ?: return@coroutineScope null
        val query = """query { track(trackId: "$trackId") { lyrics { text synchronizedLines { milliseconds line } synchronizedWordByWordLines { start words { start end word } } } } }"""
        val payload = buildJsonObject { put("query", query) }.toString()
        val resp = httpPost("https://pipe.deezer.com/api", payload, mapOf("Authorization" to "Bearer $jwt"))
        if (resp == null) {
            deezerJwt = null
            return@coroutineScope null
        }
        runCatching {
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
        val explicitIsrc = rawTrack.isrc?.takeIf { it.isNotBlank() }
        if (explicitIsrc != null) {
            resolveDeezerIdByIsrc(explicitIsrc, rawTrack)?.let { return it }
        }
        val isrcs = matchedLrcRedHits(cleanTrack).map { it.isrc }.distinct().take(3)
        for (isrc in isrcs) {
            if (isrc.equals(explicitIsrc, ignoreCase = true)) continue
            resolveDeezerIdByIsrc(isrc, cleanTrack)?.let { return it }
        }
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

    private fun fetchQqMusic(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty()
        val queryStr = "${track.title} $artist".trim()
        val qqHeaders = mapOf("Referer" to "https://y.qq.com/")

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

    /**
     * Depth-aware Genius lyrics extractor:
     * Walks real nested <div> open/close tags inside every data-lyrics-container="true"
     * block and skips any nested data-exclude-from-selection="true" subtree (which removes
     * the "46 Contributors / Translations / Embed" header completely).
     */
    private fun extractGeniusLyrics(html: String): String? {
        val blocks = mutableListOf<String>()
        for (startMatch in GENIUS_CONTAINER_OPEN_REGEX.findAll(html)) {
            val contentStart = startMatch.range.last + 1
            var depth = 1
            var contentEnd = -1
            for (tag in DIV_TAG_REGEX.findAll(html, startIndex = contentStart)) {
                val isClose = tag.groupValues[1] == "/"
                val isSelfClose = tag.value.endsWith("/>")
                if (isClose) {
                    depth--
                    if (depth == 0) {
                        contentEnd = tag.range.first
                        break
                    }
                } else if (!isSelfClose) {
                    depth++
                }
            }
            if (contentEnd > contentStart) {
                val stripped = stripExcludedDivs(html.substring(contentStart, contentEnd))
                val text = decodeHtmlEntities(
                    stripped
                        .replace(BR_TAG_REGEX, "\n")
                        .replace(ANY_HTML_TAG_REGEX, ""),
                )
                if (text.isNotBlank()) blocks.add(text)
            }
        }
        return blocks.joinToString("\n").lines()
            .map { it.replace('\u00A0', ' ').trim() }
            .filter { line ->
                line.isNotEmpty() &&
                    !(line.startsWith("[") && line.endsWith("]") && line.length < 48) &&
                    !GENIUS_NOISE_REGEX.containsMatchIn(line)
            }
            .joinToString("\n")
            .takeIf { it.isNotBlank() }
    }

    private fun stripExcludedDivs(fragment: String): String {
        val out = StringBuilder(fragment.length)
        var cursor = 0
        while (cursor < fragment.length) {
            val m = GENIUS_EXCLUDE_OPEN_REGEX.find(fragment, startIndex = cursor) ?: break
            out.append(fragment, cursor, m.range.first)
            var depth = 1
            var nextPos = m.range.last + 1
            for (tag in DIV_TAG_REGEX.findAll(fragment, startIndex = nextPos)) {
                val isClose = tag.groupValues[1] == "/"
                val isSelfClose = tag.value.endsWith("/>")
                if (isClose) {
                    depth--
                    if (depth == 0) {
                        nextPos = tag.range.last + 1
                        break
                    }
                } else if (!isSelfClose) {
                    depth++
                }
                nextPos = tag.range.last + 1
            }
            cursor = nextPos
        }
        if (cursor < fragment.length) out.append(fragment, cursor, fragment.length)
        return out.toString()
    }

    /** Plain fallback #2 via api.lyrics.ovh (live-verified English, Hindi, Malayalam). */
    private fun fetchLyricsOvhPlain(track: TrackQuery): String? {
        val artist = track.artists.firstOrNull().orEmpty().trim()
        if (artist.isEmpty()) return null
        val url = "https://api.lyrics.ovh/v1/${enc20(artist)}/${enc20(track.title)}"
        val body = httpGet(url) ?: return null
        return runCatching {
            json.parseToJsonElement(body).jsonObject["lyrics"]?.jsonPrimitive?.content
                ?.replace("\r\n", "\n")
                ?.replace('\u00A0', ' ')
                ?.lines()
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.joinToString("\n")
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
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
        .replace("&nbsp;", " ")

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
    private fun enc20(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    companion object {
        const val ID_AUTO_PARALLEL = "smooth-auto-parallel"
        const val ID_APPLE_DIRECT = "smooth-apple-music"
        const val ID_LRCRED = "smooth-lrc-red"
        const val ID_UNISON = "smooth-unison"
        const val ID_LYRICSPLUS = "smooth-lyricsplus"
        const val ID_BETTERLYRICS = "smooth-betterlyrics"
        const val ID_AMLL_TTML = "smooth-amll-ttml"
        const val ID_DEEZER = "smooth-deezer"
        const val ID_NETEASE = "smooth-netease"
        const val ID_KUGOU = "smooth-kugou"
        const val ID_QQMUSIC = "smooth-qqmusic"
        const val ID_MUSIXMATCH = "smooth-musixmatch"
        const val ID_SIMPMUSIC = "smooth-simpmusic"
        const val ID_LRCLIB = "smooth-lrclib"
        const val ID_GENIUS = "smooth-genius"
        const val ID_LYRICS_OVH = "smooth-lyrics-ovh"

        private val INDIVIDUAL_PRIORITY = listOf(
            ID_APPLE_DIRECT,
            ID_LRCRED,
            ID_UNISON,
            ID_LYRICSPLUS,
            ID_BETTERLYRICS,
            ID_AMLL_TTML,
            ID_DEEZER,
            ID_NETEASE,
            ID_KUGOU,
            ID_QQMUSIC,
            ID_MUSIXMATCH,
            ID_SIMPMUSIC,
            ID_LRCLIB,
            ID_GENIUS,
            ID_LYRICS_OVH,
        )

        private const val PER_PROVIDER_TIMEOUT_MS = 6_500L
        private const val AUTO_HARD_TIMEOUT_MS = 5_500L
        private const val AUTO_WORD_WAIT_MS = 2_500L
        private const val WORD_GRACE_WINDOW_MS = 350L
        private const val HIT_CACHE_TTL_MS = 30L * 60L * 1000L
        private const val MISS_CACHE_TTL_MS = 2L * 60L * 1000L
        private const val SEARCH_CACHE_TTL_MS = 15L * 60L * 1000L
        private const val PREFETCH_COOLDOWN_MS = 5L * 60L * 1000L
        private const val AMLL_INDEX_TTL_MS = 6L * 60L * 60L * 1000L
        private const val MAX_RESULT_CACHE = 250
        private const val MAX_SEARCH_CACHE = 150
        private const val NO_SPACE_BEFORE = ",.!?;:)]}…"

        private val APPLE_WEB_HEADERS = mapOf(
            "Origin" to "https://music.apple.com",
            "Referer" to "https://music.apple.com/",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36",
            "Accept" to "application/json",
        )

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
        private val GENIUS_CONTAINER_OPEN_REGEX = Regex("""<div\b[^>]*data-lyrics-container="true"[^>]*>""", RegexOption.IGNORE_CASE)
        private val GENIUS_EXCLUDE_OPEN_REGEX = Regex("""<div\b[^>]*data-exclude-from-selection="true"[^>]*>""", RegexOption.IGNORE_CASE)
        private val DIV_TAG_REGEX = Regex("""<(/?)div\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val GENIUS_NOISE_REGEX = Regex("""^(?:\d+\s+Contributors?.*|Translations.*|Embed$|See .* Live$|Get tickets as low as.*|You might also like)$""", RegexOption.IGNORE_CASE)
        private val BR_TAG_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val ANY_HTML_TAG_REGEX = Regex("""<[^>]+>""")
    }
}
