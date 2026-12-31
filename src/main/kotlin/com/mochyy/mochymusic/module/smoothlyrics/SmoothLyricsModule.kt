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
 * Smooth Lyrics v3.6.3
 *
 * Auto-picker & verification fixes:
 * - Raised WORD_GRACE_WINDOW_MS (600ms -> 2.8s) and UNVERIFIED_GRACE_WINDOW_MS (1.2s -> 3.5s)
 *   so fast non-duet sources never cut off slower duet TTML sources (Apple/lrc.red/Zarz/Paxsenix/
 *   BiniLyrics/Unison/BetterLyrics).
 * - Non-duet word-synced auto winners now use a short 10s TTL (instead of 30 min) and upgrade
 *   whenever a duet or fuller (lineCount + 5) hit arrives in rawResultCache.
 * - selectBestByScriptAndTier() now penalizes truncated hits (<65% of longest hit's lines when
 *   longest >= 25) right after tier, then prefers verified -> duet (cov >= 60%) -> cov >= 80%.
 * - Atomic inFlightRaw.remove(rawKey, deferred) to eliminate eviction races.
 * - Added metadata scoreTrack() verification to fetchLrcMux() and title match verification to
 *   fetchPetitLyrics().
 */
class SmoothLyricsModule : MultiLyricsModule, LyricsModule, ModuleFields, ModuleArt {
    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.Lyrics)

    override val icon: String = "https://raw.githubusercontent.com/Void-0028/mochy-smooth-lyrics/main/icons/smooth-lyrics.png"

    override val info = ModuleInfo(
        id = "smooth-lyrics",
        name = "Smooth Lyrics (Multi-Source)",
        description = "Parallel auto-picker + 22 individual keyless providers with shared Apple ISRC/ID cache, raw script-consensus guard, per-script romanization, and fixed word end times.",
        version = "3.6.4",
        author = "void",
        sourceUrl = "https://github.com/Void-0028/mochy-smooth-lyrics",
    )

    override val lyricsProviders: List<LyricsProviderDescriptor> = listOf(
        LyricsProviderDescriptor(ID_AUTO_PARALLEL, "Smooth Auto (Parallel)", 5, projectName = "Smooth Lyrics", websiteUrl = "https://github.com/Void-0028/mochy-smooth-lyrics"),
        LyricsProviderDescriptor(ID_APPLE_DIRECT, "Apple Music Direct (Fixed)", 10, projectName = "Apple Music", websiteUrl = "https://music.apple.com"),
        LyricsProviderDescriptor(ID_LRCRED, "lrc.red (Fixed)", 15, projectName = "lrc.red", websiteUrl = "https://lrc.red"),
        LyricsProviderDescriptor(ID_ZARZ, "Zarz Apple Proxy (Fixed)", 17, projectName = "Zarz / Mornye API", websiteUrl = "https://api.zarz.moe"),
        LyricsProviderDescriptor(ID_PAXSENIX, "Paxsenix Apple Proxy (Fixed)", 18, projectName = "Paxsenix Lyrically", websiteUrl = "https://lyrics.paxsenix.org"),
        LyricsProviderDescriptor(ID_BINIMUM_STORAGE, "BiniLyrics Storage (Fixed)", 19, projectName = "BiniLyrics", websiteUrl = "https://lyrics-storage.binimum.org"),
        LyricsProviderDescriptor(ID_UNISON, "Unison (Fixed)", 20, projectName = "Unison by BetterLyrics", websiteUrl = "https://unison.betterlyrics.org"),
        LyricsProviderDescriptor(ID_LASTWAVE, "LastWave (Fixed)", 25, projectName = "LastWave Lyrics API", websiteUrl = "https://clashgram.org"),
        LyricsProviderDescriptor(ID_LYRICSPLUS, "LyricsPlus / YouLyPlus (Fixed)", 30, projectName = "LyricsPlus", websiteUrl = "https://github.com/ibratabian17/LyricsPlus"),
        LyricsProviderDescriptor(ID_LRCMUX, "LRCMux (Fixed)", 35, projectName = "LRCMux", websiteUrl = "https://github.com/f1nniboy/lrcmux"),
        LyricsProviderDescriptor(ID_BETTERLYRICS, "BetterLyrics TTML (Fixed)", 40, projectName = "BetterLyrics", websiteUrl = "https://better-lyrics.boidu.dev"),
        LyricsProviderDescriptor(ID_AMLL_TTML, "AMLL TTML DB (Fixed)", 42, projectName = "AMLL TTML DB", websiteUrl = "https://github.com/Steve-xmh/amll-ttml-db"),
        LyricsProviderDescriptor(ID_DEEZER, "Deezer (Fixed)", 45, projectName = "Deezer", websiteUrl = "https://www.deezer.com"),
        LyricsProviderDescriptor(ID_NETEASE, "NetEase YRC (Fixed)", 50, projectName = "NetEase Cloud Music", websiteUrl = "https://music.163.com"),
        LyricsProviderDescriptor(ID_KUGOU, "KuGou KRC (Fixed)", 60, projectName = "KuGou", websiteUrl = "https://www.kugou.com"),
        LyricsProviderDescriptor(ID_QQMUSIC, "QQ Music (Fixed)", 70, projectName = "QQ Music", websiteUrl = "https://y.qq.com"),
        LyricsProviderDescriptor(ID_KUWO, "Kuwo (Fixed)", 75, projectName = "Kuwo Music", websiteUrl = "https://www.kuwo.cn"),
        LyricsProviderDescriptor(ID_LRCAPI, "LrcAPI / lrc.cx (Fixed)", 78, projectName = "HisAtri LrcApi", websiteUrl = "https://github.com/HisAtri/LrcApi"),
        LyricsProviderDescriptor(ID_PETITLYRICS, "PetitLyrics (Fixed)", 82, projectName = "PetitLyrics", websiteUrl = "https://petitlyrics.com"),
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
                StreamOption("auto", "Auto (Online + Offline)", "Keyless batched Google dt=rm (1-2 calls/song) with offline fallback."),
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
            id = "debug_logs",
            label = "Debug Logs (host.log)",
            kind = FieldKind.Toggle,
            default = "false",
            description = "Logs per-provider HTTP codes and failure reasons to Mochy's module log.",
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

    private data class RawEntry(val text: String?, val verified: Boolean, val script: String, val expiresAtMs: Long)
    private data class RomanizedEntry(val value: String?, val expiresAtMs: Long, val tier: Int = 0, val featureScore: Int = 0, val lineCount: Int = 0)
    private data class LrcRedHit(val isrc: String, val title: String, val artist: String, val album: String?, val durationMs: Long?)
    private data class LrcRedSearchCache(val hits: List<LrcRedHit>, val expiresAtMs: Long)
    private data class AppleCatalogHit(val id: String, val isrc: String?)
    private data class AppleCatalogCache(val hits: List<AppleCatalogHit>, val expiresAtMs: Long)
    private data class AmllEntry(val file: String, val title: String, val artist: String, val album: String?)
    private data class RaceOutcome(
        val id: String,
        val tier: Int,
        val wordCoveragePct: Int,
        val hasDuet: Boolean,
        val hasBackground: Boolean,
        val lineCount: Int,
        val rank: Int,
        val text: String?,
        val verified: Boolean,
        val script: String,
    ) {
        val featureScore: Int get() = (if (hasDuet) 2 else 0) + (if (hasBackground) 1 else 0)
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val rawResultCache = ConcurrentHashMap<String, RawEntry>()
    private val romanizedCache = ConcurrentHashMap<String, RomanizedEntry>()
    private val lrcRedSearchCache = ConcurrentHashMap<String, LrcRedSearchCache>()
    private val lrcRedLocks = ConcurrentHashMap<String, Any>()
    private val appleCatalogCache = ConcurrentHashMap<String, AppleCatalogCache>()
    private val appleCatalogLocks = ConcurrentHashMap<String, Any>()
    private val hostBlockedUntilMs = ConcurrentHashMap<String, Long>()
    private val inFlightRaw = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<RawEntry?>>()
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
        values["debug_logs"]?.let { SmoothLyricsConfig.debugLogs = it.equals("true", ignoreCase = true) }
        values["apple_music_media_user_token"]?.let {
            SmoothLyricsConfig.appleMusicMediaUserToken = normalizeCookieToken(it)
            SmoothLyricsConfig.appleStorefront = ""
        }
        values["apple_music_dev_token"]?.let { SmoothLyricsConfig.appleMusicDevTokenOverride = it.trim() }
        rawResultCache.clear()
        romanizedCache.clear()
        appleCatalogCache.clear()
        lrcRedLocks.clear()
        appleCatalogLocks.clear()
        hostBlockedUntilMs.clear()
        prefetchedSongs.clear()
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

        // Kick off non-blocking parallel prefetch (RAW only — zero wasted romanization calls!)
        launchBackgroundPrefetch(track, skipId = providerId)
        val raw = fetchSingleRawCached(providerId, track)?.text ?: return null
        return applyRomanizationCached(providerId, track, raw)
    }

    /**
     * Launches all 22 individual providers simultaneously on [prefetchScope] fetching RAW
     * (un-romanized) lyrics so:
     *   1. Script/language consensus catches wrong-language dubs (e.g. Telugu vs Tamil).
     *   2. Only the winning lyrics actually get romanized (zero rate-limit waste!).
     *   3. Slower providers keep finishing into [rawResultCache] for instant 0ms switching.
     */
    private suspend fun fetchAutoParallel(track: TrackQuery): String? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null

        val modeId = SmoothLyricsConfig.romanizeMode
        val autoRomKey = "${buildRawCacheKey(ID_AUTO_PARALLEL, track)}|$modeId"
        val now = System.currentTimeMillis()
        val cachedAuto = romanizedCache[autoRomKey]?.takeIf { now < it.expiresAtMs }
        if (cachedAuto != null && cachedAuto.tier >= 3 && cachedAuto.featureScore >= 2) {
            return cachedAuto.value
        }

        // Upgrade instantly from background-finished rawResultCache entries if a higher tier or duet/bg landed
        val cachedHits = INDIVIDUAL_PRIORITY.mapIndexedNotNull { rank, id ->
            val raw = rawResultCache[buildRawCacheKey(id, track)]?.takeIf { now < it.expiresAtMs } ?: return@mapIndexedNotNull null
            val text = raw.text?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
            val tier = syncTierOf(text)
            val cov = if (tier == 3) wordCoveragePercent(text) else 0
            val duet = hasDistinctVoices(text)
            val bg = text.contains("{bg}")
            val linesCount = countLyricLines(text)
            RaceOutcome(id, tier, cov, duet, bg, linesCount, rank, text, raw.verified, raw.script)
        }
        val cachedBest = selectBestByScriptAndTier(track, cachedHits)
        if (cachedBest != null && cachedBest.text != null && cachedBest.verified) {
            val isUpgrade = cachedAuto == null ||
                cachedBest.tier > cachedAuto.tier ||
                (cachedBest.tier == cachedAuto.tier && cachedBest.featureScore > cachedAuto.featureScore) ||
                (cachedBest.tier == cachedAuto.tier && cachedBest.lineCount >= cachedAuto.lineCount + 5)
            if (isUpgrade && (cachedBest.tier >= 3 || (cachedAuto != null && cachedBest.tier >= 2))) {
                val upgraded = applyRomanizationCached(cachedBest.id, track, cachedBest.text)
                val ttl = when {
                    cachedBest.tier >= 3 && cachedBest.hasDuet -> HIT_CACHE_TTL_MS
                    cachedBest.tier >= 3 -> NON_DUET_WORD_CACHE_TTL_MS
                    else -> SUBOPTIMAL_AUTO_CACHE_TTL_MS
                }
                putRomanizedCache(autoRomKey, upgraded, ttl, tier = cachedBest.tier, featureScore = cachedBest.featureScore, lineCount = cachedBest.lineCount)
                return upgraded
            }
        }
        if (cachedAuto != null && (cachedBest == null || cachedBest.tier < cachedAuto.tier || (cachedBest.tier == cachedAuto.tier && cachedBest.featureScore <= cachedAuto.featureScore && cachedBest.lineCount < cachedAuto.lineCount + 5))) {
            return cachedAuto.value
        }
        romanizedCache.remove(autoRomKey)

        val channel = Channel<RaceOutcome>(capacity = Channel.UNLIMITED)
        val activeIds = INDIVIDUAL_PRIORITY
        var remaining = activeIds.size

        for ((rank, id) in activeIds.withIndex()) {
            prefetchScope.launch {
                val entry = withTimeoutOrNull(PER_PROVIDER_TIMEOUT_MS) {
                    runCatching { fetchSingleRawCached(id, track) }.getOrNull()
                }
                val res = entry?.text?.takeIf { it.isNotBlank() }
                val tier = if (res != null) syncTierOf(res) else 0
                val cov = if (res != null && tier == 3) wordCoveragePercent(res) else 0
                val duet = res != null && hasDistinctVoices(res)
                val bg = res != null && res.contains("{bg}")
                val linesCount = if (res != null) countLyricLines(res) else 0
                channel.trySend(RaceOutcome(id, tier, cov, duet, bg, linesCount, rank, res, entry?.verified ?: false, entry?.script ?: "UNKNOWN"))
            }
        }

        val hits = mutableListOf<RaceOutcome>()
        val startMs = System.currentTimeMillis()
        var wordGraceDeadlineMs = Long.MAX_VALUE

        while (remaining > 0) {
            val elapsedMs = System.currentTimeMillis() - startMs
            val hardLeft = (AUTO_HARD_TIMEOUT_MS - elapsedMs).coerceAtLeast(1L)
            val bestWordSoFar = hits.filter { it.tier == 3 }.minByOrNull { it.rank }
            val hasFullDuetTop = hits.any { it.tier == 3 && it.hasDuet && it.wordCoveragePct >= 85 && it.verified && it.rank <= 2 }
            val hasAnyLine = hits.any { it.tier == 2 }

            val waitMs = when {
                hasFullDuetTop && (SmoothLyricsConfig.appleMusicMediaUserToken.isBlank() || hits.any { it.rank == 0 && it.tier == 3 && it.hasDuet && it.wordCoveragePct >= 85 }) -> 0L
                bestWordSoFar != null -> (wordGraceDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0L).coerceAtMost(hardLeft)
                hasAnyLine && elapsedMs < AUTO_WORD_WAIT_MS -> (AUTO_WORD_WAIT_MS - elapsedMs).coerceAtMost(hardLeft)
                hasAnyLine -> 0L
                else -> hardLeft
            }
            if (waitMs <= 0L) break

            val event = withTimeoutOrNull(waitMs) { channel.receive() } ?: break
            remaining--
            if (event.text != null) {
                hits.add(event)
                if (event.tier == 3 && wordGraceDeadlineMs == Long.MAX_VALUE) {
                    // Give non-duet word hits a brief grace window so duet/bg sources
                    // (e.g. lrc.red/Unison/BetterLyrics) or verified dub-checkers arrive.
                    val grace = if (event.verified) WORD_GRACE_WINDOW_MS else UNVERIFIED_GRACE_WINDOW_MS
                    wordGraceDeadlineMs = System.currentTimeMillis() + grace
                }
            }
        }

        val winner = selectBestByScriptAndTier(track, hits)
        if (winner != null && winner.text != null) {
            log("AutoParallel winner for '${track.title}': ${winner.id} (tier=${winner.tier}, cov=${winner.wordCoveragePct}%, duet=${winner.hasDuet}, bg=${winner.hasBackground}, verified=${winner.verified}, script=${winner.script}, ${System.currentTimeMillis() - startMs}ms)")
            val finalLyrics = applyRomanizationCached(winner.id, track, winner.text)
            val ttl = when {
                winner.tier >= 3 && winner.hasDuet -> HIT_CACHE_TTL_MS
                winner.tier >= 3 -> NON_DUET_WORD_CACHE_TTL_MS
                else -> SUBOPTIMAL_AUTO_CACHE_TTL_MS
            }
            putRomanizedCache(autoRomKey, finalLyrics, ttl, tier = winner.tier, featureScore = winner.featureScore, lineCount = winner.lineCount)
            return finalLyrics
        }
        if (remaining == 0) {
            putRomanizedCache(autoRomKey, null, MISS_CACHE_TTL_MS, tier = 0)
        }
        return null
    }

    /**
     * Picks the best hit across parallel raw candidates, guarding against wrong-language dubs:
     * - An unverified candidate (e.g. LyricsPlus with null metadata) in native script A is
     *   dropped whenever ANY verified candidate exists in a different native script B.
     * - If multiple verified native scripts appear, prefers the title/album script or majority
     *   (excluding Chinese services voting HAN unless title/artist contains HAN).
     * - Within eligible candidates: Word-synced > Line-synced > Plain, then priority order.
     */
    private fun selectBestByScriptAndTier(track: TrackQuery, hits: List<RaceOutcome>): RaceOutcome? {
        if (hits.isEmpty()) return null
        if (hits.size == 1) return hits.first()

        val metaScript = HybridRomanizer.detectDominantScript(
            listOfNotNull(track.title, track.artists.joinToString(" "), track.album).joinToString(" ")
        ).takeIf { isNativeScript(it) }

        val verifiedNativeScripts = hits.filter { it.verified && isNativeScript(it.script) }
            .filterNot { it.script == "HAN" && it.id in CHINESE_IDS && metaScript != "HAN" && metaScript != "KANA" }
            .map { it.script }
            .toSet()

        // Drop unverified hits whose native script conflicts with any verified native script
        val safeHits = hits.filter { cand ->
            if (cand.verified || !isNativeScript(cand.script)) true
            else verifiedNativeScripts.isEmpty() || cand.script in verifiedNativeScripts
        }.ifEmpty { hits }

        // If a native script consensus exists (from metadata or verified sources), prefer it
        val targetScript = when {
            metaScript != null && safeHits.any { sameScriptFamily(it.script, metaScript) } -> metaScript
            verifiedNativeScripts.size == 1 -> verifiedNativeScripts.first()
            verifiedNativeScripts.size > 1 -> {
                safeHits.filter { it.verified && it.script in verifiedNativeScripts }
                    .groupingBy { it.script }.eachCount()
                    .maxByOrNull { it.value }?.key
            }
            else -> null
        }

        val pool = if (targetScript != null) {
            val scriptMatched = safeHits.filter { sameScriptFamily(it.script, targetScript) }
            // Never let a lower-tier line/plain hit beat a verified word-synced hit purely over
            // mixed native+English script scoring; unverified dubs are already filtered in safeHits.
            val hasVerifiedWordOutside = safeHits.any { it.verified && it.tier == 3 } && scriptMatched.none { it.tier == 3 }
            if (scriptMatched.isEmpty() || hasVerifiedWordOutside) safeHits else scriptMatched
        } else {
            safeHits
        }

        val maxTier = pool.maxOfOrNull { it.tier } ?: 0
        val longestInTopTier = pool.filter { it.tier == maxTier }.maxOfOrNull { it.lineCount } ?: 0
        val truncThreshold = if (longestInTopTier >= 25) (longestInTopTier * 65) / 100 else 0

        return pool.maxWithOrNull(
            compareBy<RaceOutcome> { it.tier }
                .thenBy { if (truncThreshold > 0 && it.lineCount < truncThreshold) 0 else 1 }
                .thenBy { if (it.verified) 1 else 0 }
                .thenBy { if (it.tier == 3 && it.hasDuet && it.wordCoveragePct >= 60) 1 else 0 }
                .thenBy { if (it.tier == 3 && it.wordCoveragePct >= 80) 1 else 0 }
                .thenBy { if (it.hasBackground) 1 else 0 }
                .thenBy { it.lineCount.coerceAtLeast(0) / 5 }
                .thenByDescending { it.rank },
        )
    }

    private fun isNativeScript(script: String): Boolean = script != "LATIN" && script != "UNKNOWN"

    private fun sameScriptFamily(a: String, b: String): Boolean =
        a == b || (a in CJK_SCRIPTS && b in CJK_SCRIPTS)

    private fun launchBackgroundPrefetch(track: TrackQuery, skipId: String) {
        val songKey = songPrefetchKey(track)
        val now = System.currentTimeMillis()
        val prev = prefetchedSongs[songKey]
        if (prev != null && now < prev) return
        if (prefetchedSongs.size > MAX_SEARCH_CACHE) {
            prefetchedSongs.entries.removeIf { now >= it.value }
        }
        prefetchedSongs[songKey] = now + PREFETCH_COOLDOWN_MS

        // Pre-warm raw lyrics only (zero wasted romanization requests!)
        for (id in INDIVIDUAL_PRIORITY) {
            if (id == skipId || id == ID_LYRICS_OVH) continue
            prefetchScope.launch {
                withTimeoutOrNull(PER_PROVIDER_TIMEOUT_MS) {
                    runCatching { fetchSingleRawCached(id, track) }
                }
            }
        }
    }

    private suspend fun fetchSingleRawCached(providerId: String, track: TrackQuery): RawEntry? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null

        val modeId = SmoothLyricsConfig.timingMode
        val preserveAgents = SmoothLyricsConfig.preserveAgents
        val rawKey = buildRawCacheKey(providerId, track)
        val now = System.currentTimeMillis()
        rawResultCache[rawKey]?.let { entry ->
            if (now < entry.expiresAtMs) return entry
            rawResultCache.remove(rawKey)
        }

        // Single-flight: coalesce overlapping fetches for the exact same (provider, track, settings)
        inFlightRaw[rawKey]?.let { existing ->
            return runCatching { existing.await() }.getOrNull()
        }
        val deferred = prefetchScope.async {
            fetchSingleRawUncached(providerId, track, rawKey)
        }
        deferred.invokeOnCompletion { inFlightRaw.remove(rawKey, deferred) }
        val raced = inFlightRaw.putIfAbsent(rawKey, deferred)
        if (raced != null) {
            deferred.cancel()
            return runCatching { raced.await() }.getOrNull()
        }
        return runCatching { deferred.await() }.getOrNull()
    }

    private suspend fun fetchSingleRawUncached(providerId: String, track: TrackQuery, rawKey: String): RawEntry? {
        val rawTitle = track.title.trim()
        if (rawTitle.isEmpty()) return null
        val modeId = SmoothLyricsConfig.timingMode
        val preserveAgents = SmoothLyricsConfig.preserveAgents
        val now = System.currentTimeMillis()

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
        val offRom = HybridRomanizer.Mode.OFF

        val (result, verified) = when (providerId) {
            ID_APPLE_DIRECT -> fetchAppleMusicDirect(cleanTrack)?.let { formatTtml(it, mode, offRom, preserveAgents) } to true
            ID_LRCRED -> fetchLrcRedTtml(cleanTrack, track.takeIf { hasDifferentClean })?.let {
                formatTtml(it, mode, offRom, preserveAgents)
            } to true
            ID_ZARZ -> fetchAppleProxy("https://api.zarz.moe/apple-music/lyrics", cleanTrack, track)?.let {
                formatAny(it, mode, offRom, preserveAgents)
            } to true
            ID_PAXSENIX -> fetchAppleProxy("https://lyrics.paxsenix.org/apple-music/lyrics", cleanTrack, track)?.let {
                formatAny(it, mode, offRom, preserveAgents)
            } to true
            ID_BINIMUM_STORAGE -> fetchBiniLyricsStorage(cleanTrack, track)?.let {
                formatTtml(it, mode, offRom, preserveAgents)
            } to true
            ID_UNISON -> fetchUnison(track)?.let { (credit, raw) ->
                formatAny(raw, mode, offRom, preserveAgents, listOfNotNull(credit))
            } to true
            ID_LASTWAVE -> fetchLastWave(cleanTrack, track)?.let { (lines, raw) ->
                when {
                    lines.isNotEmpty() -> emitLines(lines, mode, offRom, preserveAgents)
                    !raw.isNullOrBlank() -> formatAny(raw, mode, offRom, preserveAgents)
                    else -> null
                }
            } to true
            ID_LYRICSPLUS -> {
                val res = fetchLyricsPlus(cleanTrack)
                    ?: if (hasDifferentClean) fetchLyricsPlus(track) else null
                if (res != null) emitLines(res.first, mode, offRom, preserveAgents) to res.second
                else null to false
            }
            ID_LRCMUX -> {
                val res = fetchLrcMux(cleanTrack, track)
                if (res != null) emitLines(res.first, mode, offRom, preserveAgents) to res.second
                else null to false
            }
            ID_BETTERLYRICS -> fetchBetterLyricsTtml(cleanTrack)?.let { formatTtml(it, mode, offRom, preserveAgents) } to true
            ID_AMLL_TTML -> fetchAmllTtml(cleanTrack)?.let { formatTtml(it, mode, offRom, preserveAgents) } to true
            ID_DEEZER -> fetchDeezer(cleanTrack, track)?.let { (lines, raw) ->
                when {
                    lines.isNotEmpty() -> emitLines(lines, mode, offRom, preserveAgents)
                    !raw.isNullOrBlank() -> formatAny(raw, mode, offRom, preserveAgents)
                    else -> null
                }
            } to true
            ID_NETEASE -> fetchNetEase(cleanTrack)?.let { (isYrc, payload) ->
                if (isYrc) emitLines(LyricsConverter.parseNetEaseYrc(payload), mode, offRom, preserveAgents)
                else formatAny(payload, mode, offRom, preserveAgents)
            } to true
            ID_KUGOU -> fetchKuGou(cleanTrack)?.let { (lines, rawLrc) ->
                when {
                    lines.isNotEmpty() -> emitLines(lines, mode, offRom, preserveAgents)
                    !rawLrc.isNullOrBlank() -> formatAny(rawLrc, mode, offRom, preserveAgents)
                    else -> null
                }
            } to true
            ID_QQMUSIC -> fetchQqMusic(cleanTrack)?.let { (lines, rawLrc) ->
                when {
                    lines.isNotEmpty() -> emitLines(lines, mode, offRom, preserveAgents)
                    !rawLrc.isNullOrBlank() -> formatAny(rawLrc, mode, offRom, preserveAgents)
                    else -> null
                }
            } to true
            ID_KUWO -> fetchKuwo(cleanTrack)?.let { lines ->
                emitLines(lines, mode, offRom, preserveAgents)
            } to true
            ID_LRCAPI -> fetchLrcApi(cleanTrack)?.let { formatAny(it, mode, offRom, preserveAgents) } to true
            ID_PETITLYRICS -> fetchPetitLyrics(cleanTrack) to true
            ID_SIMPMUSIC -> fetchSimpMusic(track)?.let { formatAny(it, mode, offRom, preserveAgents) } to true
            ID_LRCLIB -> {
                val lrc = fetchLrcLib(cleanTrack)
                    ?: if (hasDifferentClean) fetchLrcLib(track) else null
                lrc?.let { formatAny(it, mode, offRom, preserveAgents) } to true
            }
            ID_GENIUS -> fetchGeniusPlain(cleanTrack) to true
            ID_LYRICS_OVH -> fetchLyricsOvhPlain(cleanTrack) to true
            else -> null to false
        }
        debugLog("$providerId '${track.title}': ${if (result != null) "HIT (${result.length}c, verified=$verified)" else "MISS"}")

        val script = if (!result.isNullOrBlank()) HybridRomanizer.detectDominantScript(stripMarkupForScript(result)) else "UNKNOWN"
        val ttl = if (result != null) HIT_CACHE_TTL_MS else MISS_CACHE_TTL_MS
        val entry = RawEntry(result, verified, script, now + ttl)
        if (rawResultCache.size > MAX_RESULT_CACHE) {
            rawResultCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (rawResultCache.size > MAX_RESULT_CACHE) rawResultCache.clear()
        }
        rawResultCache[rawKey] = entry
        return entry
    }

    /** Applies keyless batched romanization lazily ONLY to the lyrics actually shown to the user. */
    private fun applyRomanizationCached(providerId: String, track: TrackQuery, raw: String): String {
        val romMode = HybridRomanizer.Mode.fromId(SmoothLyricsConfig.romanizeMode)
        if (romMode == HybridRomanizer.Mode.OFF) return raw
        val romKey = "${buildRawCacheKey(providerId, track)}|${SmoothLyricsConfig.romanizeMode}"
        val now = System.currentTimeMillis()
        romanizedCache[romKey]?.let { entry ->
            if (now < entry.expiresAtMs && entry.value != null) return entry.value
            romanizedCache.remove(romKey)
        }
        val (converted, usedFallback) = romanizeFormattedLyrics(raw, romMode)
        val out = converted ?: raw
        putRomanizedCache(romKey, out, if (usedFallback) FALLBACK_ROM_CACHE_TTL_MS else HIT_CACHE_TTL_MS)
        return out
    }

    /** Preserves Mochy's [mm:ss.mmm]{tags}text + <word:s:e|...> pipe format (including 1-word lines). */
    private fun romanizeFormattedLyrics(raw: String, romMode: HybridRomanizer.Mode): Pair<String?, Boolean> {
        if (romMode == HybridRomanizer.Mode.OFF) return raw to false
        val lines = raw.lines()
        val parsedEntries = mutableListOf<Pair<Int, String>>()
        val headers = mutableListOf<Triple<Int, String, String>>()

        for (i in lines.indices) {
            val l = lines[i]
            val t = l.trim()
            if (t.isEmpty() || isPipeWordLine(t)) continue
            if (t.startsWith("[unison:", ignoreCase = true)) continue
            val m = MOCHY_LINE_REGEX.matchEntire(t)
            if (m != null) {
                val prefix = m.groupValues[1]
                val body = m.groupValues[2]
                headers.add(Triple(i, prefix, body))
                parsedEntries.add(i to body)
            } else {
                parsedEntries.add(i to l)
            }
        }
        if (parsedEntries.isEmpty()) return raw to false

        val dummyLines = parsedEntries.map { LyricsTimingFixer.LyricLine(0.0, it.second) }
        val romResult = HybridRomanizer.romanizeLinesWithStatus(dummyLines, romMode) { httpGet(it) }
        val romByIndex = HashMap<Int, String>(parsedEntries.size)
        parsedEntries.forEachIndexed { pos, pair ->
            romByIndex[pair.first] = romResult.lines[pos].text
        }
        val prefixByIndex = headers.associate { it.first to it.second }

        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            val orig = lines[i]
            val romText = romByIndex[i]
            if (romText != null) {
                val prefix = prefixByIndex[i].orEmpty()
                out.add(prefix + romText)
                val next = lines.getOrNull(i + 1)?.trim()
                if (next != null && isPipeWordLine(next)) {
                    val origBody = headers.firstOrNull { it.first == i }?.third ?: lines[i]
                    out.add(remapPipeTimingLine(next, origBody, romText))
                    i += 2
                    continue
                }
            } else {
                out.add(orig)
            }
            i++
        }
        return out.joinToString("\n").takeIf { it.isNotBlank() } to romResult.usedOfflineFallback
    }

    private fun remapPipeTimingLine(pipeLine: String, origText: String, romText: String): String {
        val inner = pipeLine.removePrefix("<").removeSuffix(">")
        val origTokens = inner.split('|').mapNotNull { seg ->
            val parts = seg.split(':')
            if (parts.size != 3) return@mapNotNull null
            val s = parts[1].toDoubleOrNull() ?: return@mapNotNull null
            val e = parts[2].toDoubleOrNull() ?: return@mapNotNull null
            LyricsTimingFixer.Word(parts[0], s, e)
        }
        if (origTokens.isEmpty()) return pipeLine
        val mapped = HybridRomanizer.remapWordsToRomanized(origTokens, origText, romText)
        val safe = mapped.mapNotNull { w ->
            val clean = LyricsTimingFixer.normalizeSpaces(w.text.replace('|', ' ').replace('<', ' ').replace('>', ' '))
                .let { if (':' in it) it.trim(':') else it }.trim()
            if (clean.isEmpty() || ':' in clean) return@mapNotNull null
            "$clean:${String.format(java.util.Locale.US, "%.3f", w.startSec)}:${String.format(java.util.Locale.US, "%.3f", w.endSec)}"
        }
        return if (safe.isEmpty()) pipeLine else "<${safe.joinToString("|")}>"
    }

    private fun isPipeWordLine(line: String): Boolean = PIPE_WORD_LINE_REGEX.matches(line)

    private fun isMultiWordPipeLine(line: String): Boolean = '|' in line && isPipeWordLine(line)

    /** Matches Mochy's LyricsUtils.syncKind: only true multi-word lines count toward word-synced tier 3. */
    private fun syncTierOf(text: String): Int {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val multiWordLines = lines.count { isMultiWordPipeLine(it) }
        if (multiWordLines >= 3) return 3
        val syncedLines = lines.count { SYNCED_LINE_START_REGEX.containsMatchIn(it) }
        if (syncedLines >= 3) return 2
        return 1
    }

    private fun wordCoveragePercent(text: String): Int {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val multiWordLines = lines.count { isMultiWordPipeLine(it) }
        val syncedLines = lines.count { SYNCED_LINE_START_REGEX.containsMatchIn(it) }
        if (syncedLines == 0) return 0
        return ((multiWordLines * 100) / syncedLines).coerceIn(0, 100)
    }

    private fun countLyricLines(text: String): Int =
        text.lines().asSequence()
            .map { it.trim() }
            .count { it.isNotEmpty() && !isPipeWordLine(it) && !it.startsWith("[unison:", ignoreCase = true) }

    private fun buildRawCacheKey(providerId: String, track: TrackQuery): String {
        val artistKey = track.artists.firstOrNull().orEmpty().trim().lowercase()
        val durSec = track.durationMs?.div(1000L) ?: 0L
        return "$providerId|${track.title.trim().lowercase()}|$artistKey|$durSec|${track.videoId.orEmpty()}|${SmoothLyricsConfig.timingMode}|${SmoothLyricsConfig.preserveAgents}"
    }

    private fun songPrefetchKey(track: TrackQuery): String {
        val artistKey = track.artists.firstOrNull().orEmpty().trim().lowercase()
        val durSec = track.durationMs?.div(1000L) ?: 0L
        return "${track.title.trim().lowercase()}|$artistKey|$durSec|${track.videoId.orEmpty()}"
    }

    private fun stripMarkupForScript(raw: String): String =
        raw.lines().asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isPipeWordLine(it) && !it.startsWith("[unison:", ignoreCase = true) }
            .map { line ->
                MOCHY_LINE_REGEX.matchEntire(line)?.groupValues?.get(2)
                    ?: LRC_TIME_PREFIX_REGEX.replace(line, "")
            }
            .joinToString(" ")

    /** Matches Mochy's LyricsUtils.hasDistinctVoices: 2+ lead voices (ignoring {bg} lines). */
    private fun hasDistinctVoices(text: String): Boolean {
        if (!text.contains("{agent:")) return false
        val voices = HashSet<String>()
        for (raw in text.lines()) {
            val t = raw.trim()
            val m = MOCHY_LINE_REGEX.matchEntire(t) ?: continue
            val tags = m.groupValues[1]
            if ("{bg}" in tags) continue
            val agent = AGENT_TAG_REGEX.find(tags)?.groupValues?.get(1) ?: "v1"
            voices.add(agent)
            if (voices.size > 1) return true
        }
        return false
    }

    private fun putRomanizedCache(key: String, value: String?, customTtlMs: Long? = null, tier: Int = 0, featureScore: Int = 0, lineCount: Int = 0) {
        val now = System.currentTimeMillis()
        if (romanizedCache.size > MAX_RESULT_CACHE) {
            romanizedCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (romanizedCache.size > MAX_RESULT_CACHE) romanizedCache.clear()
        }
        val ttl = customTtlMs ?: if (value != null) HIT_CACHE_TTL_MS else MISS_CACHE_TTL_MS
        romanizedCache[key] = RomanizedEntry(value, now + ttl, tier, featureScore, lineCount)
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
        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (raw in lrc.lines()) {
            val trimmed = raw.trim()
            val prefixMatch = LRC_TIME_PREFIX_REGEX.find(trimmed) ?: continue
            val text = trimmed.substring(prefixMatch.range.last + 1).trim()
            if (text.isEmpty()) continue
            for (tm in LRC_SINGLE_TIME_REGEX.findAll(prefixMatch.value)) {
                val sec = tm.groupValues[1].toDouble() * 60.0 + tm.groupValues[2].toDouble()
                out.add(LyricsTimingFixer.LyricLine(sec, text))
            }
        }
        return out.sortedBy { it.startSec }
    }

    private fun cleanTrackTitle(title: String): String = title
        .replace(CLEAN_BRACKETS_REGEX, "")
        .replace(CLEAN_SUFFIX_REGEX, "")
        .trim()
        .ifEmpty { title.trim() }

    /** Splits Mochy's comma-joined artist field into distinct credited artists (max 4). */
    private fun allArtists(track: TrackQuery): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in track.artists) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            for (part in trimmed.split(ARTIST_SPLIT_REGEX)) {
                val p = part.trim()
                if (p.isNotEmpty()) out.add(p)
            }
        }
        return out.toList().take(4)
    }

    private fun primaryArtist(track: TrackQuery): String =
        allArtists(track).firstOrNull() ?: track.artists.firstOrNull().orEmpty().trim()

    /** Strips "(From \"Movie\")" / soundtrack tags before title matching. */
    private fun cleanMatchTitle(title: String): String =
        title.replace(FROM_SOUNDTRACK_REGEX, " ").replace(WHITESPACE_REGEX, " ").trim().ifEmpty { title.trim() }

    /**
     * Order-independent recording matcher layered on Mochy's [TrackMatcher]:
     * - Strips "(From \"...\")" soundtrack tags so "Song (From \"Film\")" matches "Song" at 1.0.
     * - Matches ANY credited artist (e.g. singer listed 2nd after composer on YouTube Music)
     *   against the candidate's artist list while still rejecting wrong covers (<0.50 artist sim)
     *   and version/duration mismatches.
     */
    private fun scoreTrack(query: TrackQuery, cand: CatalogTrack): Float {
        if (!query.isrc.isNullOrBlank() && cand.isrc?.equals(query.isrc, ignoreCase = true) == true) {
            return 1f
        }
        val baseScore = TrackMatcher.score(query, cand)
        val qCleanTitle = TrackMatcher.core(cleanMatchTitle(query.title))
        val cCleanTitle = TrackMatcher.core(cleanMatchTitle(cand.title))
        val titleSim = TrackMatcher.titleSimilarity(qCleanTitle, cCleanTitle)
        if (titleSim < 0.55f) return 0f

        val qArtists = allArtists(query).map { TrackMatcher.core(it) }.filter { it.isNotEmpty() }
        val cArtists = cand.artist.split(ARTIST_SPLIT_MULTI_REGEX).map { TrackMatcher.core(it) }.filter { it.isNotEmpty() }
        val artistSim = if (qArtists.isEmpty() || cArtists.isEmpty()) {
            0f
        } else {
            val bestPair = qArtists.maxOf { qa -> cArtists.maxOf { ca -> pairArtistSim(qa, ca) } }
            val leadPair = cArtists.maxOf { ca -> pairArtistSim(qArtists.first(), ca) }
            if (bestPair < 0.50f) return 0f
            // Exact/strong secondary artist match (e.g. singer listed after composer) passes cleanly
            maxOf(leadPair, bestPair * 0.90f)
        }

        val durScore = when {
            query.durationMs == null || cand.durationMs == null || query.durationMs!! <= 0L || cand.durationMs!! <= 0L -> 0.65f
            else -> {
                val diffSec = abs(query.durationMs!! - cand.durationMs!!) / 1000.0
                when {
                    diffSec <= 2.5 -> 1f
                    diffSec >= 25.0 -> 0f
                    else -> {
                        val s = diffSec - 2.5
                        kotlin.math.exp(-(s * s) / (2.0 * 7.5 * 7.5)).toFloat()
                    }
                }
            }
        }
        val qRaw = TrackMatcher.foldText(query.title)
        val cRaw = TrackMatcher.foldText(cand.title)
        val versionMismatch = VERSION_WORDS_REGEX.count { it.containsMatchIn(qRaw) != it.containsMatchIn(cRaw) }
        val albumScore = if (!query.album.isNullOrBlank() && !cand.album.isNullOrBlank()) {
            TrackMatcher.titleSimilarity(TrackMatcher.core(query.album!!), TrackMatcher.core(cand.album!!))
        } else {
            0.5f
        }
        val computed = (0.48f * titleSim + 0.30f * artistSim + 0.18f * durScore + 0.04f * albumScore - 0.24f * versionMismatch).coerceIn(0f, 1f)
        return maxOf(baseScore, computed)
    }

    private fun pairArtistSim(a: String, b: String): Float {
        if (a == b) return 1f
        val wa = a.split(' ').filter { it.isNotEmpty() }.toSet()
        val wb = b.split(' ').filter { it.isNotEmpty() }.toSet()
        if (wa.isEmpty() || wb.isEmpty()) return 0f
        val shared = (wa intersect wb).size.toFloat()
        if (shared == 0f) return 0f
        return (2f * shared) / (wa.size + wb.size)
    }

    private fun bestTrack(query: TrackQuery, candidates: List<CatalogTrack>, minScore: Float = 0.68f): CatalogTrack? =
        candidates.map { it to scoreTrack(query, it) }
            .filter { it.second >= minScore }
            .maxByOrNull { it.second }
            ?.first

    private fun rankedTracks(query: TrackQuery, candidates: List<CatalogTrack>, minScore: Float = 0.65f): List<CatalogTrack> =
        candidates.map { it to scoreTrack(query, it) }
            .filter { it.second >= minScore }
            .sortedByDescending { it.second }
            .map { it.first }

    /** Shared lrc.red search (cached 15m) so lrc.red and Deezer reuse verified ISRCs. */
    private fun searchLrcRedHits(track: TrackQuery): List<LrcRedHit> {
        val artists = allArtists(track)
        val key = "${track.title.lowercase()}|${artists.joinToString(",").lowercase()}"
        val now = System.currentTimeMillis()
        lrcRedSearchCache[key]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.hits
            lrcRedSearchCache.remove(key)
        }
        val lock = lrcRedLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            val nowLocked = System.currentTimeMillis()
            lrcRedSearchCache[key]?.let { cached ->
                if (nowLocked < cached.expiresAtMs) return cached.hits
                lrcRedSearchCache.remove(key)
            }
            return searchLrcRedHitsLocked(track, artists, key)
        }
    }

    private fun searchLrcRedHitsLocked(track: TrackQuery, artists: List<String>, key: String): List<LrcRedHit> {
        val now = System.currentTimeMillis()

        val collected = LinkedHashMap<String, LrcRedHit>()
        // Try each credited artist (handles composer-first Indian tracks where lrc.red indexes the singer)
        for (artist in artists.take(3)) {
            for (h in fetchLrcRedQuery("${track.title} $artist".trim())) {
                collected.putIfAbsent(h.isrc, h)
            }
            if (collected.values.any { scoreTrack(track, CatalogTrack(it.isrc, it.title, it.artist, it.album, it.durationMs, it.isrc)) >= 0.78f }) {
                break
            }
        }
        if (collected.isEmpty()) {
            for (h in fetchLrcRedQuery(track.title)) {
                collected.putIfAbsent(h.isrc, h)
            }
        }
        val hits = collected.values.toList()
        if (lrcRedSearchCache.size > MAX_SEARCH_CACHE) {
            lrcRedSearchCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (lrcRedSearchCache.size > MAX_SEARCH_CACHE) lrcRedSearchCache.clear()
            lrcRedLocks.keys.removeIf { !lrcRedSearchCache.containsKey(it) }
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
        return rankedTracks(track, cands, minScore = 0.65f).mapNotNull { hitByIsrc[it.id] }
    }

    private fun fetchLrcRedTtml(primary: TrackQuery, fallback: TrackQuery?): String? {
        val explicitIsrc = primary.isrc?.takeIf { it.isNotBlank() } ?: fallback?.isrc?.takeIf { it.isNotBlank() }
        if (explicitIsrc != null) {
            httpGet("https://lrc.red/s/${enc(explicitIsrc)}.ttml")
                ?.takeIf { it.contains("<p", ignoreCase = true) }
                ?.let { return it }
        }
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
        val page = httpGet("https://music.apple.com/us/new", APPLE_HTML_HEADERS) ?: return null
        val scripts = APPLE_INDEX_JS_REGEX.findAll(page).map { it.value }.distinct()
        for (path in scripts) {
            val script = httpGet("https://music.apple.com$path", APPLE_HTML_HEADERS) ?: continue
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
        val explicitIsrc = track.isrc?.takeIf { it.isNotBlank() }
        val queryArtists = allArtists(track).take(3).ifEmpty { listOf("") }

        for (sf in storefronts) {
            // Fast exact path via catalog ISRC lookup when track.isrc is available
            if (explicitIsrc != null) {
                val isrcUrl = "https://amp-api.music.apple.com/v1/catalog/$sf/songs?filter[isrc]=${enc(explicitIsrc)}&l=en-US"
                val isrcRes = httpGetWithCode(isrcUrl, headers)
                if (isrcRes != null && isrcRes.first == 401 && !retried && SmoothLyricsConfig.appleMusicDevTokenOverride.isBlank()) {
                    return fetchAppleMusicDirect(track, retried = true)
                }
                val isrcId = if (isrcRes != null && isrcRes.first == 200 && isrcRes.second != null) {
                    runCatching {
                        json.parseToJsonElement(isrcRes.second!!).jsonObject["data"]?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
                    }.getOrNull()
                } else null
                if (isrcId != null) {
                    fetchAppleSongTtml(sf, isrcId, headers, retried, track)?.let { return it }
                }
            }

            for (artist in queryArtists) {
                val term = enc20(listOfNotNull(track.title, artist.takeIf { it.isNotBlank() }).joinToString(" "))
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

                for (matched in rankedTracks(track, candidates, minScore = 0.68f).take(2)) {
                    fetchAppleSongTtml(sf, matched.id, headers, retried, track)?.let { return it }
                }
            }
        }
        return null
    }

    private fun fetchAppleSongTtml(
        sf: String,
        songId: String,
        headers: Map<String, String>,
        retried: Boolean,
        track: TrackQuery,
    ): String? {
        for (endpoint in listOf("syllable-lyrics", "lyrics")) {
            val lyrUrl = "https://amp-api.music.apple.com/v1/catalog/$sf/songs/$songId/$endpoint?l=en-US"
            val lyrRes = httpGetWithCode(lyrUrl, headers) ?: continue
            if (lyrRes.first == 401 && !retried && SmoothLyricsConfig.appleMusicDevTokenOverride.isBlank()) {
                return fetchAppleMusicDirect(track, retried = true)
            }
            if (lyrRes.first != 200 || lyrRes.second == null) {
                if (endpoint == "syllable-lyrics" && lyrRes.first != 404) {
                    log("Apple Music $endpoint HTTP ${lyrRes.first} (sf=$sf, id=$songId)")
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
        return null
    }

    /**
     * Unison community lyrics.
     * Mochy's ModuleLyricsProvider doesn't pass TrackQuery.videoId, and uploads can differ from
     * the playing video ID (e.g. Topic audio vs MV), so we try ?v= first when present and then
     * fall back to ?song=...&artist=... verified with scoreTrack().
     */
    private fun fetchUnison(track: TrackQuery): Pair<String?, String>? {
        val vid = track.videoId?.takeIf { it.isNotBlank() }
        if (vid != null) {
            parseUnisonResponse(httpGet("https://unison.betterlyrics.org/lyrics?v=${enc(vid)}"), track, vid, verifyMeta = false)
                ?.let { return it }
        }
        val cleanTitle = cleanTrackTitle(track.title)
        val titles = listOf(cleanTitle, track.title.trim()).filter { it.isNotEmpty() }.distinct()
        val artists = allArtists(track).take(3)
        for (t in titles) {
            for (artist in artists) {
                val url = "https://unison.betterlyrics.org/lyrics?song=${enc(t)}&artist=${enc(artist)}"
                parseUnisonResponse(httpGet(url), track, vid, verifyMeta = true)?.let { return it }
            }
        }
        return null
    }

    private fun parseUnisonResponse(
        body: String?,
        track: TrackQuery,
        fallbackVid: String?,
        verifyMeta: Boolean,
    ): Pair<String?, String>? {
        if (body.isNullOrBlank()) return null
        return runCatching {
            val root = json.parseToJsonElement(body).jsonObject
            if (root["success"]?.jsonPrimitive?.content != "true") return@runCatching null
            val data = root["data"]?.jsonObject ?: return@runCatching null
            val lyr = data["lyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@runCatching null
            if (verifyMeta) {
                val metaTitle = data["song"]?.jsonPrimitive?.content.orEmpty()
                val metaArtist = data["artist"]?.jsonPrimitive?.content.orEmpty()
                if (metaTitle.isNotBlank() && metaArtist.isNotBlank()) {
                    val cand = CatalogTrack(
                        id = "unison",
                        title = metaTitle,
                        artist = metaArtist,
                        album = data["album"]?.jsonPrimitive?.content,
                        isrc = data["isrc"]?.jsonPrimitive?.content,
                    )
                    if (scoreTrack(track, cand) < 0.65f) return@runCatching null
                }
            }
            val respVid = data["videoId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: fallbackVid.orEmpty()
            val curator = data["curator"]?.jsonObject
            val submitterId = curator?.get("id")?.jsonPrimitive?.content.orEmpty()
            val submitterName = curator?.get("name")?.jsonPrimitive?.content.orEmpty()
            val credit = if (submitterName.isNotBlank() && respVid.isNotBlank()) "[unison:$respVid|$submitterId|$submitterName]" else null
            credit to lyr
        }.getOrNull()
    }

    /**
     * BetterLyrics TTML API (api.betterlyrics.org).
     * Tries WITH &al= first (BetterLyrics's cache key includes album, giving more keyless cache HITs),
     * then falls back without &al=, and stops on HTTP 401 once the public cache misses.
     */
    private fun fetchBetterLyricsTtml(track: TrackQuery): String? {
        val artists = (allArtists(track).take(3) + listOfNotNull(track.artists.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }))
            .distinct()
            .ifEmpty { listOf("") }
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        val album = track.album?.trim()?.takeIf { it.isNotEmpty() }
        val albumAttempts = if (album != null) listOf(album, null) else listOf(null)

        for (artist in artists) {
            for (al in albumAttempts) {
                val params = buildString {
                    append("s=").append(enc(track.title))
                    if (artist.isNotEmpty()) append("&a=").append(enc(artist))
                    if (al != null) append("&al=").append(enc(al))
                    if (durationSec > 0) append("&d=").append(durationSec)
                }
                val res = httpGetWithCode("https://api.betterlyrics.org/getLyrics?$params") ?: continue
                if (res.first == 401) {
                    if (al != null) continue
                    log("BetterLyrics HTTP 401 (cache miss — API key required)")
                    break
                }
                val body = res.second ?: continue
                val ttml = runCatching {
                    json.parseToJsonElement(body).jsonObject["ttml"]?.jsonPrimitive?.content?.takeIf { it.contains("<p") }
                }.getOrNull()
                if (ttml != null) return ttml
            }
        }
        return null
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
        val artistTerms = allArtists(track).map { it.lowercase() }.filter { it.length >= 3 }
        // Fast pre-filter before full scoreTrack scoring
        val shortlisted = index.filter { e ->
            val et = e.title.lowercase()
            et == normTitle || et.contains(normTitle) || normTitle.contains(et)
        }.ifEmpty {
            if (artistTerms.isEmpty()) return null
            index.filter { e ->
                val ea = e.artist.lowercase()
                artistTerms.any { it in ea }
            }
        }.take(20)
        if (shortlisted.isEmpty()) return null

        val cands = shortlisted.map { e -> CatalogTrack(e.file, e.title, e.artist, e.album) }
        val matched = bestTrack(track, cands) ?: return null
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

            val wordLines = lyr["synchronizedWordByWordLines"]?.jsonArray?.mapNotNull { el ->
                val obj = el.jsonObject
                val lineStartMs = obj["start"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                val rawWords = obj["words"]?.jsonArray ?: return@mapNotNull null
                val words = rawWords.mapNotNull { wEl ->
                    val wo = wEl.jsonObject
                    val wText = LyricsTimingFixer.normalizeSpaces(wo["word"]?.jsonPrimitive?.content.orEmpty())
                    if (wText.isEmpty()) return@mapNotNull null
                    val s = (wo["start"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: lineStartMs) / 1000.0
                    val e = (wo["end"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: (s * 1000.0 + 180.0)) / 1000.0
                    LyricsTimingFixer.Word(wText, s, maxOf(s + 0.02, e))
                }
                if (words.isEmpty()) return@mapNotNull null
                LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, joinDeezerWords(words.map { it.text }), words)
            }.orEmpty()

            val syncLines = lyr["synchronizedLines"]?.jsonArray?.mapNotNull { el ->
                val obj = el.jsonObject
                val ms = obj["milliseconds"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                val line = LyricsTimingFixer.normalizeSpaces(obj["line"]?.jsonPrimitive?.content.orEmpty())
                if (line.isEmpty()) null else LyricsTimingFixer.LyricLine(ms / 1000.0, line)
            }.orEmpty()

            // Deezer often word-syncs only a subset (e.g. Perfect: 35 word lines vs 54 synced lines).
            // Merge any missing lines from synchronizedLines by timestamp proximity so no chorus/outro vanishes.
            if (wordLines.isNotEmpty()) {
                val merged = wordLines.toMutableList()
                for (sl in syncLines) {
                    val alreadyCovered = merged.any { abs(it.startSec - sl.startSec) < 1.5 }
                    if (!alreadyCovered) merged.add(sl)
                }
                return@runCatching merged.sortedBy { it.startSec } to null
            }
            if (syncLines.isNotEmpty()) return@runCatching syncLines to null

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
        // Fallback: resolve ISRC via Apple Music's free public catalog (no Media-User-Token needed)
        val appleIsrcs = lookupPublicAppleIsrcs(cleanTrack)
        for (isrc in appleIsrcs) {
            if (isrc.equals(explicitIsrc, ignoreCase = true) || isrc in isrcs) continue
            resolveDeezerIdByIsrc(isrc, cleanTrack)?.let { return it }
        }
        val artist = primaryArtist(cleanTrack)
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
            bestTrack(cleanTrack, cands)?.id
        }.getOrNull()
    }

    /** Shared public Apple Music catalog lookup (cached 15m) returning verified (id, isrc) hits. */
    private fun lookupPublicAppleCatalog(track: TrackQuery): List<AppleCatalogHit> {
        val key = "${track.title.lowercase()}|${allArtists(track).joinToString(",").lowercase()}|${track.durationMs?.div(1000L) ?: 0L}"
        val now = System.currentTimeMillis()
        appleCatalogCache[key]?.let { cached ->
            if (now < cached.expiresAtMs) return cached.hits
            appleCatalogCache.remove(key)
        }
        val lock = appleCatalogLocks.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            val nowLocked = System.currentTimeMillis()
            appleCatalogCache[key]?.let { cached ->
                if (nowLocked < cached.expiresAtMs) return cached.hits
                appleCatalogCache.remove(key)
            }
            return lookupPublicAppleCatalogLocked(track, key)
        }
    }

    private fun lookupPublicAppleCatalogLocked(track: TrackQuery, key: String): List<AppleCatalogHit> {
        val now = System.currentTimeMillis()
        val devToken = getAppleDevToken() ?: return emptyList()
        val headers = APPLE_WEB_HEADERS + mapOf(
            "Authorization" to "Bearer $devToken",
            "Accept-Language" to "en-US,en;q=0.9",
        )
        val sf = SmoothLyricsConfig.appleStorefront.takeIf { it.length == 2 } ?: "in"
        val storefronts = listOf(sf, "us").distinct()
        var found: List<AppleCatalogHit> = emptyList()
        for (store in storefronts) {
            for (artist in allArtists(track).take(2).ifEmpty { listOf("") }) {
                val term = enc20(listOfNotNull(track.title, artist.takeIf { it.isNotBlank() }).joinToString(" "))
                val res = httpGetWithCode(
                    "https://amp-api.music.apple.com/v1/catalog/$store/search?term=$term&types=songs&limit=5&l=en-US",
                    headers,
                ) ?: continue
                if (res.first != 200 || res.second == null) continue
                val cands = runCatching {
                    val arr = json.parseToJsonElement(res.second!!).jsonObject["results"]?.jsonObject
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
                            isrc = attrs["isrc"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                        )
                    }
                }.getOrDefault(emptyList())
                val matched = rankedTracks(track, cands, minScore = 0.68f)
                    .map { AppleCatalogHit(it.id, it.isrc) }
                    .distinctBy { it.id }
                    .take(2)
                if (matched.isNotEmpty()) {
                    found = matched
                    break
                }
            }
            if (found.isNotEmpty()) break
        }
        if (appleCatalogCache.size > MAX_SEARCH_CACHE) {
            appleCatalogCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (appleCatalogCache.size > MAX_SEARCH_CACHE) appleCatalogCache.clear()
            appleCatalogLocks.keys.removeIf { !appleCatalogCache.containsKey(it) }
        }
        appleCatalogCache[key] = AppleCatalogCache(found, now + if (found.isNotEmpty()) SEARCH_CACHE_TTL_MS else MISS_CACHE_TTL_MS)
        return found
    }

    /** Resolves up to 2 verified ISRCs from the shared public Apple Music catalog cache. */
    private fun lookupPublicAppleIsrcs(track: TrackQuery): List<String> =
        lookupPublicAppleCatalog(track).mapNotNull { it.isrc }.distinct().take(2)

    /** Keyless Apple Music proxy fetcher shared by Zarz (api.zarz.moe) and Paxsenix (lyrics.paxsenix.org). */
    private fun fetchAppleProxy(baseUrl: String, cleanTrack: TrackQuery, rawTrack: TrackQuery): String? {
        val ids = lookupPublicAppleCatalog(cleanTrack).map { it.id }
            .ifEmpty { if (cleanTrack.title != rawTrack.title) lookupPublicAppleCatalog(rawTrack).map { it.id } else emptyList() }
        for (id in ids) {
            val res = httpGetWithCode("$baseUrl?id=${enc(id)}") ?: continue
            if (res.first != 200 || res.second == null) {
                debugLog("$baseUrl?id=$id HTTP ${res.first}")
                continue
            }
            val body = res.second!!
            val extracted = runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                root["ttmlContent"]?.jsonPrimitive?.content?.takeIf { it.contains("<p", ignoreCase = true) }
                    ?: root["elrcMultiPerson"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: root["elrc"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: root["lrc"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            }.getOrNull()
            if (extracted != null) return extracted
        }
        return null
    }

    /** Direct ISRC-keyed Apple TTML storage at lyrics-storage.binimum.org. */
    private fun fetchBiniLyricsStorage(cleanTrack: TrackQuery, rawTrack: TrackQuery): String? {
        val isrcs = buildList {
            rawTrack.isrc?.takeIf { it.isNotBlank() }?.let(::add)
            matchedLrcRedHits(cleanTrack).map { it.isrc }.forEach(::add)
            lookupPublicAppleIsrcs(cleanTrack).forEach(::add)
        }.distinct().take(3)
        for (isrc in isrcs) {
            val res = httpGetWithCode("https://lyrics-storage.binimum.org/${enc(isrc)}.ttml") ?: continue
            if (res.first == 200 && res.second?.contains("<p", ignoreCase = true) == true) {
                return res.second
            }
        }
        return null
    }

    /** LastWave Lyrics API (clashgram.org): keyless word-synced & line-synced JSON. */
    private fun fetchLastWave(cleanTrack: TrackQuery, rawTrack: TrackQuery): Pair<List<LyricsTimingFixer.LyricLine>, String?>? {
        val durSec = rawTrack.durationMs?.div(1000L)?.toInt() ?: 0
        for (artist in allArtists(cleanTrack).take(2).ifEmpty { listOf("") }) {
            val params = buildString {
                append("title=").append(enc(cleanTrack.title))
                if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
                if (durSec > 0) append("&duration=").append(durSec)
            }
            val res = httpGetWithCode("https://clashgram.org/v1/lyrics?$params") ?: continue
            if (res.first != 200 || res.second == null) continue
            val parsed = runCatching {
                val root = json.parseToJsonElement(res.second!!).jsonObject
                val rTitle = root["title"]?.jsonPrimitive?.content.orEmpty()
                val rArtist = root["artist"]?.jsonPrimitive?.content.orEmpty()
                val rDurMs = root["durationMs"]?.jsonPrimitive?.content?.toLongOrNull()
                if (rTitle.isNotBlank() && rArtist.isNotBlank()) {
                    val cand = CatalogTrack(
                        id = "lw",
                        title = rTitle,
                        artist = rArtist,
                        album = root["album"]?.jsonPrimitive?.content,
                        durationMs = rDurMs,
                        isrc = root["isrc"]?.jsonPrimitive?.content,
                    )
                    if (scoreTrack(rawTrack, cand) < 0.62f) return@runCatching null
                }
                val rawLines = root["lines"]?.jsonArray ?: return@runCatching null
                val out = mutableListOf<LyricsTimingFixer.LyricLine>()
                for (el in rawLines) {
                    val obj = el.jsonObject
                    val startMs = obj["start"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: continue
                    val endMs = obj["end"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: (startMs + 2000.0)
                    val isBg = obj["isBg"]?.jsonPrimitive?.content?.equals("true", ignoreCase = true) == true
                    val lineText = LyricsTimingFixer.normalizeSpaces(obj["text"]?.jsonPrimitive?.content.orEmpty())
                    if (lineText.isEmpty()) continue
                    val wordsArr = obj["words"]?.jsonArray
                    val words = if (wordsArr != null && wordsArr.isNotEmpty()) {
                        val rawWords = wordsArr.mapNotNull { wEl ->
                            val wo = wEl.jsonObject
                            val wt = LyricsTimingFixer.normalizeSpaces(wo["text"]?.jsonPrimitive?.content.orEmpty())
                            val ws = wo["start"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null
                            if (wt.isEmpty()) null else wt to ws
                        }
                        rawWords.mapIndexed { idx, (wt, ws) ->
                            val nextMs = rawWords.getOrNull(idx + 1)?.second ?: maxOf(ws + 150.0, endMs)
                            val s = ws / 1000.0
                            val e = maxOf(s + 0.02, nextMs / 1000.0)
                            LyricsTimingFixer.Word(wt, s, e)
                        }
                    } else {
                        emptyList()
                    }
                    out.add(LyricsTimingFixer.LyricLine(startMs / 1000.0, lineText, words, isBackground = isBg))
                }
                out.takeIf { it.isNotEmpty() }?.let { it to null }
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    /** LRCMux (api.lrcmux.dev): keyless KPOE v2 compat with metadata verification. */
    private fun fetchLrcMux(cleanTrack: TrackQuery, rawTrack: TrackQuery): Pair<List<LyricsTimingFixer.LyricLine>, Boolean>? {
        val durSec = rawTrack.durationMs?.div(1000L)?.toInt() ?: 0
        for (artist in allArtists(cleanTrack).take(2).ifEmpty { listOf("") }) {
            val params = buildString {
                append("title=").append(enc(cleanTrack.title))
                if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
                if (durSec > 0) append("&duration=").append(durSec)
            }
            val body = httpGet("https://api.lrcmux.dev/compat/kpoe/v2/lyrics/get?$params") ?: continue
            val parsed = runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                val meta = root["metadata"]?.jsonObject
                val metaTitle = meta?.get("title")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                val metaArtist = meta?.get("artist")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                val verified = if (metaTitle != null && metaArtist != null) {
                    val cand = CatalogTrack(
                        id = "lrcmux",
                        title = metaTitle,
                        artist = metaArtist,
                        album = meta["album"]?.jsonPrimitive?.content,
                        durationMs = parseClockDurationMs(meta["totalDuration"]?.jsonPrimitive?.content),
                    )
                    if (scoreTrack(rawTrack, cand) < 0.55f) return@runCatching null
                    true
                } else {
                    false
                }
                val lines = LyricsConverter.parseLyricsPlusJson(body).second.takeIf { it.isNotEmpty() }
                    ?: return@runCatching null
                lines to verified
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    /** Kuwo Music: search.kuwo.cn + www.kuwo.cn/openapi/v1/www/lyric/getlyric (line-synced). */
    private fun fetchKuwo(track: TrackQuery): List<LyricsTimingFixer.LyricLine>? {
        val kwHeaders = mapOf("Referer" to "https://www.kuwo.cn/")
        val collected = LinkedHashMap<String, CatalogTrack>()
        for (artist in allArtists(track).take(2).ifEmpty { listOf("") }) {
            val q = enc("${track.title} $artist".trim())
            val searchUrl = "https://search.kuwo.cn/r.s?client=kt&all=$q&pn=0&rn=5&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1"
            val body = httpGet(searchUrl, kwHeaders) ?: continue
            runCatching {
                val arr = json.parseToJsonElement(body).jsonObject["abslist"]?.jsonArray ?: return@runCatching
                for (el in arr) {
                    val obj = el.jsonObject
                    val rid = obj["MUSICRID"]?.jsonPrimitive?.content?.removePrefix("MUSIC_")?.takeIf { it.isNotBlank() } ?: continue
                    val name = decodeHtmlEntities(obj["SONGNAME"]?.jsonPrimitive?.content.orEmpty())
                    val art = decodeHtmlEntities(obj["ARTIST"]?.jsonPrimitive?.content.orEmpty().replace("&", ", "))
                    val album = decodeHtmlEntities(obj["ALBUM"]?.jsonPrimitive?.content.orEmpty()).takeIf { it.isNotBlank() }
                    val durMs = obj["DURATION"]?.jsonPrimitive?.content?.toLongOrNull()?.times(1000L)
                    collected.putIfAbsent(rid, CatalogTrack(rid, name, art, album, durMs))
                }
            }
            if (rankedTracks(track, collected.values.toList(), minScore = 0.72f).isNotEmpty()) break
        }
        val matched = bestTrack(track, collected.values.toList(), minScore = 0.68f) ?: return null
        val resp = httpGet("https://www.kuwo.cn/openapi/v1/www/lyric/getlyric?musicId=${enc(matched.id)}", kwHeaders) ?: return null
        return runCatching {
            val arr = json.parseToJsonElement(resp).jsonObject["data"]?.jsonObject
                ?.get("lrclist")?.jsonArray ?: return@runCatching null
            val out = arr.mapIndexedNotNull { idx, el ->
                val obj = el.jsonObject
                val t = obj["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapIndexedNotNull null
                val text = decodeHtmlEntities(obj["lineLyric"]?.jsonPrimitive?.content.orEmpty()).trim()
                if (text.isEmpty() || QQ_CREDIT_REGEX.containsMatchIn(text)) return@mapIndexedNotNull null
                if (idx == 0 && t < 1.5 && text.contains(" - ") && text.contains(track.title, ignoreCase = true)) return@mapIndexedNotNull null
                LyricsTimingFixer.LyricLine(t, text)
            }
            out.takeIf { it.size >= 3 }
        }.getOrNull()
    }

    /** HisAtri LrcApi (api.lrc.cx): keyless raw synced .lrc (strong across EN/JA/TA/ZH). */
    private fun fetchLrcApi(track: TrackQuery): String? {
        for (artist in allArtists(track).take(2).ifEmpty { listOf("") }) {
            val params = buildString {
                append("title=").append(enc(track.title))
                if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
                if (!track.album.isNullOrBlank()) append("&album=").append(enc(track.album!!))
            }
            val body = httpGet("https://api.lrc.cx/lyrics?$params") ?: continue
            val cleaned = cleanQqLyrics(body) ?: continue
            if (cleaned.lines().count { SYNCED_LINE_START_REGEX.containsMatchIn(it.trim()) } >= 3) {
                return cleaned
            }
        }
        return null
    }

    /** PetitLyrics (petitlyrics.com): Japanese / anime lyrics via HTML canvas with title verification. */
    private fun fetchPetitLyrics(track: TrackQuery): String? {
        val artist = primaryArtist(track)
        val params = buildString {
            append("title=").append(enc(track.title))
            if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
        }
        val searchHtml = httpGet("https://petitlyrics.com/search_lyrics?$params") ?: return null
        val normTitle = TrackMatcher.core(track.title)
        val ids = PETIT_ID_REGEX.findAll(searchHtml).map { it.groupValues[1] }.distinct().take(3)
        for (id in ids) {
            val pageHtml = httpGet("https://petitlyrics.com/lyrics/$id") ?: continue
            val pageTitle = Regex("""<title>(.*?)</title>""", RegexOption.IGNORE_CASE).find(pageHtml)
                ?.groupValues?.get(1)?.let(::decodeHtmlEntities).orEmpty()
            if (normTitle.isNotEmpty() && !TrackMatcher.core(pageTitle).contains(normTitle)) continue
            val canvasBody = PETIT_CANVAS_REGEX.find(pageHtml)?.groupValues?.get(1) ?: continue
            val text = decodeHtmlEntities(canvasBody)
                .replace("\r\n", "\n")
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            if (text.lines().size >= 3) return text
        }
        return null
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
                if (scoreTrack(track, cand) < 0.55f) return@runCatching null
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

    /**
     * Returns (lines, verified). LyricsPlus sometimes omits title/artist metadata completely
     * (e.g. returning Telugu dub for Tamil "Manasellam Mazhaiye"), so verified=false lets
     * Smooth Auto cross-check script agreement against verified sources before picking it.
     */
    private fun fetchLyricsPlus(track: TrackQuery): Pair<List<LyricsTimingFixer.LyricLine>, Boolean>? {
        val artists = allArtists(track).take(3).ifEmpty { listOf("") }
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        for (artist in artists) {
            val params = buildString {
                append("title=").append(enc(track.title))
                if (artist.isNotEmpty()) append("&artist=").append(enc(artist))
                if (!track.album.isNullOrBlank()) append("&album=").append(enc(track.album!!))
                if (durationSec > 0) append("&duration=").append(durationSec)
                if (!track.isrc.isNullOrBlank()) append("&isrc=").append(enc(track.isrc!!))
            }
            val body = httpGet("https://lyricsplus.binimum.org/v2/lyrics/get?$params") ?: continue
            val parsed = runCatching {
                val root = json.parseToJsonElement(body).jsonObject
                val meta = root["metadata"]?.jsonObject
                val metaTitle = meta?.get("title")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                val metaArtist = meta?.get("artist")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
                val verified = if (metaTitle != null && metaArtist != null) {
                    val cand = CatalogTrack(
                        id = "lp",
                        title = metaTitle,
                        artist = metaArtist,
                        album = meta["album"]?.jsonPrimitive?.content,
                        durationMs = parseClockDurationMs(meta["totalDuration"]?.jsonPrimitive?.content),
                    )
                    if (scoreTrack(track, cand) < 0.55f) return@runCatching null
                    true
                } else {
                    false
                }
                val lines = LyricsConverter.parseLyricsPlusJson(body).second.takeIf { it.isNotEmpty() }
                    ?: return@runCatching null
                lines to verified
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun fetchNetEase(track: TrackQuery): Pair<Boolean, String>? {
        val artists = allArtists(track).take(2).ifEmpty { listOf("") }
        val collected = LinkedHashMap<String, CatalogTrack>()
        for (artist in artists) {
            val kw = enc("${track.title} $artist".trim())
            val search = httpGet("https://music.163.com/api/cloudsearch/pc?s=$kw&type=1&limit=5") ?: continue
            runCatching {
                val songs = json.parseToJsonElement(search).jsonObject["result"]?.jsonObject
                    ?.get("songs")?.jsonArray ?: return@runCatching
                for (el in songs) {
                    val obj = el.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.content ?: continue
                    val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                    val arNames = obj["ar"]?.jsonArray?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }?.joinToString(", ").orEmpty()
                    val album = obj["al"]?.jsonObject?.get("name")?.jsonPrimitive?.content
                    val durMs = obj["dt"]?.jsonPrimitive?.content?.toLongOrNull()
                    collected.putIfAbsent(id, CatalogTrack(id, name, arNames, album, durMs))
                }
            }
            if (rankedTracks(track, collected.values.toList(), minScore = 0.72f).isNotEmpty()) break
        }
        // Try top 2 matched releases in case duplicate entry #1 has empty lyrics
        var lrcFallback: String? = null
        for (matched in rankedTracks(track, collected.values.toList(), minScore = 0.68f).take(2)) {
            val resp = httpGet("https://music.163.com/api/song/lyric?id=${matched.id}&lv=1&yv=1&tv=1") ?: continue
            val pair = runCatching {
                val root = json.parseToJsonElement(resp).jsonObject
                val yrc = root["yrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                if (yrc != null) return@runCatching true to yrc
                root["lrc"]?.jsonObject?.get("lyric")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { false to it }
            }.getOrNull() ?: continue
            if (pair.first) return pair
            if (lrcFallback == null) lrcFallback = pair.second
        }
        return lrcFallback?.let { false to it }
    }

    private fun fetchQqMusic(track: TrackQuery): Pair<List<LyricsTimingFixer.LyricLine>, String?>? {
        val leadArtist = primaryArtist(track)
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        // Fast word-synced QRC upgrade via BetterLyrics's keyless cache when available
        for (artist in allArtists(track).take(2)) {
            val qParams = buildString {
                append("s=").append(enc(track.title))
                if (artist.isNotEmpty()) append("&a=").append(enc(artist))
                if (durationSec > 0) append("&d=").append(durationSec)
            }
            val qRes = httpGetWithCode("https://api.betterlyrics.org/qq/getLyrics?$qParams") ?: continue
            if (qRes.first != 200 || qRes.second == null) continue
            val qrcLines = runCatching {
                val qrcXml = json.parseToJsonElement(qRes.second!!).jsonObject["lyrics"]?.jsonPrimitive?.content ?: return@runCatching emptyList()
                LyricsConverter.parseQqQrc(qrcXml)
            }.getOrDefault(emptyList())
            if (qrcLines.isNotEmpty()) return qrcLines to null
        }

        val queryStr = "${track.title} $leadArtist".trim()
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
                bestTrack(track, cands)?.id
            }.getOrNull()
        }
        if (sbMid != null) {
            fetchQqLyricByMid(sbMid, qqHeaders)?.let { return emptyList<LyricsTimingFixer.LyricLine>() to it }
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
            bestTrack(track, cands)?.id
        }.getOrNull() ?: return null
        return fetchQqLyricByMid(matched, qqHeaders)?.let { emptyList<LyricsTimingFixer.LyricLine>() to it }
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
        val durMs = track.durationMs ?: 0L
        val collected = LinkedHashMap<String, CatalogTrack>()
        for (artist in allArtists(track).take(2).ifEmpty { listOf("") }) {
            val kw = enc("$artist - ${track.title}".trim(' ', '-'))
            val search = httpGet("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=$kw&duration=$durMs")
                ?: continue
            runCatching {
                val arr = json.parseToJsonElement(search).jsonObject["candidates"]?.jsonArray ?: return@runCatching
                for (el in arr.take(5)) {
                    val obj = el.jsonObject
                    val id = obj["id"]?.jsonPrimitive?.content ?: continue
                    val key = obj["accesskey"]?.jsonPrimitive?.content ?: continue
                    collected.putIfAbsent("$id|$key", CatalogTrack("$id|$key", obj["song"]?.jsonPrimitive?.content.orEmpty(), obj["singer"]?.jsonPrimitive?.content.orEmpty(), durationMs = obj["duration"]?.jsonPrimitive?.content?.toLongOrNull()))
                }
            }
            if (rankedTracks(track, collected.values.toList(), minScore = 0.72f).isNotEmpty()) break
        }
        var lrcFallback: String? = null
        for (matched in rankedTracks(track, collected.values.toList(), minScore = 0.68f).take(2)) {
            val (id, key) = matched.id.split('|', limit = 2).takeIf { it.size == 2 } ?: continue
            val krcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=krc&charset=utf8")
            if (krcResp != null) {
                val lines = runCatching {
                    val b64 = json.parseToJsonElement(krcResp).jsonObject["content"]?.jsonPrimitive?.content ?: return@runCatching emptyList()
                    LyricsConverter.decodeKuGouKrc(Base64.getDecoder().decode(b64))
                }.getOrDefault(emptyList())
                if (lines.isNotEmpty()) return lines to null
            }
            if (lrcFallback == null) {
                val lrcResp = httpGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8")
                if (lrcResp != null) {
                    lrcFallback = runCatching {
                        val b64 = json.parseToJsonElement(lrcResp).jsonObject["content"]?.jsonPrimitive?.content ?: return@runCatching null
                        String(Base64.getDecoder().decode(b64), Charsets.UTF_8).takeIf { it.isNotBlank() }
                    }.getOrNull()
                }
            }
        }
        return lrcFallback?.let { emptyList<LyricsTimingFixer.LyricLine>() to it }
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
        val leadArtist = primaryArtist(track)
        val rawArtist = track.artists.firstOrNull().orEmpty().trim()
        val durationSec = track.durationMs?.div(1000L)?.toInt() ?: 0
        val queries = buildList {
            if (!track.album.isNullOrBlank()) add(rawArtist to track.album)
            add(leadArtist to null)
            if (rawArtist.isNotEmpty() && !rawArtist.equals(leadArtist, ignoreCase = true)) {
                add(rawArtist to null)
            }
        }
        for ((artist, album) in queries) {
            val params = buildString {
                append("track_name=").append(enc(track.title))
                if (artist.isNotEmpty()) append("&artist_name=").append(enc(artist))
                if (!album.isNullOrBlank()) append("&album_name=").append(enc(album))
                if (durationSec > 0) append("&duration=").append(durationSec)
            }
            val body = httpGet("https://lrclib.net/api/get?$params") ?: continue
            val hit = runCatching {
                val obj = json.parseToJsonElement(body).jsonObject
                val respDur = obj["duration"]?.jsonPrimitive?.content?.toDoubleOrNull()
                if (respDur != null && durationSec > 0 && abs(respDur - durationSec) > 4.0) return@runCatching null
                obj["syncedLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: obj["plainLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            }.getOrNull()
            if (hit != null) return hit
        }
        // Fall back to /api/search for multi-artist / composer-first credits
        for (artist in allArtists(track).take(2).ifEmpty { listOf("") }) {
            val sq = buildString {
                append("track_name=").append(enc(track.title))
                if (artist.isNotEmpty()) append("&artist_name=").append(enc(artist))
            }
            val sBody = httpGet("https://lrclib.net/api/search?$sq") ?: continue
            val hit = runCatching {
                val arr = json.parseToJsonElement(sBody).jsonArray
                val cands = arr.mapNotNull { el ->
                    val obj = el.jsonObject
                    val synced = obj["syncedLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    val plain = obj["plainLyrics"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    val lyr = synced ?: plain ?: return@mapNotNull null
                    val id = (obj["id"]?.jsonPrimitive?.content ?: lyr.hashCode().toString())
                    val durMs = obj["duration"]?.jsonPrimitive?.content?.toDoubleOrNull()?.times(1000.0)?.roundToLong()
                    CatalogTrack(
                        id = "$id|${if (synced != null) "s" else "p"}|$lyr",
                        title = obj["trackName"]?.jsonPrimitive?.content.orEmpty(),
                        artist = obj["artistName"]?.jsonPrimitive?.content.orEmpty(),
                        album = obj["albumName"]?.jsonPrimitive?.content,
                        durationMs = durMs,
                    )
                }
                val sorted = rankedTracks(track, cands, minScore = 0.68f)
                val pick = sorted.firstOrNull { it.id.contains("|s|") } ?: sorted.firstOrNull()
                pick?.id?.substringAfter("|")?.substringAfter("|")
            }.getOrNull()
            if (hit != null) return hit
        }
        return null
    }

    private fun fetchGeniusPlain(track: TrackQuery): String? {
        val artists = allArtists(track).take(3).ifEmpty { listOf("") }
        val collected = LinkedHashMap<String, CatalogTrack>()
        for (artist in artists) {
            val q = listOfNotNull(track.title, artist.takeIf { it.isNotBlank() }).joinToString(" ")
            val searchBody = httpGet("https://genius.com/api/search/song?q=${enc(q)}") ?: continue
            runCatching {
                val sections = json.parseToJsonElement(searchBody).jsonObject["response"]?.jsonObject?.get("sections")?.jsonArray ?: return@runCatching
                for (sec in sections) {
                    if (sec.jsonObject["type"]?.jsonPrimitive?.content != "song") continue
                    for (h in sec.jsonObject["hits"]?.jsonArray.orEmpty()) {
                        val r = h.jsonObject["result"]?.jsonObject ?: continue
                        val url = r["url"]?.jsonPrimitive?.content ?: continue
                        val title = r["title"]?.jsonPrimitive?.content.orEmpty()
                        val art = r["primary_artist"]?.jsonObject?.get("name")?.jsonPrimitive?.content.orEmpty()
                        collected.putIfAbsent(url, CatalogTrack(url, title, art))
                    }
                }
            }
            if (bestTrack(track, collected.values.toList()) != null) break
        }
        val matched = bestTrack(track, collected.values.toList()) ?: return null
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

    /** Plain fallback #2 via api.lyrics.ovh (tries each credited artist). */
    private fun fetchLyricsOvhPlain(track: TrackQuery): String? {
        for (artist in allArtists(track).take(3)) {
            val url = "https://api.lyrics.ovh/v1/${enc20(artist)}/${enc20(track.title)}"
            val body = httpGet(url) ?: continue
            val hit = runCatching {
                json.parseToJsonElement(body).jsonObject["lyrics"]?.jsonPrimitive?.content
                    ?.replace("\r\n", "\n")
                    ?.replace('\u00A0', ' ')
                    ?.lines()
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.joinToString("\n")
                    ?.takeIf { it.isNotBlank() }
            }.getOrNull()
            if (hit != null) return hit
        }
        return null
    }

    private fun decodeHtmlEntities(s: String): String {
        var out = s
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
        if ("&#" in out) {
            out = NUMERIC_HEX_ENTITY_REGEX.replace(out) { m ->
                m.groupValues[1].toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
            }
            out = NUMERIC_DEC_ENTITY_REGEX.replace(out) { m ->
                m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
            }
        }
        return out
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
        val urlHost = runCatching { URI(url).host?.lowercase() }.getOrNull()
        val now = System.currentTimeMillis()
        if (urlHost != null) {
            val blockedUntil = hostBlockedUntilMs[urlHost]
            if (blockedUntil != null) {
                if (now < blockedUntil) return@runCatching null
                hostBlockedUntilMs.remove(urlHost, blockedUntil)
            }
        }
        val h = host
        val allHeaders = buildMap {
            put("User-Agent", h?.userAgent ?: "Mochy (+https://github.com/realidkroo/Mochy-Music)")
            put("Accept", "application/json, text/plain, */*")
            putAll(headers)
        }
        val result: Pair<Int, String?> = if (h != null) {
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
        // Only cool down on rate-limit / outage / block codes — NEVER on 404 ("song not found").
        if (urlHost != null && urlHost != "amp-api.music.apple.com" && urlHost != "music.apple.com") {
            val cooldownMs = when (result.first) {
                429, 503 -> 60_000L
                403 -> 120_000L
                else -> 0L
            }
            if (cooldownMs > 0L) {
                hostBlockedUntilMs[urlHost] = now + cooldownMs
                debugLog("Cooldown ${cooldownMs / 1000}s for $urlHost (HTTP ${result.first})")
            }
        }
        result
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

    private fun debugLog(msg: String) {
        if (SmoothLyricsConfig.debugLogs) log(msg)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    private fun enc20(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    companion object {
        const val ID_AUTO_PARALLEL = "smooth-auto-parallel"
        const val ID_APPLE_DIRECT = "smooth-apple-music"
        const val ID_LRCRED = "smooth-lrc-red"
        const val ID_ZARZ = "smooth-zarz"
        const val ID_PAXSENIX = "smooth-paxsenix"
        const val ID_BINIMUM_STORAGE = "smooth-binimum-storage"
        const val ID_UNISON = "smooth-unison"
        const val ID_LASTWAVE = "smooth-lastwave"
        const val ID_LYRICSPLUS = "smooth-lyricsplus"
        const val ID_LRCMUX = "smooth-lrcmux"
        const val ID_BETTERLYRICS = "smooth-betterlyrics"
        const val ID_AMLL_TTML = "smooth-amll-ttml"
        const val ID_DEEZER = "smooth-deezer"
        const val ID_NETEASE = "smooth-netease"
        const val ID_KUGOU = "smooth-kugou"
        const val ID_QQMUSIC = "smooth-qqmusic"
        const val ID_KUWO = "smooth-kuwo"
        const val ID_LRCAPI = "smooth-lrcapi"
        const val ID_PETITLYRICS = "smooth-petitlyrics"
        const val ID_SIMPMUSIC = "smooth-simpmusic"
        const val ID_LRCLIB = "smooth-lrclib"
        const val ID_GENIUS = "smooth-genius"
        const val ID_LYRICS_OVH = "smooth-lyrics-ovh"

        private val INDIVIDUAL_PRIORITY = listOf(
            ID_APPLE_DIRECT,
            ID_LRCRED,
            ID_ZARZ,
            ID_PAXSENIX,
            ID_BINIMUM_STORAGE,
            ID_UNISON,
            ID_LASTWAVE,
            ID_LYRICSPLUS,
            ID_LRCMUX,
            ID_BETTERLYRICS,
            ID_AMLL_TTML,
            ID_DEEZER,
            ID_NETEASE,
            ID_KUGOU,
            ID_QQMUSIC,
            ID_KUWO,
            ID_LRCAPI,
            ID_PETITLYRICS,
            ID_SIMPMUSIC,
            ID_LRCLIB,
            ID_GENIUS,
            ID_LYRICS_OVH,
        )

        private const val PER_PROVIDER_TIMEOUT_MS = 10_500L
        private const val AUTO_HARD_TIMEOUT_MS = 10_000L
        private const val AUTO_WORD_WAIT_MS = 8_000L
        private const val WORD_GRACE_WINDOW_MS = 2_800L
        private const val UNVERIFIED_GRACE_WINDOW_MS = 3_500L
        private const val NON_DUET_WORD_CACHE_TTL_MS = 10_000L
        private const val SUBOPTIMAL_AUTO_CACHE_TTL_MS = 5_000L
        private val AGENT_TAG_REGEX = Regex("""\{agent:([^}]+)\}""")
        private val CHINESE_IDS = setOf(ID_NETEASE, ID_KUGOU, ID_QQMUSIC, ID_KUWO)
        private val CJK_SCRIPTS = setOf("HAN", "KANA")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val ARTIST_SPLIT_REGEX = Regex("""\s*(?:,|&|;|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b)\s*""", RegexOption.IGNORE_CASE)
        private val ARTIST_SPLIT_MULTI_REGEX = Regex("""\s*(?:,|&|;|/|\+|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b|\band\b)\s*""", RegexOption.IGNORE_CASE)
        private val FROM_SOUNDTRACK_REGEX = Regex("""\s*[(\[]\s*from\s+[^)\]]*[)\]]|\s*-\s*from\s+.*$""", RegexOption.IGNORE_CASE)
        private val VERSION_WORDS_REGEX = listOf(
            "remix", "live", "acoustic", "instrumental", "karaoke", "sped up", "speed up", "slowed",
            "nightcore", "demo", "cover", "unplugged", "orchestral", "piano", "acapella", "a cappella",
            "mashup", "reverb", "8d", "lofi", "lo-fi", "stripped", "extended",
        ).map { Regex("""\b${Regex.escape(it)}\b""") }
        private val MOCHY_LINE_REGEX = Regex("""^(\[\d{1,2}:\d{2}\.\d{2,3}\](?:\{[^}]+\})*)(.*)$""")
        private val PIPE_WORD_LINE_REGEX = Regex("""^<[^<>|]+:\d+(?:\.\d+)?:\d+(?:\.\d+)?(?:\|[^<>|]+:\d+(?:\.\d+)?:\d+(?:\.\d+)?)*>$""")
        private val NUMERIC_HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")
        private val NUMERIC_DEC_ENTITY_REGEX = Regex("""&#(\d+);""")
        private const val HIT_CACHE_TTL_MS = 30L * 60L * 1000L
        private const val FALLBACK_ROM_CACHE_TTL_MS = 15L * 1000L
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
        private val APPLE_HTML_HEADERS = mapOf(
            "Origin" to "https://music.apple.com",
            "Referer" to "https://music.apple.com/",
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36",
            "Accept" to "text/html,application/xhtml+xml,application/javascript,*/*;q=0.8",
        )

        private val SYNCED_LINE_START_REGEX = Regex("""^\[\d{1,2}:\d{2}\.\d{2,3}\]""")
        private val SYNCED_LINE_MULTI_REGEX = Regex("""^\[\d{1,2}:\d{2}\.\d{2,3}\]""", RegexOption.MULTILINE)
        private val ENHANCED_TAG_REGEX = Regex("""<\d{1,2}:\d{2}\.\d{2,3}>""")
        private val CLEAN_BRACKETS_REGEX = Regex("""\s*(?:[(\[]\s*(?:from|feat\.?|ft\.?|featuring|original motion picture|soundtrack|official|lyric|audio|video|anniversary edition|tv\s*size|short\s*ver\.?|full\s*ver\.?|movie\s*ver\.?)[^)\]]*[)\]]|[「『【][^」』】]*(?:tv|ver\.?|full|size|ost|theme|ed|op)[^」』】]*[」』】])""", RegexOption.IGNORE_CASE)
        private val CLEAN_SUFFIX_REGEX = Regex("""\s*-\s*(?:from\s+".*"|single|remaster(?:ed)?(?:\s+\d{4})?|tv\s*size|full\s*ver\.?|short\s*ver\.?)\s*$""", RegexOption.IGNORE_CASE)
        private val PETIT_ID_REGEX = Regex("""/lyrics/(\d+)""")
        private val PETIT_CANVAS_REGEX = Regex("""<canvas[^>]*id=["']lyrics["'][^>]*>(.*?)</canvas>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val APPLE_INDEX_JS_REGEX = Regex("""/assets/index(?:-legacy)?[~-][a-zA-Z0-9_-]+\.js""")
        private val APPLE_JWT_REGEX = Regex("""eyJ[a-zA-Z0-9_-]+\.eyJ[a-zA-Z0-9_-]+\.[a-zA-Z0-9_-]+""")
        private val LRC_TIME_PREFIX_REGEX = Regex("""^(?:\[\d{1,2}:\d{2}(?:\.\d{1,3})?\])+""")
        private val LRC_SINGLE_TIME_REGEX = Regex("""\[(\d{1,2}):(\d{2}(?:\.\d{1,3})?)\]""")
        private val QQ_CREDIT_REGEX = Regex("""^(?:(?:Written|Lyrics|Composed|Arranged|Produced|Mixed|Mastered|Recorded|Vocal|Vocals|Music|Words|Original|Translated)\s+by\s*[:：]|(?:作?词|作?曲|编曲|制作人?|附加制作|混音师?|母带|录音(?:师)?|监制|统筹|发行|出品|企划|人声|和声|[\u4E00-\u9FFF]{0,6}(?:吉他|管风琴|提琴|工程师|助理)|贝斯|鼓|长笛|单簧管|打击乐|钢琴|键盘|OP|SP)\s*[:：])""", RegexOption.IGNORE_CASE)
        private val GENIUS_CONTAINER_OPEN_REGEX = Regex("""<div\b[^>]*data-lyrics-container="true"[^>]*>""", RegexOption.IGNORE_CASE)
        private val GENIUS_EXCLUDE_OPEN_REGEX = Regex("""<div\b[^>]*data-exclude-from-selection="true"[^>]*>""", RegexOption.IGNORE_CASE)
        private val DIV_TAG_REGEX = Regex("""<(/?)div\b[^>]*>""", RegexOption.IGNORE_CASE)
        private val GENIUS_NOISE_REGEX = Regex("""^(?:\d+\s+Contributors?.*|Translations.*|Embed$|See .* Live$|Get tickets as low as.*|You might also like)$""", RegexOption.IGNORE_CASE)
        private val BR_TAG_REGEX = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
        private val ANY_HTML_TAG_REGEX = Regex("""<[^>]+>""")
    }
}
