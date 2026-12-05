package com.kamran.stickcut

import android.content.Context
import java.text.Normalizer
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Step 110: script matching.
// - The pasted script is split into words (time stamps and "Image N" lines are removed).
// - The recognised words are matched to the script words (edit-distance, in order).
// - In the result every word has the SPELLING of the script. Matched words keep the time
//   heard in the audio. Script words that were not matched get an ESTIMATED time
//   between their matched neighbours.
// - Recognised words that are not in the script are LEFT OUT (the count is reported).
// - If the script is not the text of this audio, the result will be wrong. The report shows
//   the matched percentage so that this can be noticed.
// ---------------------------------------------------------------------------

object ScriptStore {
    private const val PREFS = "stickcut_script"
    private const val KEY = "text"

    fun load(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "") ?: ""
    }

    fun save(context: Context, text: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, text.take(200_000))
            .apply()
    }
}

class ScriptReport(
    val scriptWords: Int,
    val matched: Int,
    val estimated: Int,
    val droppedRecognised: Int
) {
    val matchedPercent: Int
        get() = if (scriptWords == 0) 0 else matched * 100 / scriptWords
}

class ScriptAlignResult(
    val words: List<CaptionWord>,
    val report: ScriptReport
)

object ScriptAlign {
    private const val GAP = 0.85f
    private const val MAX_DIST = 0.5f
    private const val MAX_CELLS = 36_000_000L
    private const val INF = 1e9f

    // Letters and Bengali vowel signs are kept, punctuation and joiners are removed.
    fun normalize(word: String): String {
        val nfc = Normalizer.normalize(word, Normalizer.Form.NFC)
        val sb = StringBuilder()
        for (c in nfc) {
            if (c == '\u200c' || c == '\u200d') continue
            val type = Character.getType(c)
            val keep = Character.isLetterOrDigit(c) ||
                type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()
            if (keep) sb.append(c.lowercaseChar())
        }
        return sb.toString()
    }

    // Words of the script, with time stamps and "Image N" lines removed.
    fun parseScript(text: String): List<String> {
        val imageLine = Regex("^\\s*image\\s*\\d+\\s*[:.]?\\s*$", RegexOption.IGNORE_CASE)
        val whitespace = Regex("\\s+")
        val out = ArrayList<String>()
        for (line in text.lines()) {
            if (imageLine.matches(line)) continue
            for (token in line.trim().split(whitespace)) {
                if (token.isEmpty()) continue
                if (token.contains(':') && token.all { it.isDigit() || ":.,-–—→[]()".indexOf(it) >= 0 }) continue
                if (normalize(token).isEmpty()) continue
                out.add(token)
            }
        }
        return out
    }

    private fun lev(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val t = prev
            prev = cur
            cur = t
        }
        return prev[b.length]
    }

    private fun dist(a: String, b: String): Float {
        if (a == b) return 0f
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 0f
        if (abs(a.length - b.length).toFloat() / maxLen > MAX_DIST) return 1f
        return lev(a, b).toFloat() / maxLen
    }

    private fun subCost(a: String, b: String): Float {
        val d = dist(a, b)
        return if (d <= MAX_DIST) d else 2f
    }

    private fun estimate(len: Int): Long = (200L + 60L * len).coerceIn(200L, 900L)

    // recognised must be sorted by start time. Throws AsrException when nothing matches.
    fun align(recognised: List<CaptionWord>, script: List<String>): ScriptAlignResult {
        val n = recognised.size
        val m = script.size
        if (n == 0 || m == 0) throw AsrException("There is nothing to match with the script.")
        if (n.toLong() * m.toLong() > MAX_CELLS) {
            throw AsrException("The script and the voice are too long to match in one go.")
        }
        val rn = Array(n) { normalize(recognised[it].text) }
        val sn = Array(m) { normalize(script[it]) }

        val band = 150 + abs(n - m) / 2
        val w = m + 1
        val back = ByteArray((n + 1) * w)
        var prev = FloatArray(w) { INF }
        var cur = FloatArray(w) { INF }
        val hi0 = minOf(m, band)
        for (j in 0..hi0) {
            prev[j] = j * GAP
            back[j] = 2
        }
        for (i in 1..n) {
            java.util.Arrays.fill(cur, INF)
            val center = (i.toLong() * m / n).toInt()
            val lo = maxOf(0, center - band)
            val hi = minOf(m, center + band)
            for (j in lo..hi) {
                var best = INF
                var code = 0
                if (j == 0) {
                    best = prev[0] + GAP
                    code = 1
                } else {
                    val d = prev[j - 1]
                    if (d < INF) {
                        best = d + subCost(rn[i - 1], sn[j - 1])
                        code = 0
                    }
                    val up = prev[j] + GAP
                    if (up < best) {
                        best = up
                        code = 1
                    }
                    val left = cur[j - 1] + GAP
                    if (left < best) {
                        best = left
                        code = 2
                    }
                }
                cur[j] = best
                back[i * w + j] = code.toByte()
            }
            val t = prev
            prev = cur
            cur = t
        }

        val matchOf = IntArray(m) { -1 }
        var dropped = 0
        var i = n
        var j = m
        while (i > 0 || j > 0) {
            val code = if (i == 0) 2 else if (j == 0) 1 else back[i * w + j].toInt()
            when (code) {
                0 -> {
                    if (dist(rn[i - 1], sn[j - 1]) <= MAX_DIST) {
                        matchOf[j - 1] = i - 1
                    } else {
                        dropped += 1
                    }
                    i -= 1
                    j -= 1
                }
                1 -> {
                    dropped += 1
                    i -= 1
                }
                else -> {
                    j -= 1
                }
            }
        }

        val matched = matchOf.count { it >= 0 }
        if (matched == 0) {
            throw AsrException(
                "The script does not match the voice (not one word matched). Is it the script of this audio?"
            )
        }

        val starts = LongArray(m)
        for (k in 0 until m) {
            if (matchOf[k] >= 0) starts[k] = recognised[matchOf[k]].startMs
        }
        var idx = 0
        while (idx < m) {
            if (matchOf[idx] >= 0) {
                idx += 1
                continue
            }
            var end = idx
            while (end < m && matchOf[end] < 0) end += 1
            val lens = IntArray(end - idx) { sn[idx + it].length.coerceAtLeast(1) }
            val total = lens.sum()
            val leftT: Long? = if (idx > 0) {
                val r = recognised[matchOf[idx - 1]]
                minOf(r.endMs, r.startMs + 600L)
            } else {
                null
            }
            val rightT: Long? = if (end < m) recognised[matchOf[end]].startMs else null
            if (leftT != null && rightT != null) {
                val span = maxOf(rightT - leftT, (end - idx) * 60L)
                var cum = 0
                for (k in idx until end) {
                    starts[k] = leftT + span * cum / total
                    cum += lens[k - idx]
                }
            } else if (leftT != null) {
                var t = leftT
                for (k in idx until end) {
                    starts[k] = t
                    t += estimate(lens[k - idx])
                }
            } else if (rightT != null) {
                var sum = 0L
                for (k in idx until end) sum += estimate(lens[k - idx])
                var t = (rightT - sum).coerceAtLeast(0L)
                for (k in idx until end) {
                    starts[k] = t
                    t += estimate(lens[k - idx])
                }
            }
            idx = end
        }

        val out = ArrayList<CaptionWord>(m)
        var last = 0L
        for (k in 0 until m) {
            val s = maxOf(starts[k], last)
            val nextS = if (k + 1 < m) maxOf(starts[k + 1], s) else s + 400L
            val e = nextS.coerceIn(s + 40L, s + 1500L)
            out.add(CaptionWord(script[k], s, e))
            last = s
        }
        return ScriptAlignResult(
            words = out,
            report = ScriptReport(
                scriptWords = m,
                matched = matched,
                estimated = m - matched,
                droppedRecognised = dropped
            )
        )
    }
}
