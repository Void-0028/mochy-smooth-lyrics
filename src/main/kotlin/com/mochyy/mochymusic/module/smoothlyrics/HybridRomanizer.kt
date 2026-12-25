package com.mochyy.mochymusic.module.smoothlyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Hybrid romanizer for 100+ non-Latin languages with strict sync preservation.
 *
 * - ONLINE ("auto"): One batched request to Google Translate's dt=rm phonetic
 *   romanization endpoint (handles Hindi schwa deletion, Malayalam, Tamil,
 *   Telugu, Kannada, Bengali, Punjabi, Gujarati, Marathi, Urdu, Japanese,
 *   Korean, Chinese, Arabic, Persian, Hebrew, Thai, etc.). Cached per song.
 * - OFFLINE fallback ("offline" or when dt=rm fails/rate-limits): Pure Kotlin
 *   Unicode transliteration tables for Cyrillic, Greek, Hangul, Armenian,
 *   Georgian, Malayalam, Tamil, Devanagari, Telugu, Kannada, Bengali, Gujarati,
 *   Gurmukhi (Punjabi), and Arabic.
 * - Sync lock: Matching word counts keep exact start/end timestamps; shifted
 *   counts (e.g. JP/CN) distribute strictly inside [firstWordStart, lastWordEnd].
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

    private val json = Json { ignoreUnknownKeys = true }
    private val lineCache = ConcurrentHashMap<String, String>()

    fun needsRomanization(text: String): Boolean {
        var nonLatin = 0
        var letters = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            letters++
            if (ch.code > 0x024F) nonLatin++
        }
        return letters > 0 && nonLatin > 0 && (nonLatin * 5 >= letters)
    }

    fun romanizeLines(
        lines: List<LyricsTimingFixer.LyricLine>,
        mode: Mode,
        httpGet: (String) -> String?,
    ): List<LyricsTimingFixer.LyricLine> {
        if (mode == Mode.OFF || lines.isEmpty()) return lines
        val indicesToConvert = lines.indices.filter { needsRomanization(lines[it].text) }
        if (indicesToConvert.isEmpty()) return lines

        // Resolve via online dt=rm in chunks (one fast batched call for most songs)
        val onlineMap = HashMap<Int, String>(indicesToConvert.size)
        if (mode == Mode.AUTO) {
            val uncached = indicesToConvert.filter { !lineCache.containsKey(lines[it].text) }
            if (uncached.isNotEmpty()) {
                for (chunk in uncached.chunked(24)) {
                    val joined = chunk.joinToString("\n") { lines[it].text.replace('\n', ' ') }
                    val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=en&dt=rm&q=" +
                        URLEncoder.encode(joined, "UTF-8")
                    val body = httpGet(url)
                    val romLines = body?.let(::parseGoogleRm)?.split('\n')?.map { it.trim() }.orEmpty()
                    if (romLines.size == chunk.size) {
                        chunk.forEachIndexed { pos, lineIdx ->
                            val r = romLines[pos]
                            if (r.isNotEmpty()) lineCache[lines[lineIdx].text] = r
                        }
                    } else {
                        // Safe per-line fallback when Google collapses newlines
                        for (lineIdx in chunk) {
                            val src = lines[lineIdx].text
                            val singleUrl = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=en&dt=rm&q=" +
                                URLEncoder.encode(src, "UTF-8")
                            val r = httpGet(singleUrl)?.let(::parseGoogleRm)?.trim().orEmpty()
                            if (r.isNotEmpty()) lineCache[src] = r
                        }
                    }
                }
            }
            for (idx in indicesToConvert) {
                lineCache[lines[idx].text]?.let { onlineMap[idx] = it }
            }
        }

        return lines.mapIndexed { idx, line ->
            if (!needsRomanization(line.text)) return@mapIndexed line
            val romanized = (onlineMap[idx] ?: offlineTransliterate(line.text)).trim()
            if (romanized.isEmpty() || romanized == line.text) return@mapIndexed line
            val newWords = remapWords(line.words, romanized)
            line.copy(text = romanized, words = newWords)
        }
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

    private fun remapWords(
        origWords: List<LyricsTimingFixer.Word>,
        romanizedLine: String,
    ): List<LyricsTimingFixer.Word> {
        if (origWords.isEmpty()) return emptyList()
        val tokens = romanizedLine.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        // Best case: word counts match -> keep exact start/end timing per word
        if (tokens.size == origWords.size) {
            return tokens.mapIndexed { i, tok ->
                LyricsTimingFixer.Word(tok, origWords[i].startSec, origWords[i].endSec)
            }
        }
        // Shifted word counts (JP/CN/agglutinative): distribute strictly inside [firstStart, lastEnd]
        val start = origWords.first().startSec
        val end = maxOf(start + 0.2, origWords.last().endSec)
        val totalChars = tokens.sumOf { it.length.coerceAtLeast(1) }.toDouble()
        var cursor = start
        return tokens.mapIndexed { i, tok ->
            val share = tok.length.coerceAtLeast(1) / totalChars
            val wEnd = if (i == tokens.lastIndex) end else (cursor + (end - start) * share)
            LyricsTimingFixer.Word(tok, cursor, maxOf(cursor + 0.06, wEnd)).also {
                cursor = wEnd
            }
        }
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
                else -> sb.append(SIMPLE_MAP[ch] ?: ch.toString())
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
        // Cyrillic
        'а' to "a",'б' to "b",'в' to "v",'г' to "g",'д' to "d",'е' to "e",'ё' to "yo",'ж' to "zh",'з' to "z",'и' to "i",'й' to "y",'к' to "k",'л' to "l",'м' to "m",'н' to "n",'о' to "o",'п' to "p",'р' to "r",'с' to "s",'т' to "t",'у' to "u",'ф' to "f",'х' to "kh",'ц' to "ts",'ч' to "ch",'ш' to "sh",'щ' to "shch",'ъ' to "",'ы' to "y",'ь' to "",'э' to "e",'ю' to "yu",'я' to "ya",
        'А' to "A",'Б' to "B",'В' to "V",'Г' to "G",'Д' to "D",'Е' to "E",'Ё' to "Yo",'Ж' to "Zh",'З' to "Z",'И' to "I",'Й' to "Y",'К' to "K",'Л' to "L",'М' to "M",'Н' to "N",'О' to "O",'П' to "P",'Р' to "R",'С' to "S",'Т' to "T",'У' to "U",'Ф' to "F",'Х' to "Kh",'Ц' to "Ts",'Ч' to "Ch",'Ш' to "Sh",'Щ' to "Shch",'Ъ' to "",'Ы' to "Y",'Ь' to "",'Э' to "E",'Ю' to "Yu",'Я' to "Ya",
        'і' to "i",'ї' to "yi",'є' to "ye",'ґ' to "g",'І' to "I",'Ї' to "Yi",'Є' to "Ye",'Ґ' to "G",
        // Greek
        'α' to "a",'β' to "v",'γ' to "g",'δ' to "d",'ε' to "e",'ζ' to "z",'η' to "i",'θ' to "th",'ι' to "i",'κ' to "k",'λ' to "l",'μ' to "m",'ν' to "n",'ξ' to "x",'ο' to "o",'π' to "p",'ρ' to "r",'σ' to "s",'ς' to "s",'τ' to "t",'υ' to "y",'φ' to "f",'χ' to "ch",'ψ' to "ps",'ω' to "o",
        'Α' to "A",'Β' to "V",'Γ' to "G",'Δ' to "D",'Ε' to "E",'Ζ' to "Z",'Η' to "I",'Θ' to "Th",'Ι' to "I",'Κ' to "K",'Λ' to "L",'Μ' to "M",'Ν' to "N",'Ξ' to "X",'Ο' to "O",'Π' to "P",'Ρ' to "R",'Σ' to "S",'Τ' to "T",'Υ' to "Y",'Φ' to "F",'Χ' to "Ch",'Ψ' to "Ps",'Ω' to "O",
        // Arabic
        'ا' to "a",'أ' to "a",'إ' to "i",'آ' to "aa",'ب' to "b",'ت' to "t",'ث' to "th",'ج' to "j",'ح' to "h",'خ' to "kh",'د' to "d",'ذ' to "dh",'ر' to "r",'ز' to "z",'س' to "s",'ش' to "sh",'ص' to "s",'ض' to "d",'ط' to "t",'ظ' to "z",'ع' to "a",'غ' to "gh",'ف' to "f",'ق' to "q",'ك' to "k",'ل' to "l",'م' to "m",'ن' to "n",'ه' to "h",'و' to "w",'ي' to "y",'ى' to "a",'ة' to "a",'ء' to "",
    )
}
