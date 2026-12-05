package com.kamran.stickcut

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Step 100 / 109: try to recover words that were missed (suspected speech holes).
// - For every suspected hole the audio around it is listened to again in 3 ways:
//   as it is, made louder, and slowed down (1.25x). This is an EXPERIMENT: it may find
//   nothing, and a found word can be wrong.
// - Nothing is added automatically. The user listens (play button) and taps Add.
// - Step 109: after one word is added, other spellings within 0.5 s are marked "Skip".
// - An added word has an ESTIMATED end time (not measured). Undo is available.
// ---------------------------------------------------------------------------

class RecoveryCandidate(
    val text: String,
    val startMs: Long, // relative to the start of the audio file
    val votes: Int,
    val variants: String
)

class RecoveryResult(
    val holeCount: Int,
    val candidates: List<RecoveryCandidate>,
    val tookMs: Long
)

object WordRecovery {

    private const val CONTEXT_MS = 2000L
    private const val SLOW = 1.25f
    private const val NEAR_EXISTING_MS = 200L
    private const val HOLE_PAD_MS = 300L
    private const val CLUSTER_MS = 300L
    private const val MAX_HOLES = 40
    private val NAMES = listOf("normal", "louder", "slower")

    @Volatile
    var cancelled = false

    @Volatile
    var progress = 0

    private class Piece(
        val variant: Int,
        val samples: FloatArray,
        val speed: Float,
        val baseMs: Long,
        val holeStart: Long,
        val holeEnd: Long
    )

    private class Raw(val text: String, val startMs: Long, val variant: Int)

    // Blocking. Call it away from the main thread.
    fun run(
        context: Context,
        samples: FloatArray,
        captionOffsetMs: Long,
        cues: List<CaptionCue>
    ): RecoveryResult {
        val started = System.currentTimeMillis()
        cancelled = false
        progress = 0
        if (!SherpaBengaliModel.isInstalled(context)) {
            throw AsrException("The Bengali model is not downloaded yet.")
        }
        val audioMs = samples.size * 1000L / AudioDecoder16k.RATE
        val report = SpeechHoleScan.scan(samples, captionOffsetMs, 7f, cues)
        val holes = report.holes.take(MAX_HOLES)
        if (holes.isEmpty()) {
            return RecoveryResult(0, emptyList(), System.currentTimeMillis() - started)
        }

        val existing = ArrayList<Long>()
        for (cue in cues) {
            for (w in cue.words) existing.add(w.startMs - captionOffsetMs)
        }

        val perMs = AudioDecoder16k.RATE / 1000
        val pieces = ArrayList<Piece>()
        for (hole in holes) {
            val from = (hole.startMs - CONTEXT_MS).coerceAtLeast(0L)
            val to = (hole.endMs + CONTEXT_MS).coerceAtMost(audioMs)
            val a = (from * perMs).toInt().coerceIn(0, samples.size)
            val b = (to * perMs).toInt().coerceIn(a, samples.size)
            if (b - a < AudioDecoder16k.RATE / 4) continue
            val base = samples.copyOfRange(a, b)
            pieces.add(Piece(0, base, 1f, from, hole.startMs, hole.endMs))
            pieces.add(Piece(1, louder(base), 1f, from, hole.startMs, hole.endMs))
            pieces.add(Piece(2, slower(base, SLOW), SLOW, from, hole.startMs, hole.endMs))
        }
        if (pieces.isEmpty()) return RecoveryResult(holes.size, emptyList(), System.currentTimeMillis() - started)

        val decoded = transcribe(context, pieces.map { it.samples })

        val raws = ArrayList<Raw>()
        for ((i, piece) in pieces.withIndex()) {
            for (w in decoded[i]) {
                val real = piece.baseMs + (w.startMs / piece.speed).toLong()
                if (real < piece.holeStart - HOLE_PAD_MS || real > piece.holeEnd + HOLE_PAD_MS) continue
                if (existing.any { abs(it - real) < NEAR_EXISTING_MS }) continue
                raws.add(Raw(w.text, real, piece.variant))
            }
        }
        raws.sortBy { it.startMs }

        // The same word found in several variants at about the same time is ONE candidate.
        val candidates = ArrayList<RecoveryCandidate>()
        val used = BooleanArray(raws.size)
        for (i in raws.indices) {
            if (used[i]) continue
            used[i] = true
            val variants = sortedSetOf(raws[i].variant)
            var startSum = raws[i].startMs
            var count = 1
            for (j in i + 1 until raws.size) {
                if (used[j]) continue
                if (raws[j].startMs - raws[i].startMs > CLUSTER_MS) break
                if (raws[j].text == raws[i].text) {
                    used[j] = true
                    variants.add(raws[j].variant)
                    startSum += raws[j].startMs
                    count += 1
                }
            }
            candidates.add(
                RecoveryCandidate(
                    text = raws[i].text,
                    startMs = startSum / count,
                    votes = variants.size,
                    variants = variants.joinToString("+") { NAMES[it] }
                )
            )
        }
        return RecoveryResult(
            holeCount = holes.size,
            candidates = candidates.sortedBy { it.startMs },
            tookMs = System.currentTimeMillis() - started
        )
    }

    private fun louder(x: FloatArray): FloatArray {
        var peak = 0f
        for (v in x) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        val gain = if (peak > 0.0005f) minOf(0.9f / peak, 30f) else 1f
        val out = FloatArray(x.size)
        for (i in x.indices) out[i] = (x[i] * gain).coerceIn(-1f, 1f)
        return out
    }

    // Slower by simple resampling (the pitch also gets lower). Experimental.
    private fun slower(x: FloatArray, factor: Float): FloatArray {
        val n = (x.size * factor).toInt().coerceAtLeast(1)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val pos = i / factor
            val i0 = pos.toInt().coerceAtMost(x.lastIndex)
            val frac = pos - i0
            val a = x[i0]
            val b = x[(i0 + 1).coerceAtMost(x.lastIndex)]
            out[i] = a + (b - a) * frac
        }
        return out
    }

    private fun transcribe(context: Context, pieces: List<FloatArray>): List<List<CaptionWord>> {
        val dir = SherpaBengaliModel.directory(context)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, "encoder.onnx").absolutePath,
                    decoder = File(dir, "decoder.onnx").absolutePath,
                    joiner = File(dir, "joiner.onnx").absolutePath
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                numThreads = threads,
                provider = "cpu",
                modelType = "zipformer2"
            ),
            enableEndpoint = false,
            decodingMethod = "greedy_search"
        )
        val recognizer = try {
            OnlineRecognizer(config = config)
        } catch (e: Throwable) {
            throw AsrException("The Bengali engine could not start: ${e.message ?: e.javaClass.simpleName}")
        }
        val out = ArrayList<List<CaptionWord>>()
        try {
            for ((index, samples) in pieces.withIndex()) {
                if (cancelled) throw AsrException("Cancelled.")
                val stream = recognizer.createStream()
                var words: List<CaptionWord> = emptyList()
                try {
                    val chunk = 3200
                    var pos = 0
                    while (pos < samples.size) {
                        val end = minOf(pos + chunk, samples.size)
                        stream.acceptWaveform(samples.copyOfRange(pos, end), AudioDecoder16k.RATE)
                        while (recognizer.isReady(stream)) recognizer.decode(stream)
                        pos = end
                    }
                    stream.acceptWaveform(FloatArray(10560), AudioDecoder16k.RATE)
                    stream.inputFinished()
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    val result = recognizer.getResult(stream)
                    if (result.tokens.isNotEmpty() && result.tokens.size == result.timestamps.size) {
                        words = tokensToWords(result.tokens, result.timestamps)
                    }
                } finally {
                    stream.release()
                }
                out.add(words)
                progress = ((index + 1) * 100) / pieces.size
            }
        } finally {
            recognizer.release()
        }
        return out
    }

    // Same idea as in SherpaAsr: a piece that starts with the mark "▁" begins a new word.
    private fun tokensToWords(tokens: Array<String>, times: FloatArray): List<CaptionWord> {
        val mark = '\u2581'
        val hasMark = tokens.any { it.startsWith(mark) }
        val hasSpace = tokens.any { it.startsWith(" ") }
        if (!hasMark && !hasSpace) return emptyList()
        val texts = ArrayList<StringBuilder>()
        val starts = ArrayList<Long>()
        for (i in tokens.indices) {
            val raw = tokens[i]
            val startsWord = if (hasMark) raw.startsWith(mark) else raw.startsWith(" ")
            val piece = raw.trimStart(mark, ' ')
            if (texts.isEmpty() || startsWord) {
                texts.add(StringBuilder())
                starts.add((times[i] * 1000f).toLong())
            }
            texts.last().append(piece)
        }
        val words = ArrayList<CaptionWord>()
        for (i in texts.indices) {
            if (texts[i].isEmpty()) continue
            val s = starts[i]
            val e = if (i + 1 < starts.size) starts[i + 1] else s + 400L
            words.add(CaptionWord(texts[i].toString(), s, maxOf(e, s + 40L)))
        }
        return words
    }
}

// Adds one recovered word into the captions (Undo works). Returns an error text or null.
private fun insertRecoveredWord(text: String, startAbsMs: Long): String? {
    val cues = ImportedCaptionStore.state.cues
    val clean = CaptionFileParser.cleanText(text)
    if (clean.isEmpty() || clean.contains(' ')) return "This word cannot be added."
    val containing = cues.firstOrNull { startAbsMs >= it.startMs && startAbsMs < it.endMs }
    val updated: List<CaptionCue>
    if (containing != null) {
        if (containing.words.isEmpty()) {
            return "That caption has no word times (it was edited), so the word cannot be placed exactly."
        }
        if (containing.words.any { abs(it.startMs - startAbsMs) < 150L && it.text == clean }) {
            return "This word is already there."
        }
        val sortedWords = containing.words.sortedBy { it.startMs }
        val next = sortedWords.firstOrNull { it.startMs > startAbsMs }
        val limit = if (next != null) next.startMs else containing.endMs
        val endMs = minOf(startAbsMs + 450L, limit).coerceAtLeast(startAbsMs + 40L)
        val all = (sortedWords + CaptionWord(clean, startAbsMs, endMs)).sortedBy { it.startMs }
        val newCue = CaptionCue(
            containing.id,
            containing.startMs,
            maxOf(containing.endMs, endMs),
            all.joinToString(" ") { it.text },
            all
        )
        updated = cues.map { if (it.id == containing.id) newCue else it }
    } else {
        val id = (cues.maxOfOrNull { it.id } ?: 0L) + 1L
        val nextCue = cues.firstOrNull { it.startMs > startAbsMs }
        val limit = nextCue?.startMs ?: (startAbsMs + 450L)
        val endMs = minOf(startAbsMs + 450L, limit).coerceAtLeast(startAbsMs + 40L)
        updated = cues + CaptionCue(id, startAbsMs, endMs, clean, listOf(CaptionWord(clean, startAbsMs, endMs)))
    }
    CaptionTextEdit.commit(updated)
    return null
}

private val WrBlue = Color(0xFF2D8CFF)
private val WrCard = Color(0xFF0F2F70)
private val WrDark = Color(0xFF0A1A44)
private val WrOk = Color(0xFF6BE3A0)
private val WrWarn = Color(0xFFFFC857)
private val WrSoft = Color(0xFFB8D4FF)

private fun wrClock(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    val minutes = total / 60_000L
    val seconds = (total / 1000L) % 60L
    val tenth = (total % 1000L) / 100L
    return "$minutes:" + seconds.toString().padStart(2, '0') + "." + tenth
}

@Composable
fun WordRecoveryPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audios = ProjectStore.audios
    val cues = ImportedCaptionStore.state.cues
    if (cues.isEmpty() || audios.isEmpty()) return

    DisposableEffect(Unit) {
        onDispose { HolePlayer.stop() }
    }

    var audioIndex by remember { mutableStateOf(0) }
    var working by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf(0) }
    var seconds by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<RecoveryResult?>(null) }
    var added by remember { mutableStateOf<Set<String>>(emptySet()) }

    val safeIndex = audioIndex.coerceIn(0, audios.size - 1)
    val audio = audios[safeIndex]
    val offset = audios.take(safeIndex).sumOf { it.durationMs }

    fun runRecovery() {
        HolePlayer.stop()
        message = null
        isError = false
        result = null
        added = emptySet()
        working = true
        percent = 0
        seconds = 0
        val snapshot = ImportedCaptionStore.state.cues
        scope.launch {
            val ticker = launch {
                while (true) {
                    delay(1000)
                    seconds += 1
                    percent = WordRecovery.progress
                }
            }
            try {
                val out = withContext(Dispatchers.Default) {
                    AudioDecoder16k.cancelled = false
                    val samples = AudioDecoder16k.decode(context, audio.uri)
                    WordRecovery.run(context, samples, offset, snapshot)
                }
                result = out
                message = "Checked ${out.holeCount} suspected holes in ${out.tookMs / 1000} s. " +
                    "${out.candidates.size} possible new words found."
                isError = false
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: OutOfMemoryError) {
                message = "The phone ran out of memory. Try a shorter audio."
                isError = true
            } catch (e: Exception) {
                message = "Something went wrong: ${e.message}"
                isError = true
            } finally {
                ticker.cancel()
                working = false
            }
        }
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(WrDark)
            .border(1.dp, WrBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Recover missed words (experiment)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Listens again around every suspected hole (as it is, louder, and slower) and suggests words that are missing. " +
                "It may find nothing, and a suggested word can be wrong. Nothing is added unless you tap Add.",
            color = WrSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        if (audios.size > 1) {
            audios.forEachIndexed { index, a ->
                WrChip(
                    text = "${index + 1}. ${a.name}",
                    selected = index == safeIndex,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    onClick = { audioIndex = index }
                )
            }
        } else {
            Text(
                text = "Audio: ${audio.name}",
                color = WrSoft,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        if (working) {
            Text(text = "Listening again… $percent% • $seconds s", color = Color.White, fontSize = 12.sp)
            Spacer(modifier = Modifier.height(6.dp))
            WrChip(
                text = "Cancel",
                modifier = Modifier.fillMaxWidth(),
                onClick = { WordRecovery.cancelled = true }
            )
        } else {
            WrChip(
                text = "Find missed words",
                selected = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = { runRecovery() }
            )
        }

        val text = message
        if (text != null) {
            Text(
                text = (if (isError) "⚠ " else "✅ ") + text,
                color = if (isError) WrWarn else WrOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        val r = result
        if (r != null && r.candidates.isNotEmpty()) {
            Text(
                text = "Possible missed words. Tap ▶ to hear the place, then Add only if you hear the word. " +
                    "\"votes\" = in how many of the 3 ways the same word was found (more is a little more trustworthy, not proof). " +
                    "Words listed at almost the same time are different spellings of ONE word: add only the right one.",
                color = WrSoft,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
            r.candidates.forEach { c ->
                val key = "${c.text}@${c.startMs}"
                val done = key in added
                val sameSpot = !done && added.any { k ->
                    val t = k.substringAfterLast('@').toLongOrNull()
                    t != null && abs(t - c.startMs) < 500L
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    WrChip(
                        text = "▶",
                        modifier = Modifier.width(52.dp),
                        onClick = {
                            val error = HolePlayer.play(context, audio.uri, c.startMs - 1000L, c.startMs + 1500L)
                            if (error != null) {
                                message = error
                                isError = true
                            }
                        }
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = c.text, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(
                            text = "at ${wrClock(c.startMs)} • votes ${c.votes}/3 (${c.variants})",
                            color = WrSoft,
                            fontSize = 11.sp
                        )
                        if (sameSpot) {
                            Text(
                                text = "Same place as a word you added",
                                color = WrWarn,
                                fontSize = 11.sp
                            )
                        }
                    }
                    WrChip(
                        text = if (done) "Added ✓" else if (sameSpot) "Skip" else "Add",
                        selected = !done && !sameSpot,
                        modifier = Modifier.width(84.dp),
                        onClick = {
                            if (!done && !sameSpot) {
                                val error = insertRecoveredWord(c.text, c.startMs + offset)
                                if (error == null) {
                                    added = added + key
                                    message = "Word added. You can use Undo in \"Edit captions\"."
                                    isError = false
                                } else {
                                    message = error
                                    isError = true
                                }
                            }
                        }
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            WrChip(
                text = "■ Stop sound",
                modifier = Modifier.fillMaxWidth(),
                onClick = { HolePlayer.stop() }
            )
            Text(
                text = "An added word gets an estimated end time (not measured).",
                color = WrWarn,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
    }
}

@Composable
private fun WrChip(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    val chipShape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(chipShape)
            .background(if (selected) WrBlue else WrCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else WrBlue.copy(alpha = 0.6f),
                chipShape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}
