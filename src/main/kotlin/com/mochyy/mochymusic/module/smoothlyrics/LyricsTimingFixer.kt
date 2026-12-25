package com.mochyy.mochymusic.module.smoothlyrics

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Clamps stretched word end times and emits Mochy's EXACT pipe-delimited
 * per-word format (see Mochy LyricsUtils.kt:660-702):
 *
 *   [00:21.006]If it was ever hard to move
 *   <If:21.006:21.235|it:21.235:21.402|...|move:22.723:23.683>
 *
 * Guarantees for Mochy's LyricsUtils + LyricsGlowLine:
 * - Normalizes whitespace (\u00A0, \t, \r, \n, multi-spaces) identically in line text & tokens
 *   so LyricsGlowLine.karaokeTimedRanges's text.indexOf(word) never fails.
 * - Sorts words by startSec, filters empty words before calculating hardCeiling, and prevents
 *   fast syllables (<60ms) from overlapping the next word's startSec.
 * - Snaps bad line.startSec values (e.g. 0.0 when first word starts at 14.5s).
 * - Strips < > | and inline <mm:ss.xx> patterns that would misroute Mochy into rich-sync mode.
 */
object LyricsTimingFixer {
    enum class TimingMode(
        val lastWordPerCharSec: Double,
        val lastWordMinSec: Double,
        val lastWordMaxSec: Double,
        val midWordPerCharSec: Double,
        val midWordMaxSec: Double,
        val pauseGapSec: Double,
        val clampEnabled: Boolean,
    ) {
        EXACT(99.0, 0.05, 99.0, 99.0, 99.0, 99.0, clampEnabled = false),
        NATURAL(0.34, 0.70, 1.65, 0.42, 2.20, 0.60, clampEnabled = true),
        BALANCED(0.24, 0.60, 1.15, 0.34, 1.80, 0.40, clampEnabled = true),
        SNAPPY(0.16, 0.36, 0.78, 0.24, 1.20, 0.25, clampEnabled = true);

        companion object {
            fun fromId(id: String?): TimingMode = when (id?.trim()?.lowercase()) {
                "exact" -> EXACT
                "natural" -> NATURAL
                "snappy" -> SNAPPY
                else -> BALANCED
            }
        }
    }

    private const val SYLLABLE_GLYPH_WEIGHT = 3.0
    private const val MIN_WORD_SEC = 0.06
    private const val ABSOLUTE_MIN_WORD_SEC = 0.015
    private const val LINE_END_SAFETY_GAP_SEC = 0.02
    private const val WORD_GAP_SEC = 0.005

    private val MULTI_SPACE_REGEX = Regex("""[ \t\r\n\u00A0]+""")
    private val INLINE_RICH_TAG_REGEX = Regex("""<\d{1,2}:\d{2}(?:\.\d{1,3})?>""")

    data class Word(
        val text: String,
        val startSec: Double,
        val endSec: Double,
    )

    data class LyricLine(
        val startSec: Double,
        val text: String,
        val words: List<Word> = emptyList(),
        val agent: String? = null,
        val isBackground: Boolean = false,
    )

    fun normalizeSpaces(text: String): String =
        text.replace(MULTI_SPACE_REGEX, " ").trim()

    /** Matches Mochy's LyricsGlowLine.kt SyllableGlyphWeight, ignoring punctuation. */
    fun sungLength(text: String): Double {
        var total = 0.0
        for (ch in text.trim()) {
            if (ch in "?!.,;:\"'()[]{}…—–-") continue
            val code = ch.code
            val isSyllable = (code in 0x3040..0x30FF) ||
                (code in 0x4E00..0x9FFF) ||
                (code in 0xAC00..0xD7AF)
            total += if (isSyllable) SYLLABLE_GLYPH_WEIGHT else 1.0
        }
        return max(1.0, total)
    }

    fun fixLines(lines: List<LyricLine>, mode: TimingMode = TimingMode.BALANCED): List<LyricLine> {
        if (lines.isEmpty()) return emptyList()
        val sorted = lines
            .mapNotNull { l ->
                val cleanLine = normalizeSpaces(l.text)
                if (cleanLine.isEmpty()) null else l.copy(startSec = max(0.0, l.startSec), text = cleanLine)
            }
            .sortedBy { it.startSec }

        return sorted.mapIndexed { lineIdx, line ->
            val rawWords = line.words
                .mapNotNull { w ->
                    val ct = normalizeSpaces(w.text)
                    if (ct.isEmpty()) null else w.copy(text = ct, startSec = max(0.0, w.startSec))
                }
                .sortedBy { it.startSec }
            if (rawWords.isEmpty()) return@mapIndexed line.copy(words = emptyList())

            // Find next non-background lead line start to prevent lead words running over it
            val nextStartSec = sorted.drop(lineIdx + 1)
                .firstOrNull { !it.isBackground || line.isBackground }
                ?.startSec

            val fixedWords = ArrayList<Word>(rawWords.size)
            for (i in rawWords.indices) {
                val w = rawWords[i]
                val cleanText = w.text
                val start = max(0.0, w.startSec)
                val rawEnd = max(start + ABSOLUTE_MIN_WORD_SEC, w.endSec)
                val rawSpan = rawEnd - start
                val isLast = i == rawWords.lastIndex
                val nextWordStart = rawWords.getOrNull(i + 1)?.startSec

                val hardCeiling = when {
                    !isLast && nextWordStart != null && nextWordStart > start + ABSOLUTE_MIN_WORD_SEC ->
                        nextWordStart - WORD_GAP_SEC
                    isLast && nextStartSec != null && nextStartSec > start + ABSOLUTE_MIN_WORD_SEC ->
                        nextStartSec - LINE_END_SAFETY_GAP_SEC
                    else -> rawEnd
                }

                val targetEnd = if (!mode.clampEnabled) {
                    rawEnd
                } else {
                    val len = sungLength(cleanText)
                    val gapAfter = if (isLast && nextStartSec != null) {
                        max(0.0, nextStartSec - rawEnd)
                    } else if (!isLast && nextWordStart != null) {
                        max(0.0, nextWordStart - rawEnd)
                    } else {
                        999.0
                    }
                    val maxDur = if (isLast) {
                        min(mode.lastWordMaxSec, max(mode.lastWordMinSec, len * mode.lastWordPerCharSec))
                    } else {
                        min(mode.midWordMaxSec, max(0.28, len * mode.midWordPerCharSec))
                    }
                    val shouldClamp = rawSpan > maxDur && (isLast || gapAfter >= mode.pauseGapSec || rawSpan / len > 0.34)
                    if (shouldClamp) start + maxDur else rawEnd
                }

                val clampedEnd = min(targetEnd, max(start + ABSOLUTE_MIN_WORD_SEC, hardCeiling))
                val minAllowed = min(MIN_WORD_SEC, max(ABSOLUTE_MIN_WORD_SEC, hardCeiling - start))
                val finalEnd = max(start + minAllowed, clampedEnd)
                // Ensure fast consecutive syllables never overlap the next word
                val nonOverlapEnd = if (nextWordStart != null && nextWordStart > start + ABSOLUTE_MIN_WORD_SEC) {
                    min(finalEnd, max(start + ABSOLUTE_MIN_WORD_SEC, nextWordStart - WORD_GAP_SEC))
                } else {
                    finalEnd
                }
                fixedWords.add(Word(cleanText, start, nonOverlapEnd))
            }

            if (fixedWords.isEmpty()) {
                line.copy(words = emptyList())
            } else {
                val firstWordStart = fixedWords.first().startSec
                // Guard against broken <p begin="0"> when the first word actually begins later
                val alignedStart = if (line.startSec < firstWordStart - 0.5 || line.startSec > firstWordStart) {
                    firstWordStart
                } else {
                    line.startSec
                }
                line.copy(startSec = alignedStart, words = fixedWords)
            }
        }
    }

    /**
     * Emits Mochy's native pipe-delimited per-word LRC format.
     * Sanitizes < > | identically across line text and timing tokens, and prevents inline
     * <mm:ss.xx> strings from misrouting Mochy into parseRichSyncLyrics().
     */
    fun toMochyFormat(
        lines: List<LyricLine>,
        mode: TimingMode = TimingMode.BALANCED,
        preserveAgents: Boolean = true,
        headerLines: List<String> = emptyList(),
    ): String {
        val fixed = fixLines(lines, mode)
        val out = StringBuilder()
        for (h in headerLines) {
            if (h.isNotBlank()) out.appendLine(h.trim())
        }
        for (line in fixed) {
            val safeLineText = sanitizeLineText(line.text)
            if (safeLineText.isEmpty()) continue
            out.append(formatBracketTime(line.startSec))
            if (preserveAgents && line.isBackground) out.append("{bg}")
            if (preserveAgents && !line.agent.isNullOrBlank()) out.append("{agent:${line.agent}}")
            out.appendLine(safeLineText)

            if (line.words.isNotEmpty()) {
                val safeTokens = line.words.mapNotNull { w ->
                    val token = sanitizeWordToken(w.text)
                    if (token.isEmpty() || ':' in token) return@mapNotNull null
                    "$token:${formatSec(w.startSec)}:${formatSec(w.endSec)}"
                }
                if (safeTokens.isNotEmpty()) {
                    out.append('<')
                    out.append(safeTokens.joinToString("|"))
                    out.appendLine('>')
                }
            }
        }
        return out.toString().trimEnd()
    }

    private fun sanitizeLineText(raw: String): String =
        normalizeSpaces(
            raw.replace(INLINE_RICH_TAG_REGEX, "")
                .replace('|', ' ')
                .replace('<', ' ')
                .replace('>', ' '),
        )

    private fun sanitizeWordToken(raw: String): String =
        normalizeSpaces(
            raw.replace(INLINE_RICH_TAG_REGEX, "")
                .replace('|', ' ')
                .replace('<', ' ')
                .replace('>', ' '),
        ).let { if (':' in it) it.trim(':') else it }.trim()

    private fun formatBracketTime(sec: Double): String {
        val safe = max(0.0, sec)
        val totalMs = Math.round(safe * 1000.0)
        val m = totalMs / 60_000L
        val s = (totalMs % 60_000L) / 1000L
        val ms = totalMs % 1000L
        return String.format(Locale.US, "[%02d:%02d.%03d]", m, s, ms)
    }

    private fun formatSec(sec: Double): String =
        String.format(Locale.US, "%.3f", max(0.0, sec))
}
