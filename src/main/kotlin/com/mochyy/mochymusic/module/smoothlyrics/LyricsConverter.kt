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
 * Key v3.5.0 bug fixes:
 * - Reset pendingEnd / wEnd inside flushWord() / flush() in ALL 4 syllable parsers
 *   so an earlier word's endTime never bleeds forward across subsequent words.
 * - Skip whitespace-only syllable tokens AFTER flushing so spaces never overwrite
 *   the next word's startSec.
 * - Depth-aware TTML <span> walker: preserves nested ttm:role="x-bg" backing vocals
 *   as separate {bg} lines and skips x-translation / x-roman subtrees cleanly.
 * - Lookahead regexes in NetEase YRC / KuGou KRC / enhanced LRC so literal "(" or "<"
 *   inside lyric text never truncates words, and preserves untimed/leading-text lines.
 * - Full numeric HTML entity decoding (&#NNN; / &#xHHH; / &nbsp;) + \u00A0 normalization.
 * - Inflater.end() in finally block to avoid native zlib leaks on corrupt KRC payloads.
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
    private val KRC_CREDIT_REGEX = Regex("""^(?:(?:Lyrics|Composed|Arranged|Produced|Mixed|Mastered|Vocal|Music|Words)\s+by\s*[:：]|(?:作?词|作?曲|编曲|制作人?|混音|母带|录音|监制|发行|出品|OP|SP)\s*[:：])""", RegexOption.IGNORE_CASE)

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

    fun parseTtml(ttml: String): List<LyricsTimingFixer.LyricLine> {
        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (pm in P_TAG_REGEX.findAll(ttml)) {
            val attrs = parseAttrs(pm.groupValues[1])
            val body = pm.groupValues[2]
            val pBegin = attrs["begin"]?.let(::parseTimeSec) ?: continue
            val pEnd = attrs["end"]?.let(::parseTimeSec)
            val agent = attrs["ttm:agent"]?.takeIf { it.isNotBlank() }
            val isBg = attrs["ttm:role"]?.equals("x-bg", ignoreCase = true) == true

            val topSpans = extractTopLevelSpans(body)
            if (topSpans.isEmpty()) {
                val text = LyricsTimingFixer.normalizeSpaces(decodeEntities(ANY_TAG_REGEX.replace(body, "")))
                if (text.isNotEmpty()) {
                    out.add(LyricsTimingFixer.LyricLine(pBegin, text, emptyList(), agent, isBg))
                }
                continue
            }

            // Collect lead spans and any nested x-bg spans separately so neither gets dropped or mangled
            val leadSpans = mutableListOf<SpanNode>()
            val bgSpans = mutableListOf<SpanNode>()
            for (sp in topSpans) {
                val role = sp.attrs["ttm:role"]?.lowercase()
                when {
                    role == "x-translation" || role == "x-roman" -> continue
                    role == "x-bg" -> bgSpans.add(sp)
                    sp.body.contains("<span", ignoreCase = true) -> {
                        val children = extractTopLevelSpans(sp.body)
                        for (ch in children) {
                            val cr = ch.attrs["ttm:role"]?.lowercase()
                            if (cr == "x-translation" || cr == "x-roman") continue
                            if (cr == "x-bg") bgSpans.add(ch) else leadSpans.add(ch)
                        }
                    }
                    else -> leadSpans.add(sp)
                }
            }

            buildLineFromSpans(body, leadSpans, pBegin, pEnd, agent, isBg)?.let(out::add)
            for (bg in bgSpans) {
                val bgBegin = bg.attrs["begin"]?.let(::parseTimeSec) ?: pBegin
                val bgEnd = bg.attrs["end"]?.let(::parseTimeSec) ?: pEnd
                val innerSpans = extractTopLevelSpans(bg.body).filter {
                    val r = it.attrs["ttm:role"]?.lowercase()
                    r != "x-translation" && r != "x-roman"
                }
                if (innerSpans.isNotEmpty()) {
                    buildLineFromSpans(bg.body, innerSpans, bgBegin, bgEnd, agent, isBg = true)?.let(out::add)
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

    private fun buildLineFromSpans(
        container: String,
        spans: List<SpanNode>,
        pBegin: Double,
        pEnd: Double?,
        agent: String?,
        isBg: Boolean,
    ): LyricsTimingFixer.LyricLine? {
        if (spans.isEmpty()) return null
        val words = mutableListOf<LyricsTimingFixer.Word>()
        val lineText = StringBuilder()
        var pendingText = StringBuilder()
        var pendingStart: Double? = null
        var pendingEnd = 0.0
        var lastSpanEndIdx = -1

        fun flushWord() {
            val w = LyricsTimingFixer.normalizeSpaces(pendingText.toString())
            val s = pendingStart
            if (w.isNotEmpty() && s != null) {
                if (lineText.isNotEmpty()) lineText.append(' ')
                lineText.append(w)
                words.add(LyricsTimingFixer.Word(w, s, maxOf(s + 0.02, pendingEnd)))
            }
            pendingText = StringBuilder()
            pendingStart = null
            pendingEnd = 0.0
        }

        for (sp in spans) {
            val wBegin = sp.attrs["begin"]?.let(::parseTimeSec) ?: continue
            val wEnd = sp.attrs["end"]?.let(::parseTimeSec) ?: pEnd ?: (wBegin + 0.4)
            val rawPiece = normalizeRawPiece(decodeEntities(ANY_TAG_REGEX.replace(sp.body, "")))
            if (rawPiece.isEmpty()) continue

            val hasSpaceBefore = if (lastSpanEndIdx >= 0 && lastSpanEndIdx < sp.startOffset) {
                val gap = container.substring(lastSpanEndIdx, sp.startOffset)
                gap.any { it.isWhitespace() || it == '\u00A0' }
            } else {
                false
            }
            val startsWithSpace = rawPiece.first().isWhitespace()
            val endsWithSpace = rawPiece.last().isWhitespace()
            if (hasSpaceBefore || startsWithSpace) {
                flushWord()
            }
            val piece = rawPiece.trim()
            if (piece.isEmpty()) {
                lastSpanEndIdx = sp.endOffset
                continue
            }
            if (pendingStart == null) pendingStart = wBegin
            pendingText.append(piece)
            pendingEnd = if (pendingEnd == 0.0) wEnd else maxOf(pendingEnd, wEnd)
            if (endsWithSpace) {
                flushWord()
            }
            lastSpanEndIdx = sp.endOffset
        }
        flushWord()

        val fullText = LyricsTimingFixer.normalizeSpaces(lineText.toString())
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
                if (text.isNotEmpty()) {
                    lines.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, text, emptyList(), agent, isBg))
                }
                continue
            }

            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var buf = StringBuilder()
            var wStart: Double? = null
            var wEnd = 0.0

            fun flush() {
                val t = LyricsTimingFixer.normalizeSpaces(buf.toString())
                val s = wStart
                if (t.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(t)
                    words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.02, wEnd)))
                }
                buf = StringBuilder()
                wStart = null
                wEnd = 0.0
            }

            for (sEl in syllabus) {
                val so = sEl.jsonObject
                val st = (so["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: lineStartMs) / 1000.0
                val sd = (so["duration"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 300.0) / 1000.0
                val rawText = normalizeRawPiece(so["text"]?.jsonPrimitive?.content.orEmpty())
                if (rawText.isEmpty()) continue
                val startsWithSpace = rawText.first().isWhitespace()
                val endsWithSpace = rawText.last().isWhitespace()
                if (startsWithSpace) flush()
                val piece = rawText.trim()
                if (piece.isEmpty()) continue
                if (wStart == null) wStart = st
                buf.append(piece)
                val endVal = st + maxOf(0.0, sd)
                wEnd = if (wEnd == 0.0) endVal else maxOf(wEnd, endVal)
                if (endsWithSpace) flush()
            }
            flush()

            val fallbackText = LyricsTimingFixer.normalizeSpaces(obj["text"]?.jsonPrimitive?.content.orEmpty())
            val text = LyricsTimingFixer.normalizeSpaces(lineText.toString()).ifEmpty { fallbackText }
            if (text.isNotEmpty()) {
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
                if (plain.isNotEmpty()) out.add(LyricsTimingFixer.LyricLine(lineStartSec, plain))
                continue
            }

            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var buf = StringBuilder()
            var wStart: Double? = null
            var wEnd = 0.0

            fun flush() {
                val t = LyricsTimingFixer.normalizeSpaces(buf.toString())
                val s = wStart
                if (t.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(t)
                    words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.02, wEnd)))
                }
                buf = StringBuilder()
                wStart = null
                wEnd = 0.0
            }

            for (wm in matches) {
                val st = (wm.groupValues[1].toDoubleOrNull() ?: (lineStartSec * 1000.0)) / 1000.0
                val sd = (wm.groupValues[2].toDoubleOrNull() ?: 250.0) / 1000.0
                val rawText = normalizeRawPiece(wm.groupValues[3])
                if (rawText.isEmpty()) continue
                val startsWithSpace = rawText.first().isWhitespace()
                val endsWithSpace = rawText.last().isWhitespace()
                if (startsWithSpace) flush()
                val piece = rawText.trim()
                if (piece.isEmpty()) continue
                if (wStart == null) wStart = st
                buf.append(piece)
                val endVal = st + maxOf(0.0, sd)
                wEnd = if (wEnd == 0.0) endVal else maxOf(wEnd, endVal)
                if (endsWithSpace) flush()
            }
            flush()

            val text = LyricsTimingFixer.normalizeSpaces(lineText.toString())
            if (text.isNotEmpty()) {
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
                if (plain.isNotEmpty() && !KRC_CREDIT_REGEX.containsMatchIn(plain)) {
                    out.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, plain))
                }
                continue
            }

            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var wordBuf = StringBuilder()
            var wStart: Double? = null
            var wEnd = 0.0

            fun flush() {
                val t = LyricsTimingFixer.normalizeSpaces(wordBuf.toString())
                val s = wStart
                if (t.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(t)
                    words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.02, wEnd)))
                }
                wordBuf = StringBuilder()
                wStart = null
                wEnd = 0.0
            }

            for (wm in matches) {
                val st = (lineStartMs + (wm.groupValues[1].toDoubleOrNull() ?: 0.0)) / 1000.0
                val sd = (wm.groupValues[2].toDoubleOrNull() ?: 250.0) / 1000.0
                val rawText = normalizeRawPiece(wm.groupValues[3])
                if (rawText.isEmpty()) continue
                val startsWithSpace = rawText.first().isWhitespace()
                val endsWithSpace = rawText.last().isWhitespace()
                if (startsWithSpace) flush()
                val piece = rawText.trim()
                if (piece.isEmpty()) continue
                if (wStart == null) wStart = st
                wordBuf.append(piece)
                val endVal = st + maxOf(0.0, sd)
                wEnd = if (wEnd == 0.0) endVal else maxOf(wEnd, endVal)
                if (endsWithSpace) flush()
            }
            flush()

            val lineStr = LyricsTimingFixer.normalizeSpaces(lineText.toString())
            if (lineStr.isNotEmpty() && !KRC_CREDIT_REGEX.containsMatchIn(lineStr)) {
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

            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var buf = StringBuilder()
            var wStart: Double? = null
            var wEnd = 0.0

            fun flush() {
                val t = LyricsTimingFixer.normalizeSpaces(buf.toString())
                val s = wStart
                if (t.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(t)
                    words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.02, wEnd)))
                }
                buf = StringBuilder()
                wStart = null
                wEnd = 0.0
            }

            // Preserve any leading text sung at lineStart before the first <mm:ss.xx> tag
            val firstMatchStart = matches.first().range.first
            if (firstMatchStart > 0) {
                val lead = normalizeRawPiece(body.substring(0, firstMatchStart))
                val firstTagSec = matches.first().let { it.groupValues[1].toDouble() * 60.0 + it.groupValues[2].toDouble() }
                if (lead.trim().isNotEmpty()) {
                    wStart = lineStart
                    buf.append(lead.trim())
                    wEnd = maxOf(lineStart + 0.02, firstTagSec)
                    if (lead.last().isWhitespace()) flush()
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
                val startsWithSpace = rawText.first().isWhitespace()
                val endsWithSpace = rawText.last().isWhitespace()
                if (startsWithSpace) flush()
                val piece = rawText.trim()
                if (piece.isEmpty()) continue
                if (wStart == null) wStart = s
                buf.append(piece)
                wEnd = if (wEnd == 0.0) e else maxOf(wEnd, e)
                if (endsWithSpace) flush()
            }
            flush()

            val fullText = LyricsTimingFixer.normalizeSpaces(lineText.toString())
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
