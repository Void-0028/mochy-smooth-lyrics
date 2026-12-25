package com.mochyy.mochymusic.module.smoothlyrics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Parses TTML XML, LyricsPlus/YouLyPlus v2 JSON, NetEase YRC, KuGou KRC,
 * enhanced LRC, and standard LRC into [LyricsTimingFixer.LyricLine] objects.
 */
object LyricsConverter {
    private val json = Json { ignoreUnknownKeys = true }

    private val P_TAG_REGEX = Regex("""<p\b([^>]*)>(.*?)</p>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val SPAN_REGEX = Regex("""<span\b([^>]*)>(.*?)</span>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val ATTR_REGEX = Regex("""([\w:-]+)\s*=\s*"([^"]*)"""")
    private val ANY_TAG_REGEX = Regex("""<[^>]+>""")

    private val ENH_LINE_REGEX = Regex("""^\[(\d{1,2}):(\d{2}(?:\.\d{1,3})?)\](.*)$""")
    private val ENH_WORD_REGEX = Regex("""<(\d{1,2}):(\d{2}(?:\.\d{1,3})?)>([^<]*)""")
    private val YRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)\](.*)$""")
    private val YRC_WORD_REGEX = Regex("""\((\d+),(\d+),\d+\)([^(]*)""")
    private val KRC_LINE_REGEX = Regex("""^\[(\d+),(\d+)\](.*)$""")
    private val KRC_WORD_REGEX = Regex("""<(\d+),(\d+),\d+>([^<]*)""")

    private val KRC_KEY = byteArrayOf(
        0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2D, 0xCE.toByte(), 0xD2.toByte(), 0x6E, 0x69,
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

            val rawSpans = SPAN_REGEX.findAll(body).toList()
            if (rawSpans.isEmpty()) {
                val text = decodeEntities(ANY_TAG_REGEX.replace(body, "")).replace(Regex("""\s+"""), " ").trim()
                if (text.isNotEmpty()) {
                    out.add(LyricsTimingFixer.LyricLine(pBegin, text, emptyList(), agent, isBg))
                }
                continue
            }

            // Build whole-word timing tokens by merging adjacent spans with no whitespace between them
            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var pendingText = StringBuilder()
            var pendingStart: Double? = null
            var pendingEnd = pBegin
            var lastSpanEndIdx = -1

            fun flushWord() {
                val w = pendingText.toString().trim()
                val s = pendingStart
                if (w.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(w)
                    words.add(LyricsTimingFixer.Word(w, s, maxOf(s + 0.06, pendingEnd)))
                }
                pendingText = StringBuilder()
                pendingStart = null
            }

            for (sm in rawSpans) {
                val sAttrs = parseAttrs(sm.groupValues[1])
                // Skip nested background vocal role markers or non-timed metadata spans
                val innerRaw = sm.groupValues[2]
                if (innerRaw.contains("<span", ignoreCase = true)) continue
                val role = sAttrs["ttm:role"]
                if (role != null && role.equals("x-translation", ignoreCase = true)) continue
                if (role != null && role.equals("x-roman", ignoreCase = true)) continue
                val wBegin = sAttrs["begin"]?.let(::parseTimeSec) ?: continue
                val wEnd = sAttrs["end"]?.let(::parseTimeSec) ?: pEnd ?: (wBegin + 0.4)
                val piece = decodeEntities(ANY_TAG_REGEX.replace(innerRaw, ""))
                if (piece.isBlank()) continue

                val hasSpaceBefore = if (lastSpanEndIdx >= 0 && lastSpanEndIdx < sm.range.first) {
                    body.substring(lastSpanEndIdx, sm.range.first).any(Char::isWhitespace)
                } else {
                    false
                }
                if (hasSpaceBefore || piece.first().isWhitespace()) {
                    flushWord()
                }
                if (pendingStart == null) pendingStart = wBegin
                pendingText.append(piece.trim())
                pendingEnd = maxOf(pendingEnd, wEnd)
                if (piece.last().isWhitespace()) {
                    flushWord()
                }
                lastSpanEndIdx = sm.range.last + 1
            }
            flushWord()

            val fullText = lineText.toString().trim()
            if (fullText.isNotEmpty()) {
                out.add(LyricsTimingFixer.LyricLine(pBegin, fullText, words, agent, isBg))
            }
        }
        return out
    }

    fun parseLyricsPlusJson(body: String): Pair<String?, List<LyricsTimingFixer.LyricLine>> {
        val root = json.parseToJsonElement(body).jsonObject
        val sourceUrl = root["metadata"]?.jsonObject?.get("sourceUrl")?.jsonPrimitive?.content
        val arr = root["lyrics"]?.jsonArray ?: return sourceUrl to emptyList()
        val lines = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (el in arr) {
            val obj = el.jsonObject
            val lineStartMs = obj["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: continue
            val agent = obj["agent"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val isBg = obj["isBackground"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
            val syllabus = obj["syllabus"]?.jsonArray
            if (syllabus.isNullOrEmpty()) {
                val text = obj["text"]?.jsonPrimitive?.content?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    lines.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, text, emptyList(), agent, isBg))
                }
                continue
            }

            // Merge glued syllable pieces into whole words cleanly
            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var buf = StringBuilder()
            var wStart: Double? = null
            var wEnd = lineStartMs / 1000.0

            fun flush() {
                val t = buf.toString().trim()
                val s = wStart
                if (t.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(t)
                    words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.06, wEnd)))
                }
                buf = StringBuilder()
                wStart = null
            }

            for (sEl in syllabus) {
                val so = sEl.jsonObject
                val st = (so["time"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: lineStartMs) / 1000.0
                val sd = (so["duration"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 300.0) / 1000.0
                val rawText = so["text"]?.jsonPrimitive?.content.orEmpty()
                if (rawText.isEmpty()) continue
                if (rawText.first().isWhitespace()) flush()
                if (wStart == null) wStart = st
                buf.append(rawText.trim())
                wEnd = maxOf(wEnd, st + sd)
                if (rawText.last().isWhitespace()) flush()
            }
            flush()

            val fallbackText = obj["text"]?.jsonPrimitive?.content?.trim().orEmpty()
            val text = lineText.toString().trim().ifEmpty { fallbackText }
            if (text.isNotEmpty()) {
                lines.add(LyricsTimingFixer.LyricLine(lineStartMs / 1000.0, text, words, agent, isBg))
            }
        }
        return sourceUrl to lines
    }

    fun parseNetEaseYrc(yrc: String): List<LyricsTimingFixer.LyricLine> {
        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (raw in yrc.lines()) {
            val lm = YRC_LINE_REGEX.matchEntire(raw.trim()) ?: continue
            val lineStartSec = (lm.groupValues[1].toDoubleOrNull() ?: continue) / 1000.0
            val matches = YRC_WORD_REGEX.findAll(lm.groupValues[3]).toList()
            if (matches.isEmpty()) continue

            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var buf = StringBuilder()
            var wStart: Double? = null
            var wEnd = lineStartSec

            fun flush() {
                val t = buf.toString().trim()
                val s = wStart
                if (t.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(t)
                    words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.06, wEnd)))
                }
                buf = StringBuilder()
                wStart = null
            }

            for (wm in matches) {
                val st = (wm.groupValues[1].toDoubleOrNull() ?: (lineStartSec * 1000.0)) / 1000.0
                val sd = (wm.groupValues[2].toDoubleOrNull() ?: 250.0) / 1000.0
                val rawText = wm.groupValues[3]
                if (rawText.isEmpty()) continue
                if (rawText.first().isWhitespace()) flush()
                if (wStart == null) wStart = st
                buf.append(rawText.trim())
                wEnd = maxOf(wEnd, st + sd)
                if (rawText.last().isWhitespace()) flush()
            }
            flush()

            val text = lineText.toString().trim()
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
        inflater.setInput(xored)
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n == 0) break
            baos.write(buf, 0, n)
        }
        inflater.end()
        val text = baos.toString("UTF-8")

        val out = mutableListOf<LyricsTimingFixer.LyricLine>()
        for (rawLine in text.lines()) {
            val lm = KRC_LINE_REGEX.matchEntire(rawLine.trim()) ?: continue
            val lineStartMs = lm.groupValues[1].toDoubleOrNull() ?: continue
            val matches = KRC_WORD_REGEX.findAll(lm.groupValues[3]).toList()
            if (matches.isEmpty()) continue

            val words = mutableListOf<LyricsTimingFixer.Word>()
            val lineText = StringBuilder()
            var wordBuf = StringBuilder()
            var wStart: Double? = null
            var wEnd = lineStartMs / 1000.0

            fun flush() {
                val t = wordBuf.toString().trim()
                val s = wStart
                if (t.isNotEmpty() && s != null) {
                    if (lineText.isNotEmpty()) lineText.append(' ')
                    lineText.append(t)
                    words.add(LyricsTimingFixer.Word(t, s, maxOf(s + 0.06, wEnd)))
                }
                wordBuf = StringBuilder()
                wStart = null
            }

            for (wm in matches) {
                val st = (lineStartMs + (wm.groupValues[1].toDoubleOrNull() ?: 0.0)) / 1000.0
                val sd = (wm.groupValues[2].toDoubleOrNull() ?: 250.0) / 1000.0
                val rawText = wm.groupValues[3]
                if (rawText.isEmpty()) continue
                if (rawText.first().isWhitespace()) flush()
                if (wStart == null) wStart = st
                wordBuf.append(rawText.trim())
                wEnd = maxOf(wEnd, st + sd)
                if (rawText.last().isWhitespace()) flush()
            }
            flush()

            val lineStr = lineText.toString().trim()
            if (lineStr.isNotEmpty()) {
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
                val txt = body.trim()
                if (txt.isNotEmpty()) out.add(LyricsTimingFixer.LyricLine(lineStart, txt))
                continue
            }
            val nextLineStart = rawLines.drop(i + 1).firstNotNullOfOrNull { nl ->
                ENH_LINE_REGEX.matchEntire(nl)?.let { nm ->
                    nm.groupValues[1].toDouble() * 60.0 + nm.groupValues[2].toDouble()
                }
            }
            val words = matches.mapIndexedNotNull { idx, wm ->
                val txt = wm.groupValues[3].trim()
                if (txt.isEmpty()) return@mapIndexedNotNull null
                val s = wm.groupValues[1].toDouble() * 60.0 + wm.groupValues[2].toDouble()
                val nextTag = matches.getOrNull(idx + 1)?.let { nm ->
                    nm.groupValues[1].toDouble() * 60.0 + nm.groupValues[2].toDouble()
                }
                val e = nextTag ?: nextLineStart ?: (s + 0.8)
                LyricsTimingFixer.Word(txt, s, maxOf(s + 0.06, e))
            }
            val fullText = words.joinToString(" ") { it.text }.trim()
            if (fullText.isNotEmpty()) {
                out.add(LyricsTimingFixer.LyricLine(lineStart, fullText, words))
            }
        }
        return out
    }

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

    private fun decodeEntities(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
}
