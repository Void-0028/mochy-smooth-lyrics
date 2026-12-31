package com.mochyy.mochymusic.module.smoothlyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

/**
 * Keyless hybrid romanizer for 100+ non-Latin languages with strict sync preservation.
 *
 * - ONLINE ("auto"): Uses Google Translate's dt=rm phonetic endpoint with the " [[#]] "
 *   delimiter (live-verified to survive intact across JA, TA, HI, ML, KO, ZH, AR unlike
 *   newlines which Google collapses). Dynamic byte-budget chunking turns an entire 50-line
 *   song into 1-2 HTTP requests (~260-330ms total) instead of 40-60 requests, avoiding
 *   rate limits completely. Strips macrons/tone diacritics for clean readable lyrics.
 * - OFFLINE fallback ("offline" or network failure): Pure Kotlin Unicode tables for
 *   Hangul, Hiragana/Katakana, Cyrillic, Greek, Arabic, and 8 Indic scripts.
 * - Script-safe: caller runs script/language consensus on RAW lyrics BEFORE romanizing.
 */
object HybridRomanizer {
    enum class Mode {
        OFF, AUTO, OFFLINE;

        companion object {
            fun fromId(id: String?): Mode = when (id?.trim()?.lowercase()) {
                "auto", "online", "hybrid" -> AUTO
                "offline" -> OFFLINE
                else -> OFF
            }
        }
    }

    private const val BATCH_DELIMITER = " [[#]] "
    private const val MAX_ENCODED_CHUNK_BYTES = 3200
    private const val MAX_LINE_CACHE = 1500
    private const val MAX_PERSISTED_LINES = 250
    private val SPLIT_REGEX = Regex("""\s*\[\[\s*#\s*\]\]\s*""")
    private val COMBINING_MARKS_REGEX = Regex("""\p{M}+""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val json = Json { ignoreUnknownKeys = true }
    private val lineCache = ConcurrentHashMap<String, String>()
    @Volatile
    private var cacheLoaded = false
    @Volatile
    private var lastPersistMs = 0L

    fun loadPersistedCache() {
        if (cacheLoaded) return
        cacheLoaded = true
        val raw = SmoothLyricsConfig.romanizedLineCacheJson
        if (raw.isBlank()) return
        runCatching {
            val obj = json.parseToJsonElement(raw).jsonObject
            for ((k, v) in obj) {
                val valStr = v.jsonPrimitive.content
                if (k.isNotBlank() && valStr.isNotBlank()) lineCache[k] = valStr
            }
        }
    }

    private fun persistCacheIfNeeded(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPersistMs < 30_000L) return
        lastPersistMs = now
        runCatching {
            val snapshot = lineCache.entries.take(MAX_PERSISTED_LINES)
            val obj = buildJsonObject {
                for ((k, v) in snapshot) {
                    put(k, v)
                }
            }
            SmoothLyricsConfig.romanizedLineCacheJson = obj.toString()
        }
    }

    fun needsRomanization(text: String): Boolean {
        for (ch in text) {
            if (ch.isLetter() && ch.code > 0x024F) return true
        }
        return false
    }

    /** Detects the dominant non-Latin script for explicit Google dt=rm sl= and cross-source checks. */
    fun detectDominantScript(text: String): String {
        val counts = HashMap<String, Int>()
        var kanaCount = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            val c = ch.code
            val script = when {
                c in 0x3040..0x30FF -> { kanaCount++; "KANA" }
                c in 0x4E00..0x9FFF || c in 0x3400..0x4DBF -> "HAN"
                c in 0xAC00..0xD7AF || c in 0x1100..0x11FF -> "HANGUL"
                c in 0x0B80..0x0BFF -> "TAMIL"
                c in 0x0C00..0x0C7F -> "TELUGU"
                c in 0x0D00..0x0D7F -> "MALAYALAM"
                c in 0x0C80..0x0CFF -> "KANNADA"
                c in 0x0900..0x097F -> "DEVANAGARI"
                c in 0x0980..0x09FF -> "BENGALI"
                c in 0x0A80..0x0AFF -> "GUJARATI"
                c in 0x0A00..0x0A7F -> "GURMUKHI"
                c in 0x0600..0x06FF || c in 0x0750..0x077F -> "ARABIC"
                c in 0x0590..0x05FF -> "HEBREW"
                c in 0x0E00..0x0E7F -> "THAI"
                c in 0x0400..0x04FF -> "CYRILLIC"
                c in 0x0370..0x03FF -> "GREEK"
                c in 0x0041..0x024F -> "LATIN"
                else -> continue
            }
            counts[script] = (counts[script] ?: 0) + 1
        }
        if (counts.isEmpty()) return "UNKNOWN"
        // Any meaningful kana means Japanese, even if Kanji (HAN) outnumbers Kana
        if (kanaCount >= 3) return "KANA"
        val nonLatin = counts.filterKeys { it != "LATIN" }
        val topNonLatin = nonLatin.maxByOrNull { it.value }
        val latinCount = counts["LATIN"] ?: 0
        if (topNonLatin != null && topNonLatin.value * 4 >= latinCount) {
            return topNonLatin.key
        }
        return counts.maxByOrNull { it.value }?.key ?: "UNKNOWN"
    }

    private fun googleLangCode(script: String): String = when (script) {
        "KANA" -> "ja"
        "HAN" -> "zh-CN"
        "HANGUL" -> "ko"
        "TAMIL" -> "ta"
        "TELUGU" -> "te"
        "MALAYALAM" -> "ml"
        "KANNADA" -> "kn"
        "DEVANAGARI" -> "hi"
        "BENGALI" -> "bn"
        "GUJARATI" -> "gu"
        "GURMUKHI" -> "pa"
        "ARABIC" -> "ar"
        "HEBREW" -> "iw"
        "THAI" -> "th"
        "CYRILLIC" -> "ru"
        "GREEK" -> "el"
        else -> "auto"
    }

    data class RomanizeResult(
        val lines: List<LyricsTimingFixer.LyricLine>,
        val usedOfflineFallback: Boolean,
    )

    fun romanizeLines(
        lines: List<LyricsTimingFixer.LyricLine>,
        mode: Mode,
        httpGet: (String) -> String?,
    ): List<LyricsTimingFixer.LyricLine> = romanizeLinesWithStatus(lines, mode, httpGet).lines

    fun romanizeLinesWithStatus(
        lines: List<LyricsTimingFixer.LyricLine>,
        mode: Mode,
        httpGet: (String) -> String?,
    ): RomanizeResult {
        if (mode == Mode.OFF || lines.isEmpty()) return RomanizeResult(lines, usedOfflineFallback = false)
        loadPersistedCache()
        val indicesToConvert = lines.indices.filter { needsRomanization(lines[it].text) }
        if (indicesToConvert.isEmpty()) return RomanizeResult(lines, usedOfflineFallback = false)

        val onlineMap = HashMap<Int, String>(indicesToConvert.size)
        val langByIndex = HashMap<Int, String>(indicesToConvert.size)
        if (mode == Mode.AUTO) {
            // Detect song-level Japanese so Kanji-only lines inside JP songs use sl=ja (never sl=zh-CN)
            val songIsJapanese = detectDominantScript(indicesToConvert.joinToString(" ") { lines[it].text }) == "KANA"
            // Group lines by per-line dominant script so mixed-language songs send exact sl= per group
            val grouped = HashMap<String, MutableList<Int>>()
            for (idx in indicesToConvert) {
                val detected = detectDominantScript(lines[idx].text)
                val sl = if (songIsJapanese && (detected == "HAN" || detected == "KANA")) "ja" else googleLangCode(detected)
                langByIndex[idx] = sl
                grouped.getOrPut(sl) { mutableListOf() }.add(idx)
            }
            var fetchedAny = false
            for ((sl, idxs) in grouped) {
                val uncached = idxs.filter { !lineCache.containsKey("$sl|${lines[it].text}") }
                if (uncached.isNotEmpty()) {
                    val chunks = buildChunks(uncached.map { lines[it].text }, MAX_ENCODED_CHUNK_BYTES)
                    for (chunk in chunks) {
                        resolveChunkOnline(chunk, sl, httpGet)
                        fetchedAny = true
                    }
                }
            }
            if (fetchedAny) persistCacheIfNeeded(force = false)
            for (idx in indicesToConvert) {
                val sl = langByIndex[idx] ?: "auto"
                lineCache["$sl|${lines[idx].text}"]?.let { onlineMap[idx] = it }
            }
        }

        var usedFallback = false
        val out = lines.mapIndexed { idx, line ->
            if (!needsRomanization(line.text)) return@mapIndexed line
            val online = onlineMap[idx]
            if (mode == Mode.AUTO && online == null) usedFallback = true
            val romanized = (online ?: offlineTransliterate(line.text)).trim()
            if (romanized.isEmpty() || romanized == line.text) return@mapIndexed line
            val newWords = remapWordsToRomanized(line.words, line.text, romanized)
            line.copy(text = romanized, words = newWords)
        }
        return RomanizeResult(out, usedOfflineFallback = usedFallback)
    }

    private fun buildChunks(texts: List<String>, maxEncodedBytes: Int): List<List<String>> {
        val delimBytes = enc(BATCH_DELIMITER).length
        val out = mutableListOf<List<String>>()
        var cur = mutableListOf<String>()
        var curBytes = 0
        for (t in texts) {
            val clean = t.replace('\n', ' ').trim()
            val cost = enc(clean).length + (if (cur.isEmpty()) 0 else delimBytes)
            if (cur.isNotEmpty() && curBytes + cost > maxEncodedBytes) {
                out.add(cur)
                cur = mutableListOf()
                curBytes = 0
            }
            cur.add(t)
            curBytes += cost
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    /**
     * Sends one delimited batch to Google dt=rm.
     * If a batch ever splits unevenly, bisects recursively instead of bursting 40+ 1-line calls.
     */
    private fun resolveChunkOnline(chunk: List<String>, sl: String, httpGet: (String) -> String?) {
        if (chunk.isEmpty()) return
        val joined = chunk.joinToString(BATCH_DELIMITER) { it.replace('\n', ' ').trim() }
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=en&dt=rm&q=${enc(joined)}"
        val raw = httpGet(url)?.let(::parseGoogleRm)
        if (raw != null) {
            val parts = raw.split(SPLIT_REGEX).map { normalizeRomanization(it) }
            if (parts.size == chunk.size) {
                if (lineCache.size > MAX_LINE_CACHE) lineCache.clear()
                chunk.forEachIndexed { pos, orig ->
                    val r = parts[pos]
                    if (r.isNotEmpty() && !needsRomanization(r)) lineCache["$sl|$orig"] = r
                }
                return
            }
        }
        if (chunk.size <= 1) return
        val mid = chunk.size / 2
        resolveChunkOnline(chunk.subList(0, mid), sl, httpGet)
        resolveChunkOnline(chunk.subList(mid, chunk.size), sl, httpGet)
    }

    /** Null-safe parser for Google Translate dt=rm JSON array. */
    private fun parseGoogleRm(body: String): String? = runCatching {
        val root = json.parseToJsonElement(body).jsonArray
        val segments = root.getOrNull(0)?.jsonArray ?: return@runCatching null
        buildString {
            for (seg in segments) {
                val arr = runCatching { seg.jsonArray }.getOrNull() ?: continue
                val rm = arr.getOrNull(3)?.jsonPrimitive?.content
                if (!rm.isNullOrEmpty()) append(rm)
            }
        }.trim().takeIf { it.isNotEmpty() }
    }.getOrNull()

    /** Strips macrons/tone diacritics (ī->i, ō->o, ǎ->a) and collapses stray spaces. */
    private fun normalizeRomanization(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /**
     * Remaps original syllable/word timestamps onto [romanizedLine] tokens without fake
     * linear smearing:
     * - For spaced scripts with identical token counts, keeps exact 1-to-1 timestamps.
     * - For unspaced CJK/Thai (even if counts happen to coincide!) or merged/split words,
     *   projects tokens through a piecewise-linear CDF over the real (startSec, endSec)
     *   intervals weighted by [LyricsTimingFixer.sungLength] so real pauses and tempo stay intact.
     */
    fun remapWordsToRomanized(
        origWords: List<LyricsTimingFixer.Word>,
        origText: String,
        romanizedLine: String,
    ): List<LyricsTimingFixer.Word> {
        if (origWords.isEmpty()) return emptyList()
        val tokens = romanizedLine.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        val hasUnspaced = LyricsConverter.hasUnspacedScript(origText) ||
            origWords.any { LyricsConverter.hasUnspacedScript(it.text) }
        if (!hasUnspaced && tokens.size == origWords.size) {
            return tokens.mapIndexed { i, tok ->
                LyricsTimingFixer.Word(tok, origWords[i].startSec, origWords[i].endSec)
            }
        }

        // Build cumulative phonetic-weight intervals mapped onto the real sung timestamps
        val sortedOrig = origWords.sortedBy { it.startSec }
        val weights = DoubleArray(sortedOrig.size) { i -> LyricsTimingFixer.sungLength(sortedOrig[i].text) }
        val cumStarts = DoubleArray(sortedOrig.size)
        val cumEnds = DoubleArray(sortedOrig.size)
        var acc = 0.0
        for (i in sortedOrig.indices) {
            cumStarts[i] = acc
            acc += weights[i]
            cumEnds[i] = acc
        }
        val totalWeight = acc.coerceAtLeast(1.0)

        fun timeAt(pos: Double, preferNextAtBoundary: Boolean): Double {
            val p = pos.coerceIn(0.0, totalWeight)
            for (i in sortedOrig.indices) {
                val cs = cumStarts[i]
                val ce = cumEnds[i]
                val inside = if (preferNextAtBoundary && i < sortedOrig.lastIndex) p < ce else p <= ce
                if (inside) {
                    val w = sortedOrig[i]
                    val ws = w.startSec
                    val we = maxOf(ws + 0.015, w.endSec)
                    val frac = ((p - cs) / (ce - cs).coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
                    return ws + (we - ws) * frac
                }
            }
            val last = sortedOrig.last()
            return maxOf(last.startSec + 0.015, last.endSec)
        }

        val totalChars = tokens.sumOf { it.length.coerceAtLeast(1) }.toDouble()
        var charAcc = 0.0
        var prevEnd = 0.0
        val out = ArrayList<LyricsTimingFixer.Word>(tokens.size)
        for (i in tokens.indices) {
            val tok = tokens[i]
            val fStart = (charAcc / totalChars) * totalWeight
            charAcc += tok.length.coerceAtLeast(1)
            val fEnd = if (i == tokens.lastIndex) totalWeight else (charAcc / totalChars) * totalWeight
            val rawStart = timeAt(fStart, preferNextAtBoundary = true)
            val rawEnd = timeAt(fEnd, preferNextAtBoundary = false)
            val start = if (i == 0) rawStart else maxOf(rawStart, prevEnd + 0.005)
            val end = maxOf(start + 0.015, rawEnd)
            out.add(LyricsTimingFixer.Word(tok, start, end))
            prevEnd = end
        }
        // Keep the last token aligned without extending past the final syllable end
        val lastOrigEnd = maxOf(sortedOrig.last().startSec + 0.015, sortedOrig.last().endSec)
        if (out.size >= 2 && out.last().endSec > lastOrigEnd + 0.005) {
            val clampedLastStart = minOf(out.last().startSec, maxOf(out.first().startSec, lastOrigEnd - 0.015))
            out[out.lastIndex] = out.last().copy(startSec = clampedLastStart, endSec = maxOf(clampedLastStart + 0.015, lastOrigEnd))
        }
        return out
    }

    /** Instant (<5ms) offline phonetic transliteration fallback. */
    fun offlineTransliterate(text: String): String {
        val sb = StringBuilder(text.length * 2)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val code = ch.code
            when {
                code in 0xAC00..0xD7A3 -> sb.append(romanizeHangulSyllable(code))
                code in 0x0900..0x097F -> i += appendIndic(sb, text, i, DEVANAGARI_CONS, DEVANAGARI_VOWELS, DEVANAGARI_MATRAS, 0x094D, 0x0902, 0x0901, 0x0903)
                code in 0x0D00..0x0D7F -> i += appendIndic(sb, text, i, MALAYALAM_CONS, MALAYALAM_VOWELS, MALAYALAM_MATRAS, 0x0D4D, 0x0D02, 0x0D01, 0x0D03)
                code in 0x0B80..0x0BFF -> i += appendIndic(sb, text, i, TAMIL_CONS, TAMIL_VOWELS, TAMIL_MATRAS, 0x0BCD, 0x0B82, -1, 0x0B83)
                code in 0x0C00..0x0C7F -> i += appendIndic(sb, text, i, TELUGU_CONS, TELUGU_VOWELS, TELUGU_MATRAS, 0x0C4D, 0x0C02, 0x0C01, 0x0C03)
                code in 0x0C80..0x0CFF -> i += appendIndic(sb, text, i, KANNADA_CONS, KANNADA_VOWELS, KANNADA_MATRAS, 0x0CCD, 0x0C82, -1, 0x0C83)
                code in 0x0980..0x09FF -> i += appendIndic(sb, text, i, BENGALI_CONS, BENGALI_VOWELS, BENGALI_MATRAS, 0x09CD, 0x0982, 0x0981, 0x0983)
                code in 0x0A80..0x0AFF -> i += appendIndic(sb, text, i, GUJARATI_CONS, GUJARATI_VOWELS, GUJARATI_MATRAS, 0x0ACD, 0x0A82, 0x0A81, 0x0A83)
                code in 0x0A00..0x0A7F -> i += appendIndic(sb, text, i, GURMUKHI_CONS, GURMUKHI_VOWELS, GURMUKHI_MATRAS, 0x0A4D, 0x0A02, 0x0A01, 0x0A03)
                else -> sb.append(KANA_MAP[ch] ?: SIMPLE_MAP[ch] ?: ch.toString())
            }
            i++
        }
        return sb.toString()
    }

    private fun appendIndic(
        sb: StringBuilder,
        text: String,
        pos: Int,
        cons: Map<Char, String>,
        vowels: Map<Char, String>,
        matras: Map<Char, String>,
        virama: Int,
        anusvara: Int,
        candrabindu: Int,
        visarga: Int,
    ): Int {
        val ch = text[pos]
        val cRom = cons[ch]
        if (cRom != null) {
            sb.append(cRom)
            val next = text.getOrNull(pos + 1)
            if (next != null) {
                val nCode = next.code
                val mRom = matras[next]
                when {
                    nCode == virama -> return 1
                    mRom != null -> {
                        sb.append(mRom)
                        return 1
                    }
                    else -> sb.append('a')
                }
            } else {
                sb.append('a')
            }
            return 0
        }
        vowels[ch]?.let { sb.append(it); return 0 }
        matras[ch]?.let { sb.append(it); return 0 }
        when (ch.code) {
            virama -> Unit
            anusvara, candrabindu -> sb.append('m')
            visarga -> sb.append('h')
            else -> sb.append(ch)
        }
        return 0
    }

    private fun romanizeHangulSyllable(code: Int): String {
        val s = code - 0xAC00
        val l = s / 588
        val v = (s % 588) / 28
        val t = s % 28
        return HANGUL_L[l] + HANGUL_V[v] + HANGUL_T[t]
    }

    private val HANGUL_L = arrayOf("g","kk","n","d","tt","r","m","b","pp","s","ss","","j","jj","ch","k","t","p","h")
    private val HANGUL_V = arrayOf("a","ae","ya","yae","eo","e","yeo","ye","o","wa","wae","oe","yo","u","wo","we","wi","yu","eu","ui","i")
    private val HANGUL_T = arrayOf("","k","k","k","n","n","n","t","l","k","m","l","l","l","p","l","m","p","p","t","t","ng","t","t","k","t","p","h")

    private val KANA_MAP: Map<Char, String> = mapOf(
        'あ' to "a",'い' to "i",'う' to "u",'え' to "e",'お' to "o",
        'か' to "ka",'き' to "ki",'く' to "ku",'け' to "ke",'こ' to "ko",
        'さ' to "sa",'し' to "shi",'す' to "su",'せ' to "se",'そ' to "so",
        'た' to "ta",'ち' to "chi",'つ' to "tsu",'て' to "te",'と' to "to",
        'な' to "na",'に' to "ni",'ぬ' to "nu",'ね' to "ne",'の' to "no",
        'は' to "ha",'ひ' to "hi",'ふ' to "fu",'へ' to "he",'ほ' to "ho",
        'ま' to "ma",'み' to "mi",'む' to "mu",'め' to "me",'も' to "mo",
        'や' to "ya",'ゆ' to "yu",'よ' to "yo",
        'ら' to "ra",'り' to "ri",'る' to "ru",'れ' to "re",'ろ' to "ro",
        'わ' to "wa",'を' to "o",'ん' to "n",
        'が' to "ga",'ぎ' to "gi",'ぐ' to "gu",'げ' to "ge",'ご' to "go",
        'ざ' to "za",'じ' to "ji",'ず' to "zu",'ぜ' to "ze",'ぞ' to "zo",
        'だ' to "da",'ぢ' to "ji",'づ' to "zu",'で' to "de",'ど' to "do",
        'ば' to "ba",'び' to "bi",'ぶ' to "bu",'べ' to "be",'ぼ' to "bo",
        'ぱ' to "pa",'ぴ' to "pi",'ぷ' to "pu",'ぺ' to "pe",'ぽ' to "po",
        'っ' to "",'ゃ' to "ya",'ゅ' to "yu",'ょ' to "yo",'ぁ' to "a",'ぃ' to "i",'ぅ' to "u",'ぇ' to "e",'ぉ' to "o",
        'ア' to "a",'イ' to "i",'ウ' to "u",'エ' to "e",'オ' to "o",
        'カ' to "ka",'キ' to "ki",'ク' to "ku",'ケ' to "ke",'コ' to "ko",
        'サ' to "sa",'シ' to "shi",'ス' to "su",'セ' to "se",'ソ' to "so",
        'タ' to "ta",'チ' to "chi",'ツ' to "tsu",'テ' to "te",'ト' to "to",
        'ナ' to "na",'ニ' to "ni",'ヌ' to "nu",'ネ' to "ne",'ノ' to "no",
        'ハ' to "ha",'ヒ' to "hi",'フ' to "fu",'ヘ' to "he",'ホ' to "ho",
        'マ' to "ma",'ミ' to "mi",'ム' to "mu",'メ' to "me",'モ' to "mo",
        'ヤ' to "ya",'ユ' to "yu",'ヨ' to "yo",
        'ラ' to "ra",'リ' to "ri",'ル' to "ru",'レ' to "re",'ロ' to "ro",
        'ワ' to "wa",'ヲ' to "o",'ン' to "n",
        'ガ' to "ga",'ギ' to "gi",'グ' to "gu",'ゲ' to "ge",'ゴ' to "go",
        'ザ' to "za",'ジ' to "ji",'ズ' to "zu",'ゼ' to "ze",'ゾ' to "zo",
        'ダ' to "da",'ヂ' to "ji",'ヅ' to "zu",'デ' to "de",'ド' to "do",
        'バ' to "ba",'ビ' to "bi",'ブ' to "bu",'ベ' to "be",'ボ' to "bo",
        'パ' to "pa",'ピ' to "pi",'プ' to "pu",'ペ' to "pe",'ポ' to "po",
        'ッ' to "",'ャ' to "ya",'ュ' to "yu",'ョ' to "yo",'ー' to "",
    )

    private val DEVANAGARI_VOWELS = mapOf('अ' to "a",'आ' to "aa",'इ' to "i",'ई' to "ee",'उ' to "u",'ऊ' to "oo",'ऋ' to "ri",'ए' to "e",'ऐ' to "ai",'ओ' to "o",'औ' to "au")
    private val DEVANAGARI_MATRAS = mapOf('ा' to "aa",'ि' to "i",'ी' to "ee",'ु' to "u",'ू' to "oo",'ृ' to "ri",'े' to "e",'ै' to "ai",'ो' to "o",'ौ' to "au")
    private val DEVANAGARI_CONS = mapOf('क' to "k",'ख' to "kh",'ग' to "g",'घ' to "gh",'ङ' to "ng",'च' to "ch",'छ' to "chh",'ज' to "j",'झ' to "jh",'ञ' to "ny",'ट' to "t",'ठ' to "th",'ड' to "d",'ढ' to "dh",'ण' to "n",'त' to "t",'थ' to "th",'द' to "d",'ध' to "dh",'न' to "n",'प' to "p",'फ' to "ph",'ब' to "b",'भ' to "bh",'म' to "m",'य' to "y",'र' to "r",'ल' to "l",'व' to "v",'श' to "sh",'ष' to "sh",'स' to "s",'ह' to "h",'\u0958' to "q",'\u0959' to "kh",'\u095A' to "gh",'\u095B' to "z",'\u095C' to "r",'\u095D' to "rh",'\u095E' to "f",'ळ' to "l")

    private val MALAYALAM_VOWELS = mapOf('അ' to "a",'ആ' to "aa",'ഇ' to "i",'ഈ' to "ee",'ഉ' to "u",'ഊ' to "oo",'ഋ' to "ri",'എ' to "e",'ഏ' to "ee",'ഐ' to "ai",'ഒ' to "o",'ഓ' to "oo",'ഔ' to "au")
    private val MALAYALAM_MATRAS = mapOf('ാ' to "aa",'ി' to "i",'ീ' to "ee",'ു' to "u",'ൂ' to "oo",'ൃ' to "ri",'െ' to "e",'േ' to "ee",'ൈ' to "ai",'ൊ' to "o",'ോ' to "oo",'ൗ' to "au",'ൌ' to "au")
    private val MALAYALAM_CONS = mapOf('ക' to "k",'ഖ' to "kh",'ഗ' to "g",'ഘ' to "gh",'ങ' to "ng",'ച' to "ch",'ഛ' to "chh",'ജ' to "j",'ഝ' to "jh",'ഞ' to "nj",'ട' to "t",'ഠ' to "th",'ഡ' to "d",'ഢ' to "dh",'ണ' to "n",'ത' to "th",'ഥ' to "th",'ദ' to "d",'ധ' to "dh",'ന' to "n",'പ' to "p",'ഫ' to "ph",'ബ' to "b",'ഭ' to "bh",'മ' to "m",'യ' to "y",'ര' to "r",'റ' to "r",'ല' to "l",'ള' to "l",'ഴ' to "zh",'വ' to "v",'ശ' to "sh",'ഷ' to "sh",'സ' to "s",'ഹ' to "h",'ൻ' to "n",'ർ' to "r",'ൽ' to "l",'ൾ' to "l",'ൺ' to "n",'ൿ' to "k")

    private val TAMIL_VOWELS = mapOf('அ' to "a",'ஆ' to "aa",'இ' to "i",'ஈ' to "ee",'உ' to "u",'ஊ' to "oo",'எ' to "e",'ஏ' to "ee",'ஐ' to "ai",'ஒ' to "o",'ஓ' to "oo",'ஔ' to "au")
    private val TAMIL_MATRAS = mapOf('ா' to "aa",'ி' to "i",'ீ' to "ee",'ு' to "u",'ூ' to "oo",'ெ' to "e",'ே' to "ee",'ை' to "ai",'ொ' to "o",'ோ' to "oo",'ௌ' to "au")
    private val TAMIL_CONS = mapOf('க' to "k",'ங' to "ng",'ச' to "ch",'ஞ' to "ny",'ட' to "t",'ண' to "n",'த' to "th",'ந' to "n",'ன' to "n",'ப' to "p",'ம' to "m",'ய' to "y",'ர' to "r",'ற' to "r",'ல' to "l",'ள' to "l",'ழ' to "zh",'வ' to "v",'ஜ' to "j",'ஷ' to "sh",'ஸ' to "s",'ஹ' to "h")

    private val TELUGU_VOWELS = mapOf('అ' to "a",'ఆ' to "aa",'ఇ' to "i",'ఈ' to "ee",'ఉ' to "u",'ఊ' to "oo",'ఎ' to "e",'ఏ' to "ee",'ఐ' to "ai",'ఒ' to "o",'ఓ' to "oo",'ఔ' to "au")
    private val TELUGU_MATRAS = mapOf('ా' to "aa",'ి' to "i",'ీ' to "ee",'ు' to "u",'ూ' to "oo",'ె' to "e",'ే' to "ee",'ై' to "ai",'ొ' to "o",'ో' to "oo",'ౌ' to "au")
    private val TELUGU_CONS = mapOf('క' to "k",'ఖ' to "kh",'గ' to "g",'ఘ' to "gh",'చ' to "ch",'జ' to "j",'ట' to "t",'డ' to "d",'ణ' to "n",'త' to "th",'ద' to "d",'న' to "n",'ప' to "p",'బ' to "b",'భ' to "bh",'మ' to "m",'య' to "y",'ర' to "r",'ల' to "l",'ళ' to "l",'వ' to "v",'శ' to "sh",'ష' to "sh",'స' to "s",'హ' to "h")

    private val KANNADA_VOWELS = mapOf('ಅ' to "a",'ಆ' to "aa",'ಇ' to "i",'ಈ' to "ee",'ಉ' to "u",'ಊ' to "oo",'ಎ' to "e",'ಏ' to "ee",'ಐ' to "ai",'ಒ' to "o",'ಓ' to "oo",'ಔ' to "au")
    private val KANNADA_MATRAS = mapOf('ಾ' to "aa",'ಿ' to "i",'ೀ' to "ee",'ು' to "u",'ೂ' to "oo",'ೆ' to "e",'ೇ' to "ee",'ೈ' to "ai",'ೊ' to "o",'ೋ' to "oo",'ೌ' to "au")
    private val KANNADA_CONS = mapOf('ಕ' to "k",'ಖ' to "kh",'ಗ' to "g",'ಘ' to "gh",'ಚ' to "ch",'ಜ' to "j",'ಟ' to "t",'ಡ' to "d",'ಣ' to "n",'ತ' to "th",'ದ' to "d",'ನ' to "n",'ಪ' to "p",'ಬ' to "b",'ಭ' to "bh",'ಮ' to "m",'ಯ' to "y",'ರ' to "r",'ಲ' to "l",'ಳ' to "l",'ವ' to "v",'ಶ' to "sh",'ಷ' to "sh",'ಸ' to "s",'ಹ' to "h")

    private val BENGALI_VOWELS = mapOf('অ' to "o",'আ' to "aa",'ই' to "i",'ঈ' to "ee",'উ' to "u",'ঊ' to "oo",'এ' to "e",'ঐ' to "oi",'ও' to "o",'ঔ' to "ou")
    private val BENGALI_MATRAS = mapOf('া' to "aa",'ি' to "i",'ী' to "ee",'ু' to "u",'ূ' to "oo",'ে' to "e",'ৈ' to "oi",'ো' to "o",'ৌ' to "ou")
    private val BENGALI_CONS = mapOf('ক' to "k",'খ' to "kh",'গ' to "g",'ঘ' to "gh",'চ' to "ch",'ছ' to "chh",'জ' to "j",'ঝ' to "jh",'ট' to "t",'ঠ' to "th",'ড' to "d",'ঢ' to "dh",'ণ' to "n",'ত' to "t",'থ' to "th",'দ' to "d",'ধ' to "dh",'ন' to "n",'প' to "p",'ফ' to "ph",'ব' to "b",'ভ' to "bh",'ম' to "m",'য' to "y",'র' to "r",'ল' to "l",'শ' to "sh",'ষ' to "sh",'স' to "s",'হ' to "h")

    private val GUJARATI_VOWELS = mapOf('અ' to "a",'આ' to "aa",'ઇ' to "i",'ઈ' to "ee",'ઉ' to "u",'ઊ' to "oo",'એ' to "e",'ઐ' to "ai",'ઓ' to "o",'ઔ' to "au")
    private val GUJARATI_MATRAS = mapOf('ા' to "aa",'િ' to "i",'ી' to "ee",'ુ' to "u",'ૂ' to "oo",'ે' to "e",'ૈ' to "ai",'ો' to "o",'ૌ' to "au")
    private val GUJARATI_CONS = mapOf('ક' to "k",'ખ' to "kh",'ગ' to "g",'ઘ' to "gh",'ચ' to "ch",'જ' to "j",'ટ' to "t",'ડ' to "d",'ણ' to "n",'ત' to "t",'થ' to "th",'દ' to "d",'ધ' to "dh",'ન' to "n",'પ' to "p",'ફ' to "ph",'બ' to "b",'ભ' to "bh",'મ' to "m",'ય' to "y",'ર' to "r",'લ' to "l",'વ' to "v",'શ' to "sh",'ષ' to "sh",'સ' to "s",'હ' to "h")

    private val GURMUKHI_VOWELS = mapOf('ਅ' to "a",'ਆ' to "aa",'ਇ' to "i",'ਈ' to "ee",'ਉ' to "u",'ਊ' to "oo",'ਏ' to "e",'ਐ' to "ai",'ਓ' to "o",'ਔ' to "au")
    private val GURMUKHI_MATRAS = mapOf('ਾ' to "aa",'ਿ' to "i",'ੀ' to "ee",'ੁ' to "u",'ੂ' to "oo",'ੇ' to "e",'ੈ' to "ai",'ੋ' to "o",'ੌ' to "au")
    private val GURMUKHI_CONS = mapOf('ਕ' to "k",'ਖ' to "kh",'ਗ' to "g",'ਘ' to "gh",'ਚ' to "ch",'ਜ' to "j",'ਟ' to "t",'ਡ' to "d",'ਣ' to "n",'ਤ' to "t",'ਥ' to "th",'ਦ' to "d",'ਧ' to "dh",'ਨ' to "n",'ਪ' to "p",'ਫ' to "ph",'ਬ' to "b",'ਭ' to "bh",'ਮ' to "m",'ਯ' to "y",'ਰ' to "r",'ਲ' to "l",'ਵ' to "v",'\u0A36' to "sh",'ਸ' to "s",'ਹ' to "h")

    private val SIMPLE_MAP: Map<Char, String> = mapOf(
        'а' to "a",'б' to "b",'в' to "v",'г' to "g",'д' to "d",'е' to "e",'ё' to "yo",'ж' to "zh",'з' to "z",'и' to "i",'й' to "y",'к' to "k",'л' to "l",'м' to "m",'н' to "n",'о' to "o",'п' to "p",'р' to "r",'с' to "s",'т' to "t",'у' to "u",'ф' to "f",'х' to "kh",'ц' to "ts",'ч' to "ch",'ш' to "sh",'щ' to "shch",'ъ' to "",'ы' to "y",'ь' to "",'э' to "e",'ю' to "yu",'я' to "ya",
        'А' to "A",'Б' to "B",'В' to "V",'Г' to "G",'Д' to "D",'Е' to "E",'Ё' to "Yo",'Ж' to "Zh",'З' to "Z",'И' to "I",'Й' to "Y",'К' to "K",'Л' to "L",'М' to "M",'Н' to "N",'О' to "O",'П' to "P",'Р' to "R",'С' to "S",'Т' to "T",'У' to "U",'Ф' to "F",'Х' to "Kh",'Ц' to "Ts",'Ч' to "Ch",'Ш' to "Sh",'Щ' to "Shch",'Ъ' to "",'Ы' to "Y",'Ь' to "",'Э' to "E",'Ю' to "Yu",'Я' to "Ya",
        'і' to "i",'ї' to "yi",'є' to "ye",'ґ' to "g",'І' to "I",'Ї' to "Yi",'Є' to "Ye",'Ґ' to "G",
        'α' to "a",'β' to "v",'γ' to "g",'δ' to "d",'ε' to "e",'ζ' to "z",'η' to "i",'θ' to "th",'ι' to "i",'κ' to "k",'λ' to "l",'μ' to "m",'ν' to "n",'ξ' to "x",'ο' to "o",'π' to "p",'ρ' to "r",'σ' to "s",'ς' to "s",'τ' to "t",'υ' to "y",'φ' to "f",'χ' to "ch",'ψ' to "ps",'ω' to "o",
        'Α' to "A",'Β' to "V",'Γ' to "G",'Δ' to "D",'Ε' to "E",'Ζ' to "Z",'Η' to "I",'Θ' to "Th",'Ι' to "I",'Κ' to "K",'Λ' to "L",'Μ' to "M",'Ν' to "N",'Ξ' to "X",'Ο' to "O",'Π' to "P",'Ρ' to "R",'Σ' to "S",'Τ' to "T",'Υ' to "Y",'Φ' to "F",'Χ' to "Ch",'Ψ' to "Ps",'Ω' to "O",
        'ا' to "a",'أ' to "a",'إ' to "i",'آ' to "aa",'ب' to "b",'ت' to "t",'ث' to "th",'ج' to "j",'ح' to "h",'خ' to "kh",'د' to "d",'ذ' to "dh",'ر' to "r",'ز' to "z",'س' to "s",'ش' to "sh",'ص' to "s",'ض' to "d",'ط' to "t",'ظ' to "z",'ع' to "a",'غ' to "gh",'ف' to "f",'ق' to "q",'ك' to "k",'ل' to "l",'م' to "m",'ن' to "n",'ه' to "h",'و' to "w",'ي' to "y",'ى' to "a",'ة' to "a",'ء' to "",
    )
}
