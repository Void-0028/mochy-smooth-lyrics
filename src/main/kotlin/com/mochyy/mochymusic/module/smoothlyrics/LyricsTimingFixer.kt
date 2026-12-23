package com.mochyy.mochymusic.module.smoothlyrics

import kotlin.math.max
import kotlin.math.min

/**
 * Fixes word/syllable-synced lyrics timestamps before handing them to Mochy's
 * native LyricsGlowLine renderer.
 *
 * Root cause in Mochy (ui/player/LyricsGlowLine.kt):
 * - FastSecPerChar = 0.10s, SlowSecPerChar = 0.34s
 * - When a provider (e.g. YouLyPlus, lrc.red, TTML) leaves a trailing word's
 *   endTime stretched into a 2-4s pause before the next line, secPerChar spikes
 *   above 0.34s and nextSwell stays near 1.0f for 88% of the silence.
 *
 * This fixer:
 * 1. Prevents words from overlapping the next word or next line.
 * 2. Clamps excessively long word durations (especially the last word before a
 *    pause) to a natural sung duration while preserving legitimate short holds.
 * 3. Outputs standard enhanced LRC or normalized TTML that Mochy's default UI
 *    renders with zero UI modifications.
 */
object LyricsTimingFixer {
    // Matches Mochy's LyricsGlowLine.kt thresholds
    private const val FAST_SEC_PER_CHAR = 0.10
    private const val MAX_SEC_PER_CHAR_NORMAL = 0.18
    private const val MAX_SEC_PER_CHAR_LAST_WORD = 0.15
    private const val MIN_WORD_DURATION_SEC = 0.12
    private const val MAX_LAST_WORD_SEC = 1.10
    private const val MAX_MID_WORD_SEC = 1.60
    private const val PAUSE_THRESHOLD_SEC = 0.40
    private const val SYLLABLE_GLYPH_WEIGHT = 3.0

    data class Word(
        val text: String,
        val startSec: Double,
        val endSec: Double,
    )

    data class Line(
        val startSec: Double,
        val endSec: Double?,
        val words: List<Word>,
        val rawText: String,
    )

    /**
     * Weighs CJK/Hangul syllables at 3.0 (matching Mochy's SyllableGlyphWeight)
     * and ignores trailing punctuation like ?, !, ., ,, ;, :.
     */
    fun sungLength(text: String): Double {
        var total = 0.0
        for (ch in text.trim()) {
            if (ch in "?!.,;:\"'()[]{}…—–-") continue
            val code = ch.code
            val isSyllable = (code in 0x3040..0x30FF) || // Hiragana & Katakana
                (code in 0x4E00..0x9FFF) || // CJK Unified Ideographs
                (code in 0xAC00..0xD7AF)    // Hangul Syllables
            total += if (isSyllable) SYLLABLE_GLYPH_WEIGHT else 1.0
        }
        return max(1.0, total)
    }

    /**
     * Clamps stretched word end times across all lines.
     */
    fun fixLines(lines: List<Line>): List<Line> {
        if (lines.isEmpty()) return lines
        val sorted = lines.sortedBy { it.startSec }
        return sorted.mapIndexed { lineIdx, line ->
            if (line.words.isEmpty()) return@mapIndexed line
            val nextLineStart = sorted.getOrNull(lineIdx + 1)?.startSec
            val fixedWords = line.words.mapIndexed { wordIdx, word ->
                val isLastWord = wordIdx == line.words.lastIndex
                val nextStart = if (isLastWord) nextLineStart else line.words[wordIdx + 1].startSec
                val rawSpan = (word.endSec - word.startSec).coerceAtLeast(0.0)
                val len = sungLength(word.text)

                // Hard upper bound so we never overlap the next word/line
                val nonOverlapEnd = if (nextStart != null && nextStart > word.startSec) {
                    nextStart - 0.02
                } else {
                    word.endSec
                }
                val gapToNext = if (nextStart != null) max(0.0, nextStart - word.startSec - rawSpan) else 999.0

                // Natural duration cap based on character/syllable length
                val perCharCap = if (isLastWord) MAX_SEC_PER_CHAR_LAST_WORD else MAX_SEC_PER_CHAR_NORMAL
                val maxDur = if (isLastWord) {
                    min(MAX_LAST_WORD_SEC, max(0.32, len * perCharCap))
                } else {
                    min(MAX_MID_WORD_SEC, max(0.28, len * perCharCap))
                }

                // Clamp if the word is stretched past its natural duration AND
                // either sits before a pause or exceeds slow-swell threshold.
                val secPerChar = rawSpan / len
                val shouldClamp = rawSpan > maxDur && (
                    isLastWord || gapToNext >= PAUSE_THRESHOLD_SEC || secPerChar > 0.34
                )

                val targetEnd = if (shouldClamp) {
                    word.startSec + maxDur
                } else {
                    word.startSec + max(MIN_WORD_DURATION_SEC, rawSpan)
                }

                val finalEnd = min(targetEnd, nonOverlapEnd).coerceAtLeast(word.startSec + 0.05)
                word.copy(endSec = finalEnd)
            }

            val lineEnd = fixedWords.last().endSec
            line.copy(endSec = lineEnd, words = fixedWords)
        }
    }

    /**
     * Parses enhanced LRC `[mm:ss.xx]<mm:ss.xx>word ...` and returns fixed enhanced LRC.
     */
    fun fixEnhancedLrc(lrc: String): String {
        val lineTimeRegex = Regex("""^\[(\d+):(\d+(?:\.\d+)?)\](.*)$""")
        val wordTagRegex = Regex("""<(\d+):(\d+(?:\.\d+)?)>([^<]*)""")

        val parsed = mutableListOf<Line>()
        val passthroughHeader = mutableListOf<String>()

        for (rawLine in lrc.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val m = lineTimeRegex.matchEntire(trimmed)
            if (m == null) {
                passthroughHeader.add(rawLine)
                continue
            }
            val lineStart = toSeconds(m.groupValues[1], m.groupValues[2])
            val body = m.groupValues[3]
            val matches = wordTagRegex.findAll(body).toList()
            if (matches.isEmpty()) {
                parsed.add(Line(lineStart, null, emptyList(), body.trim()))
                continue
            }
            val words = matches.mapIndexed { idx, wm ->
                val wStart = toSeconds(wm.groupValues[1], wm.groupValues[2])
                val wText = wm.groupValues[3]
                val nextWStart = matches.getOrNull(idx + 1)?.let {
                    toSeconds(it.groupValues[1], it.groupValues[2])
                }
                val wEnd = if (nextWStart != null && nextWStart > wStart) {
                    nextWStart
                } else {
                    // Fallback; fixLines will clamp against nextLineStart
                    wStart + 2.5
                }
                Word(text = wText.trimEnd(), startSec = wStart, endSec = wEnd)
            }.filter { it.text.isNotBlank() }

            parsed.add(Line(lineStart, null, words, words.joinToString(" ") { it.text }))
        }

        val fixed = fixLines(parsed)
        val out = StringBuilder()
        for (h in passthroughHeader) out.appendLine(h)

        for (line in fixed) {
            out.append(formatBracketTime(line.startSec))
            if (line.words.isEmpty()) {
                out.appendLine(line.rawText)
            } else {
                for (w in line.words) {
                    out.append(formatAngleTime(w.startSec))
                    out.append(w.text)
                    out.append(formatAngleTime(w.endSec))
                    out.append(' ')
                }
                out.appendLine()
            }
        }
        return out.toString().trimEnd()
    }

    /**
     * Normalizes TTML `<span begin="..." end="...">word</span>` end attributes
     * without altering any other TTML structure or styling.
     */
    fun fixTtml(ttml: String): String {
        val spanRegex = Regex("""(<span\b[^>]*\bbegin="([^"]+)"[^>]*\bend="([^"]+)"[^>]*>)([^<]*)(</span>)""")
        val matches = spanRegex.findAll(ttml).toList()
        if (matches.isEmpty()) return ttml

        val words = matches.map { m ->
            Word(
                text = m.groupValues[4],
                startSec = parseTtmlTime(m.groupValues[2]),
                endSec = parseTtmlTime(m.groupValues[3]),
            )
        }
        val fixed = fixLines(listOf(Line(words.first().startSec, words.last().endSec, words, ""))).first().words

        val sb = StringBuilder()
        var cursor = 0
        matches.forEachIndexed { idx, m ->
            sb.append(ttml, cursor, m.range.first)
            val openTag = m.groupValues[1]
            val newEnd = formatTtmlTime(fixed[idx].endSec)
            val updatedOpenTag = openTag.replace(Regex("""\bend="[^"]+""""), """end="$newEnd"""")
            sb.append(updatedOpenTag)
            sb.append(m.groupValues[4])
            sb.append(m.groupValues[5])
            cursor = m.range.last + 1
        }
        sb.append(ttml, cursor, ttml.length)
        return sb.toString()
    }

    private fun toSeconds(min: String, sec: String): Double =
        min.toDouble() * 60.0 + sec.toDouble()

    private fun formatBracketTime(sec: Double): String {
        val safe = max(0.0, sec)
        val m = (safe / 60).toInt()
        val s = safe - m * 60
        return "[%02d:%05.2f]".format(java.util.Locale.US, m, s)
    }

    private fun formatAngleTime(sec: Double): String {
        val safe = max(0.0, sec)
        val m = (safe / 60).toInt()
        val s = safe - m * 60
        return "<%02d:%05.2f>".format(java.util.Locale.US, m, s)
    }

    private fun parseTtmlTime(raw: String): Double {
        val s = raw.trim().removeSuffix("s")
        val parts = s.split(":")
        return when (parts.size) {
            3 -> parts[0].toDouble() * 3600.0 + parts[1].toDouble() * 60.0 + parts[2].toDouble()
            2 -> parts[0].toDouble() * 60.0 + parts[1].toDouble()
            else -> s.toDoubleOrNull() ?: 0.0
        }
    }

    private fun formatTtmlTime(sec: Double): String {
        val safe = max(0.0, sec)
        val h = (safe / 3600).toInt()
        val m = ((safe % 3600) / 60).toInt()
        val s = safe % 60
        return if (h > 0) {
            "%02d:%02d:%06.3f".format(java.util.Locale.US, h, m, s)
        } else {
            "%02d:%06.3f".format(java.util.Locale.US, m, s)
        }
    }
}
