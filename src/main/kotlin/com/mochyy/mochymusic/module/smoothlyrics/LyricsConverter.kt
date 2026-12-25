package com.mochyy.mochymusic.module.smoothlyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Parses TTML XML, LyricsPlus/YouLyPlus v2 JSON, NetEase YRC, KuGou KRC,
 * and enhanced LRC into [LyricsTimingFixer.LyricLine] objects.
 *
 * v3.5.1 fixes:
 * - Unspaced-script-aware [WordAssembler] shared by ALL 5 parsers: preserves real
 *   per-syllable timings for Japanese/Chinese/Thai (matching Mochy's UnspacedScripts)
 *   instead of collapsing entire CJK lines into 1 giant word!
 * - Fixed TTML nested outer-<span> coordinate mismatch (tracks spaceBefore from each
 *   parent's own container string instead of slicing the wrong outer string).
 * - Expanded credit filtering across NetEase YRC and KuGou KRC (filters Chinese
 *   production/instrument credits and "Written by：" headers without touching real lyrics).
 * - Keeps pendingEnd reset, lookahead regexes, numeric HTML entities, and Inflater.end().
 */
object LyricsConverter {
    private val json = Json { ignoreUnknownKeys = true }

    private val P_TAG_REGEX = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val SPAN_TAG_REGEX = Regex("""<(/?)span\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val ATTR_REGEX = Regex("""([\w:-]+)\s*=\s*"([^"]*)"""")
    private val ANY_TAG_REGEX = Regex("""<[^>]+>""")
    private val NUMERIC_HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")
    private val NUMERIC_DEC_ENTITY_REGEX = Regex("""&#(\d+);""")

    private val ENH_LINE_REGEX = Regex("""^\[(\d{1,2}):(\d{2}(?:\.\d{1,3})?)\](.*)$""")
    private val ENH_WORD_REGEX = Regex("""<(\d{1,2}):(\d{2}(?:\.\d{1,3})?)>(.*?)(?=<\d{1,2}:\d{2}(?:\.\d{1,3})?>|$)""")
    private val YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)\](.*)$""")
    private val YRC_WORD_REGEX = Regex("""\((\d+),(\d+),\d+\)(.*?)(?=\(\d+,\d+,\d+\)|$)""")
    private val KRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)\](.*)$""")
    private val KRC_WORD_REGEX = Regex("""<(\d+),(\d+),\d+>(.*?)(?=<\d+,\d+,\d+>|$)""")
    private val QRC_CONTENT_REGEX = Regex("""LyricContent="([^"]*)"""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val QRC_WORD_REGEX = Regex("""([\s\S]*?)\((\d+),(\d+)\)""")
    private val CREDIT_LINE_REGEX = Regex(
        """^(?:(?:Written|Lyrics|Composed|Arranged|Produced|Mixed|Mastered|Recorded|Vocal|Vocals|Music|Words|Original|Translated)\s+by\s*[:：]|(?:作?词|作?曲|编曲|制作人?|附加制作|混音师?|母带|录音(?:师)?|监制|统筹|发行|出品|企划|人声|和声|[\u4E00-\u9FFF]{0,6}(?:吉他|管风琴|提琴|工程师|助理)|贝斯|鼓|长笛|单簧管|打击乐|钢琴|键盘|OP|SP)\s*[:：])""",
        RegexOption.IGNORE_CASE,
    )

    private val KRC_KEY = byteArrayOf(
        0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69,
    )

    private data class SpanNode(
        val attrs: Map<String, String>,
        val body: String,
        val startOffset: Int,
        val endOffset: Int,
    )

    private data class FlatSpan(
        val attrs: Map<String, String>,
        val body: String,
        val spaceBefore: Boolean,
    )

    /**
     * Assembles syllable/character pieces into words while keeping:
     * - Spaced scripts (Latin, Indic, Hangul, Cyrillic, Arabic, etc.) merged inside each word
     *   and split on whitespace.
     * - Unspaced scripts (Han, Hiragana, Katakana, Thai — matching Mochy's LyricsUtils.UnspacedScripts)
     *   kept as separate timed pieces WITHOUT inserting bogus spaces between them!
     */
    private class WordAssembler {
        val words = mutableListOf<LyricsTimingFixer.Word>()
        val lineText = StringBuilder()
        private var buf = StringBuilder()
        private var wStart: Double? = null
        private var wEnd = 0.0
        private var bufJoinWithSpace = false
        private var pendingSpace = false

        fun add(rawPiece: String, startSec: Double, endSec: Double, spaceBefore: Boolean = false) {
            if (rawPiece.isEmpty()) return
            val startsWithSpace = rawPiece.first().isWhitespace()
            val endsWithSpace = rawPiece.last().isWhitespace()
            if (spaceBefore || startsWithSpace) {
                flush(nextHasSpace = true)
            }
            val piece = rawPiece.trim()
            if (piece.isEmpty()) {
                pendingSpace = true
                return
            }
            if (buf.isNotEmpty() && piece.first() !in "。、！？…」』）,.:;!?)" && (isUnspacedChar(buf.last()) || isUnspacedChar(piece.first()))) {
                flush(nextHasSpace = false)
            }
            if (wStart == null) {
                wStart = startSec
                bufJoinWithSpace = pendingSpace
                pendingSpace = false
            }
            buf.append(piece)
            val safeEnd = maxOf(startSec, endSec)
            wEnd = if (wEnd == 0.0) safeEnd else maxOf(wEnd, safeEnd)
            if (endsWithSpace) {
                flush(nextHasSpace = true)
            }
        }

        fun finish(): Pair<String, List<LyricsTimingFixer.Word>> {
            flush(nextHasSpace = false)
            return LyricsTimingFixer.normalizeSpaces(lineText.toString()) to words
        }

        private fun flush(nextHasSpace: Boolean) {
            val t = LyricsTimingFixer.normalizeSpaces(buf.toString())
            val s = wStart
            if (t.isNotEmpty() && s != null) {
                if (lineText.isNotEmpty() && bufJoinWithSpace) {
                    lineText.append(' ')
                }
                lineText.append(t)
                words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.02, wEnd)))
            }
            buf = StringBuilder()
            wStart = null
            wEnd = 0.0
            bufJoinWithSpace = false
            if (nextHasSpace) pendingSpace = true
        }
    }

    fun isUnspacedChar(ch: Char): Boolean {
        val sc = Character.UnicodeScript.of(ch.code)
        return sc == Character.UnicodeScript.HAN ||
            sc == Character.UnicodeScript.HIRAGANA ||
            sc == Character.UnicodeScript.KATAKANA ||
            sc == Character.UnicodeScript.THAI
    }

    fun hasUnspacedScript(text: String): Boolean = text.any(::isUnspacedChar)

    fun parseTtml(ttml: String): List<LyricsTimingFixer.LyricLine> {
        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (pm in P_TAG_REGEX.findAll(ttml)) {
            val attrs = parseAttrs(pm.groupValues[1])
            val body = pm.groupValues[2]
            val pBegin = attrs["begin"]?.let(::parseTimeSec) ?: continue
            val pEnd = attrs["end"]?.let(::parseTimeSec)
            val agent = attrs["ttm:agent"]?.takeIf { it.isNotBlank() }
            val isBg = attrs["ttm:role"]?.equals("x-bg", ignoreCase = true) == true

            val leadFlat = mutableListOf<FlatSpan>()
            val bgSpans = mutableListOf<SpanNode>()
            val topSpans = extractTopLevelSpans(body)
            if (topSpans.isEmpty()) {
                val text = LyricsTimingFixer.normalizeSpaces(decodeEntities(ANY_TAG_REGEX.replace(body, "")))
                if (text.isNotEmpty()) {
                    out.add(LyricsTimingFixer.LyricLine(pBegin, text, emptyList(), agent, isBg))
                }
                continue
            }

            collectSpans(body, topSpans, inheritedSpace = false, leadFlat, bgSpans)
            buildLineFromFlatSpans(leadFlat, pBegin, pEnd, agent, isBg)?.let(out::add)

            for (bg in bgSpans) {
                val bgBegin = bg.attrs["begin"]?.let(::parseTimeSec) ?: pBegin
                val bgEnd = bg.attrs["end"]?.let(::parseTimeSec) ?: pEnd
                val bgInnerTop = extractTopLevelSpans(bg.body)
                if (bgInnerTop.isNotEmpty()) {
                    val innerFlat = mutableListOf<FlatSpan>()
                    val nestedBg = mutableListOf<SpanNode>()
                    collectSpans(bg.body, bgInnerTop, inheritedSpace = false, innerFlat, nestedBg)
                    buildLineFromFlatSpans(innerFlat, bgBegin, bgEnd, agent, isBg = true)?.let(out::add)
                } else {
                    val bgText = LyricsTimingFixer.normalizeSpaces(decodeEntities(ANY_TAG_REGEX.replace(bg.body, "")))
                    if (bgText.isNotEmpty()) {
                        out.add(LyricsTimingFixer.LyricLine(bgBegin, bgText, emptyList(), agent, isBackground = true))
                    }
                }
            }
        }
        return out
    }

    /**
     * Flattens nested <span> containers while computing each span's true spaceBefore flag
     * against its OWN parent container string (fixing the nested-span offset mismatch bug).
     */
    private fun collectSpans(
        container: String,
        nodes: List<SpanNode>,
        inheritedSpace: Boolean,
        leadOut: MutableList<FlatSpan>,
        bgOut: MutableList<SpanNode>,
    ) {
        var lastEndIdx = -1
        for ((idx, sp) in nodes.withIndex()) {
            val role = sp.attrs["ttm:role"]?.lowercase()
            val gapSpace = if (idx == 0) {
                inheritedSpace
            } else if (lastEndIdx >= 0 && lastEndIdx < sp.startOffset) {
                container.substring(lastEndIdx, sp.startOffset).any { it.isWhitespace() || it == '\u00A0' }
            } else {
                false
            }
            when {
                role == "x-translation" || role == "x-roman" -> Unit
                role == "x-bg" -> bgOut.add(sp)
                sp.body.contains("<span", ignoreCase = true) -> {
                    val children = extractTopLevelSpans(sp.body)
                    if (children.isNotEmpty()) {
                        collectSpans(sp.body, children, gapSpace, leadOut, bgOut)
                    } else {
                        leadOut.add(FlatSpan(sp.attrs, sp.body, gapSpace))
                    }
                }
                else -> leadOut.add(FlatSpan(sp.attrs, sp.body, gapSpace))
            }
            lastEndIdx = sp.endOffset
        }
    }

    /** Walks balanced <span>...</span> pairs at depth 1 inside [container]. */
    private fun extractTopLevelSpans(container: String): List<SpanNode> {
        val result = mutableListOf<SpanNode>()
        var depth = 0
        var openStart = -1
        var openBodyStart = -1
        var openAttrs = emptyMap<String, String>()

        for (m in SPAN_TAG_REGEX.findAll(container)) {
            val isClose = m.groupValues[1] == "/"
            val isSelfClose = !isClose && m.value.endsWith("/>")
            if (isSelfClose) continue
            if (!isClose) {
                if (depth == 0) {
                    openStart = m.range.first
                    openBodyStart = m.range.last + 1
                    openAttrs = parseAttrs(m.groupValues[2])
                }
                depth++
            } else if (depth > 0) {
                depth--
                if (depth == 0 && openStart >= 0) {
                    result.add(SpanNode(openAttrs, container.substring(openBodyStart, m.range.first), openStart, m.range.last + 1))
                    openStart = -1
                }
            }
        }
        return result
    }

    private fun buildLineFromFlatSpans(
        spans: List<FlatSpan>,
        pBegin: Double,
        pEnd: Double?,
        agent: String?,
        isBg: Boolean,
    ): LyricsTimingFixer.LyricLine? {
        if (spans.isEmpty()) return null
        val assembler = WordAssembler()
        for (sp in spans) {
            val wBegin = sp.attrs["begin"]?.let(::parseTimeSec) ?: continue
            val wEnd = sp.attrs["end"]?.let(::parseTimeSec) ?: pEnd ?: (wBegin + 0.4)
            val rawPiece = normalizeRawPiece(decodeEntities(ANY_TAG_REGEX.replace(sp.body, "")))
            if (rawPiece.isEmpty()) continue
            assembler.add(rawPiece, wBegin, wEnd, spaceBefore = sp.spaceBefore)
        }
        val (fullText, words) = assembler.finish()
        if (fullText.isEmpty()) return null
        val lineStart = words.firstOrNull()?.startSec?.let { minOf(pBegin, it) } ?: pBegin
        return LyricsTimingFixer.LyricLine(lineStart, fullText, words, agent, isBg)
    }

    fun parseLyricsPlusJson(body: String): Pair<String?, List<LyricsTimingFixer.LyricLine>> {
        val root = json.parseToJsonElement(body).jsonObject
        val sourceUrl = root["metadata"]?.jsonObject?.get("sourceUrl")?.jsonPrimitive?.content
        val arr = root["lyrics"]?.jsonArray ?: return sourceUrl to emptyList()
        val lines = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (el in arr) {
            val obj = el.jsonObject
            val lineStartMs = obj["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: continue
            val agent = obj["agent"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" }
            val isBg = obj["isBackground"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
            val syllabus = obj["syllabus"]?.jsonArray
            if (syllabus.isNullOrEmpty()) {
                val text = LyricsTimingFixer.normalizeSpaces(obj["text"]?.jsonPrimitive?.content.orEmpty())
                if (text.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(text)) {
                    lines.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, text, emptyList(), agent, isBg))
                }
                continue
            }

            val assembler = WordAssembler()
            for (sEl in syllabus) {
                val so = sEl.jsonObject
                val st = (so["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: lineStartMs) / 1000.0
                val sd = (so["duration"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 300.0) / 1000.0
                val rawText = normalizeRawPiece(so["text"]?.jsonPrimitive?.content.orEmpty())
                if (rawText.isEmpty()) continue
                assembler.add(rawText, st, st + maxOf(0.0, sd))
            }
            val (assembledText, words) = assembler.finish()
            val fallbackText = LyricsTimingFixer.normalizeSpaces(obj["text"]?.jsonPrimitive?.content.orEmpty())
            val text = assembledText.ifEmpty { fallbackText }
            if (text.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(text)) {
                lines.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, text, words, agent, isBg))
            }
        }
        return sourceUrl to lines
    }

    fun parseNetEaseYrc(yrc: String): List<LyricsTimingFixer.LyricLine> {
        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (raw in yrc.lines()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("{")) continue
            val lm = YRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStartSec = (lm.groupValues[1].toDoubleOrNull() ?: continue) / 1000.0
            val body = lm.groupValues[3]
            val matches = YRC_WORD_REGEX.findAll(body).toList()
            if (matches.isEmpty()) {
                val plain = LyricsTimingFixer.normalizeSpaces(body)
                if (plain.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(plain)) {
                    out.add(LyricsTimingFixer.LyricLine(lineStartSec, plain))
                }
                continue
            }

            val assembler = WordAssembler()
            for (wm in matches) {
                val st = (wm.groupValues[1].toDoubleOrNull() ?: (lineStartSec * 1000.0)) / 1000.0
                val sd = (wm.groupValues[2].toDoubleOrNull() ?: 250.0) / 1000.0
                val rawText = normalizeRawPiece(wm.groupValues[3])
                if (rawText.isEmpty()) continue
                assembler.add(rawText, st, st + maxOf(0.0, sd))
            }
            val (text, words) = assembler.finish()
            if (text.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(text)) {
                out.add(LyricsTimingFixer.LyricLine(lineStartSec, text, words))
            }
        }
        return out
    }

    fun decodeKuGouKrc(raw: ByteArray): List<LyricsTimingFixer.LyricLine> {
        if (raw.size <= 4) return emptyList()
        val xored = ByteArray(raw.size - 4) { i ->
            (raw[i + 4].toInt() xor KRC_KEY[i % KRC_KEY.size].toInt()).toByte()
        }
        val inflater = Inflater()
        val text = try {
            inflater.setInput(xored)
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) break
                baos.write(buf, 0, n)
            }
            baos.toString("UTF-8")
        } finally {
            inflater.end()
        }

        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (rawLine in text.lines()) {
            val trimmed = rawLine.trim()
            val lm = KRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStartMs = lm.groupValues[1].toDoubleOrNull() ?: continue
            val body = lm.groupValues[3]
            val matches = KRC_WORD_REGEX.findAll(body).toList()
            if (matches.isEmpty()) {
                val plain = LyricsTimingFixer.normalizeSpaces(body)
                if (plain.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(plain)) {
                    out.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, plain))
                }
                continue
            }

            val assembler = WordAssembler()
            for (wm in matches) {
                val st = (lineStartMs + (wm.groupValues[1].toDoubleOrNull() ?: 0.0)) / 1000.0
                val sd = (wm.groupValues[2].toDoubleOrNull() ?: 250.0) / 1000.0
                val rawText = normalizeRawPiece(wm.groupValues[3])
                if (rawText.isEmpty()) continue
                assembler.add(rawText, st, st + maxOf(0.0, sd))
            }
            val (lineStr, words) = assembler.finish()
            if (lineStr.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(lineStr)) {
                out.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, lineStr, words))
            }
        }
        return out
    }

    /**
     * Parses QQ Music QRC XML (`<Lyric_1 LyricContent="..."/>`) into word-synced lines.
     * Format puts text BEFORE `(startMs,durationMs)`, opposite of NetEase YRC.
     */
    fun parseQqQrc(xml: String): List<LyricsTimingFixer.LyricLine> {
        val rawContent = QRC_CONTENT_REGEX.find(xml)?.groupValues?.get(1) ?: xml
        val content = decodeEntities(rawContent)
        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (rawLine in content.lines()) {
            val trimmed = rawLine.trim()
            val lm = KRC_LINE_REGEX.matchEntire(trimmed) ?: continue
            val lineStartMs = lm.groupValues[1].toDoubleOrNull() ?: continue
            val body = lm.groupValues[3]
            val matches = QRC_WORD_REGEX.findAll(body).toList()
            if (matches.isEmpty()) {
                val plain = LyricsTimingFixer.normalizeSpaces(body)
                if (plain.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(plain)) {
                    out.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, plain))
                }
                continue
            }

            val assembler = WordAssembler()
            for (wm in matches) {
                val rawText = normalizeRawPiece(wm.groupValues[1])
                if (rawText.isEmpty()) continue
                val st = (wm.groupValues[2].toDoubleOrNull() ?: lineStartMs) / 1000.0
                val sd = (wm.groupValues[3].toDoubleOrNull() ?: 250.0) / 1000.0
                assembler.add(rawText, st, st + maxOf(0.0, sd))
            }
            val (lineStr, words) = assembler.finish()
            if (lineStr.isNotEmpty() && !CREDIT_LINE_REGEX.containsMatchIn(lineStr)) {
                out.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, lineStr, words))
            }
        }
        return out
    }

    fun parseEnhancedLrc(lrc: String): List<LyricsTimingFixer.LyricLine> {
        val rawLines = lrc.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (i in rawLines.indices) {
            val m = ENH_LINE_REGEX.matchEntire(rawLines[i]) ?: continue
            val lineStart = m.groupValues[1].toDouble() * 60.0 + m.groupValues[2].toDouble()
            val body = m.groupValues[3]
            val matches = ENH_WORD_REGEX.findAll(body).toList()
            if (matches.isEmpty()) {
                val txt = LyricsTimingFixer.normalizeSpaces(body)
                if (txt.isNotEmpty()) out.add(LyricsTimingFixer.LyricLine(lineStart, txt))
                continue
            }
            val nextLineStart = rawLines.drop(i + 1).firstNotNullOfOrNull { nl ->
                ENH_LINE_REGEX.matchEntire(nl)?.let { nm ->
                    nm.groupValues[1].toDouble() * 60.0 + nm.groupValues[2].toDouble()
                }
            }

            val assembler = WordAssembler()
            val firstMatchStart = matches.first().range.first
            if (firstMatchStart > 0) {
                val lead = normalizeRawPiece(body.substring(0, firstMatchStart))
                val firstTagSec = matches.first().let { it.groupValues[1].toDouble() * 60.0 + it.groupValues[2].toDouble() }
                if (lead.trim().isNotEmpty()) {
                    assembler.add(lead, lineStart, maxOf(lineStart + 0.02, firstTagSec))
                }
            }

            for ((idx, wm) in matches.withIndex()) {
                val rawText = normalizeRawPiece(wm.groupValues[3])
                if (rawText.isEmpty()) continue
                val s = wm.groupValues[1].toDouble() * 60.0 + wm.groupValues[2].toDouble()
                val nextTag = matches.getOrNull(idx + 1)?.let { nm ->
                    nm.groupValues[1].toDouble() * 60.0 + nm.groupValues[2].toDouble()
                }
                val e = nextTag ?: nextLineStart ?: (s + 0.8)
                assembler.add(rawText, s, e)
            }
            val (fullText, words) = assembler.finish()
            if (fullText.isNotEmpty()) {
                out.add(LyricsTimingFixer.LyricLine(lineStart, fullText, words))
            }
        }
        return out
    }

    private fun normalizeRawPiece(s: String): String =
        s.replace('\u00A0', ' ').replace('\t', ' ').replace('\r', ' ').replace('\n', ' ')

    private fun parseAttrs(raw: String): Map<String, String> =
        ATTR_REGEX.findAll(raw).associate { it.groupValues[1] to it.groupValues[2] }

    private fun parseTimeSec(raw: String): Double? {
        val clean = raw.trim().removeSuffix("s")
        val parts = clean.split(':')
        return runCatching {
            when (parts.size) {
                3 -> parts[0].toDouble() * 3600.0 + parts[1].toDouble() * 60.0 + parts[2].toDouble()
                2 -> parts[0].toDouble() * 60.0 + parts[1].toDouble()
                else -> clean.toDouble()
            }
        }.getOrNull()
    }

    private fun decodeEntities(s: String): String {
        var out = s
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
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
}
