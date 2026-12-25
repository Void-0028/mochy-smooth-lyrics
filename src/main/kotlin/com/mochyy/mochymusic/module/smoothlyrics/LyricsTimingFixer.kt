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
 * Why this matters:
 * - Mochy's parseLyrics() does NOT parse raw TTML XML at all.
 * - Mochy's rich-sync LRC parser (LyricsUtils.kt:630) ignores closing <end>
 *   tags and ALWAYS overwrites the last word's endTime with nextLineStartTime.
 * - Mochy's standard pipe-delimited format DOES preserve the exact startTime
 *   and endTime of every single word, including the final word of each line.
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
    private const val LINE_END_SAFETY_GAP_SEC = 0.02
    private const val WORD_GAP_SEC = 0.005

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
        val sorted = lines.filter { it.text.isNotBlank() }.sortedBy { it.startSec }
        return sorted.mapIndexed { lineIdx, line ->
            if (line.words.isEmpty()) return@mapIndexed line
            // Find next non-background lead line start to prevent lead words running over it
            val nextStartSec = sorted.drop(lineIdx + 1)
                .firstOrNull { !it.isBackground || line.isBackground }
                ?.startSec

            val fixedWords = ArrayList<Word>(line.words.size)
            for (i in line.words.indices) {
                val w = line.words[i]
                val cleanText = w.text.trim()
                if (cleanText.isEmpty()) continue
                val start = max(0.0, w.startSec)
                val rawEnd = max(start + MIN_WORD_SEC, w.endSec)
                val rawSpan = rawEnd - start
                val isLast = i == line.words.lastIndex
                val nextWordStart = line.words.getOrNull(i + 1)?.startSec
                val hardCeiling = when {
                    !isLast && nextWordStart != null && nextWordStart > start + MIN_WORD_SEC ->
                        nextWordStart - WORD_GAP_SEC
                    isLast && nextStartSec != null && nextStartSec > start + MIN_WORD_SEC ->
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

                val finalEnd = max(start + MIN_WORD_SEC, min(targetEnd, hardCeiling))
                fixedWords.add(Word(cleanText, start, finalEnd))
            }

            if (fixedWords.isEmpty()) {
                line.copy(words = emptyList())
            } else {
                // Keep line start aligned with its first timed word so LyricsGlowLine & MiniLyricsTicker agree
                val firstWordStart = fixedWords.first().startSec
                line.copy(startSec = min(line.startSec, firstWordStart), words = fixedWords)
            }
        }
    }

    /**
     * Emits Mochy's native pipe-delimited per-word LRC format.
     * Note: colons inside a word token break split(":") in Mochy's parser (parts.size == 3),
     * so we trim leading/trailing ':' from the timing lookup token only (leaving line text intact).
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
            out.append(formatBracketTime(line.startSec))
            if (preserveAgents && line.isBackground) out.append("{bg}")
            if (preserveAgents && !line.agent.isNullOrBlank()) out.append("{agent:${line.agent}}")
            out.appendLine(line.text)

            if (line.words.isNotEmpty()) {
                val safeTokens = line.words.mapNotNull { w ->
                    val token = w.text.replace('|', ' ').replace('<', ' ').replace('>', ' ')
                        .let { if (':' in it) it.trim(':') else it }
                        .trim()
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
