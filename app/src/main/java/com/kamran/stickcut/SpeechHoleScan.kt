package com.kamran.stickcut

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.log10
import kotlin.math.sqrt

// ---------------------------------------------------------------------------
// Step 98: "Speech hole" scan. It only MEASURES. It does not change any caption.
// A speech hole is a SUSPICION (loud-enough audio with no recognised word), not proof.
// The speech detector here is a simple LOUDNESS detector (not Silero), its limits are
// not calibrated, and the word lengths used for coverage are rough estimates.
// Step 98-b: HolePlayer plays a short part of the audio so the user can check a hole.
// ---------------------------------------------------------------------------

class SpeechHole(val startMs: Long, val endMs: Long) {
    val lengthMs: Long get() = endMs - startMs
}

class HoleReport(
    val audioMs: Long,
    val voicedMs: Long,
    val uncoveredMs: Long,
    val holes: List<SpeechHole>,
    val wordCount: Int,
    val lineOnlyCues: Int,
    val noiseDb: Float,
    val thresholdDb: Float
) {
    val unresolvedMs: Long get() = holes.sumOf { it.lengthMs }
    val coveragePercent: Int
        get() = if (voicedMs <= 0L) 0 else (((voicedMs - uncoveredMs) * 100L) / voicedMs).toInt()
}

// Plays a short part of an audio file. Only one sound at a time.
object HolePlayer {
    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var stopper: Runnable? = null

    fun stop() {
        stopper?.let { handler.removeCallbacks(it) }
        stopper = null
        val p = player
        player = null
        if (p != null) {
            try {
                p.setOnPreparedListener(null)
                p.setOnSeekCompleteListener(null)
                p.setOnCompletionListener(null)
                p.setOnErrorListener(null)
                p.release()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    // Returns null when the sound started, or a short error text.
    fun play(context: Context, uri: Uri, fromMs: Long, toMs: Long): String? {
        stop()
        return try {
            val length = (toMs - fromMs).coerceAtLeast(300L)
            val p = MediaPlayer()
            player = p
            p.setDataSource(context, uri)
            p.setOnErrorListener { _, _, _ ->
                stop()
                true
            }
            p.setOnCompletionListener { stop() }
            p.setOnSeekCompleteListener { mp ->
                mp.start()
                val r = Runnable { stop() }
                stopper = r
                handler.postDelayed(r, length)
            }
            p.setOnPreparedListener { mp ->
                mp.seekTo(fromMs.coerceAtLeast(0L).toInt())
            }
            p.prepareAsync()
            null
        } catch (e: Exception) {
            stop()
            "The audio could not be played: ${e.message ?: e.javaClass.simpleName}"
        }
    }
}

object SpeechHoleScan {

    private const val FRAME = 320 // 20 ms at 16 kHz
    private const val FRAME_MS = 20L
    private const val MERGE_GAP_FRAMES = 8 // 160 ms
    private const val MIN_VOICED_FRAMES = 6 // 120 ms
    const val MIN_HOLE_MS = 300L

    // A word is assumed to cover this much time from its start (rough, NOT measured):
    // 200 ms + 70 ms per letter, between 250 ms and 1200 ms, and never longer than the
    // end time the model gave. Padding is added on both sides.
    private const val WORD_BASE_MS = 200L
    private const val WORD_PER_LETTER_MS = 70L
    private const val WORD_MIN_MS = 250L
    private const val WORD_MAX_MS = 1200L
    private const val PAD_MS = 120L

    // Blocking. Call it away from the main thread.
    fun scan(
        samples: FloatArray,
        captionOffsetMs: Long,
        marginDb: Float,
        cues: List<CaptionCue>
    ): HoleReport {
        val rate = AudioDecoder16k.RATE
        val audioMs = samples.size * 1000L / rate
        val frames = samples.size / FRAME
        if (frames < 10) throw AsrException("The audio is too short to check.")

        val db = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0.0
            val base = f * FRAME
            for (i in 0 until FRAME) {
                val v = samples[base + i].toDouble()
                sum += v * v
            }
            val rms = sqrt(sum / FRAME).toFloat()
            db[f] = 20f * log10(rms.coerceAtLeast(0.00001f))
        }
        val sorted = db.copyOf()
        sorted.sort()
        val noise = sorted[(frames * 0.10f).toInt().coerceIn(0, frames - 1)]
        val threshold = maxOf(noise + marginDb, -60f)

        // Loud frames -> regions (short gaps joined, very short regions dropped).
        val regions = ArrayList<LongArray>()
        var start = -1
        var lastLoud = -1
        for (f in 0 until frames) {
            if (db[f] >= threshold) {
                if (start < 0) {
                    start = f
                } else if (f - lastLoud > MERGE_GAP_FRAMES) {
                    if (lastLoud - start + 1 >= MIN_VOICED_FRAMES) {
                        regions.add(longArrayOf(start * FRAME_MS, (lastLoud + 1) * FRAME_MS))
                    }
                    start = f
                }
                lastLoud = f
            }
        }
        if (start >= 0 && lastLoud - start + 1 >= MIN_VOICED_FRAMES) {
            regions.add(longArrayOf(start * FRAME_MS, (lastLoud + 1) * FRAME_MS))
        }

        // Time ranges that the captions cover.
        val raw = ArrayList<LongArray>()
        var wordCount = 0
        var lineOnly = 0
        for (cue in cues) {
            if (cue.words.isNotEmpty()) {
                for (w in cue.words) {
                    wordCount += 1
                    val estimate = (WORD_BASE_MS + WORD_PER_LETTER_MS * w.text.length)
                        .coerceIn(WORD_MIN_MS, WORD_MAX_MS)
                    val given = (w.endMs - w.startMs).coerceAtLeast(1L)
                    val length = minOf(estimate, given)
                    val s = w.startMs - captionOffsetMs - PAD_MS
                    val e = w.startMs - captionOffsetMs + length + PAD_MS
                    raw.add(longArrayOf(s, e))
                }
            } else {
                lineOnly += 1
                raw.add(longArrayOf(cue.startMs - captionOffsetMs, cue.endMs - captionOffsetMs))
            }
        }
        raw.sortBy { it[0] }
        val covered = ArrayList<LongArray>()
        for (r in raw) {
            val last = covered.lastOrNull()
            if (last != null && r[0] <= last[1]) {
                if (r[1] > last[1]) last[1] = r[1]
            } else {
                covered.add(longArrayOf(r[0], r[1]))
            }
        }

        var voiced = 0L
        var uncovered = 0L
        val holes = ArrayList<SpeechHole>()
        for (region in regions) {
            voiced += region[1] - region[0]
            var cursor = region[0]
            for (c in covered) {
                if (c[1] <= cursor) continue
                if (c[0] >= region[1]) break
                if (c[0] > cursor) {
                    val gap = minOf(c[0], region[1]) - cursor
                    uncovered += gap
                    if (gap >= MIN_HOLE_MS) holes.add(SpeechHole(cursor, cursor + gap))
                }
                cursor = maxOf(cursor, c[1])
                if (cursor >= region[1]) break
            }
            if (cursor < region[1]) {
                val gap = region[1] - cursor
                uncovered += gap
                if (gap >= MIN_HOLE_MS) holes.add(SpeechHole(cursor, region[1]))
            }
        }

        return HoleReport(
            audioMs = audioMs,
            voicedMs = voiced,
            uncoveredMs = uncovered,
            holes = holes,
            wordCount = wordCount,
            lineOnlyCues = lineOnly,
            noiseDb = noise,
            thresholdDb = threshold
        )
    }
}

private val ShBlue = Color(0xFF2D8CFF)
private val ShCard = Color(0xFF0F2F70)
private val ShDark = Color(0xFF0A1A44)
private val ShOk = Color(0xFF6BE3A0)
private val ShWarn = Color(0xFFFFC857)
private val ShSoft = Color(0xFFB8D4FF)

private fun shClock(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    val minutes = total / 60_000L
    val seconds = (total / 1000L) % 60L
    val tenth = (total % 1000L) / 100L
    return "$minutes:" + seconds.toString().padStart(2, '0') + "." + tenth
}

@Composable
fun SpeechHolePanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audios = ProjectStore.audios
    val cues = ImportedCaptionStore.state.cues
    if (cues.isEmpty() || audios.isEmpty()) return

    DisposableEffect(Unit) {
        onDispose { HolePlayer.stop() }
    }

    var audioIndex by remember { mutableStateOf(0) }
    var level by remember { mutableStateOf(1) } // 0 sensitive, 1 normal, 2 strict
    var working by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<HoleReport?>(null) }

    val safeIndex = audioIndex.coerceIn(0, audios.size - 1)
    val audio = audios[safeIndex]
    val margins = floatArrayOf(7f, 10f, 14f)
    val names = listOf("Sensitive", "Normal", "Strict")

    fun runScan() {
        HolePlayer.stop()
        message = null
        isError = false
        report = null
        working = true
        val offset = audios.take(safeIndex).sumOf { it.durationMs }
        val snapshot = ImportedCaptionStore.state.cues
        scope.launch {
            try {
                val out = withContext(Dispatchers.Default) {
                    AudioDecoder16k.cancelled = false
                    val samples = AudioDecoder16k.decode(context, audio.uri)
                    SpeechHoleScan.scan(samples, offset, margins[level], snapshot)
                }
                report = out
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
            .background(ShDark)
            .border(1.dp, ShBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Missed speech check",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Finds places where the audio is loud (maybe speech) but the captions have no word. It only measures, it changes nothing. A hole is a suspicion, not proof.",
            color = ShSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        if (audios.size > 1) {
            Text(
                text = "Audio",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 8.dp)
            )
            audios.forEachIndexed { index, a ->
                ShChip(
                    text = "${index + 1}. ${a.name}",
                    selected = index == safeIndex,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    onClick = { audioIndex = index }
                )
            }
        } else {
            Text(
                text = "Audio: ${audio.name}",
                color = ShSoft,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        Text(
            text = "Loudness limit",
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 8.dp)
        )
        Row(
            modifier = Modifier.padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            names.forEachIndexed { i, name ->
                ShChip(
                    text = name,
                    selected = level == i,
                    modifier = Modifier.weight(1f),
                    onClick = { level = i }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
        if (working) {
            Text(text = "Checking the audio…", color = Color.White, fontSize = 12.sp)
        } else {
            ShChip(
                text = "🔍 Check for missed speech",
                selected = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = { runScan() }
            )
        }

        val text = message
        if (text != null) {
            Text(
                text = (if (isError) "⚠ " else "✅ ") + text,
                color = if (isError) ShWarn else ShOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        val r = report
        if (r != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(text = "Result", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Text(text = "Audio length: ${shClock(r.audioMs)}", color = ShSoft, fontSize = 12.sp)
            Text(text = "Loud (maybe speech) time: ${shClock(r.voicedMs)}", color = ShSoft, fontSize = 12.sp)
            Text(
                text = "Loud time without a word: ${shClock(r.uncoveredMs)}",
                color = ShSoft,
                fontSize = 12.sp
            )
            Text(
                text = "Coverage estimate: ${r.coveragePercent}%",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Suspected holes (${SpeechHoleScan.MIN_HOLE_MS} ms or longer): ${r.holes.size}, together ${shClock(r.unresolvedMs)}",
                color = if (r.holes.isEmpty()) ShOk else ShWarn,
                fontSize = 12.sp
            )
            Text(
                text = "Words used: ${r.wordCount}. Captions with only a line time (no word times): ${r.lineOnlyCues}.",
                color = ShSoft,
                fontSize = 11.sp
            )
            Text(
                text = "How it is calculated: coverage = (loud time - loud time without a word) / loud time. " +
                    "Noise level ${r.noiseDb.toInt()} dB, loudness limit ${r.thresholdDb.toInt()} dB. " +
                    "This is a rough estimate, NOT word accuracy. Music, noise or breathing counts as loud, " +
                    "and the length of every word is estimated, so some holes will be false alarms.",
                color = ShWarn,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp)
            )

            if (r.holes.isNotEmpty()) {
                Text(
                    text = "First suspected holes. Tap ▶ to hear that place (0.5 s before and after):",
                    color = ShSoft,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
                r.holes.take(20).forEachIndexed { i, h ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ShChip(
                            text = "▶",
                            modifier = Modifier.width(56.dp),
                            onClick = {
                                val error = HolePlayer.play(
                                    context,
                                    audio.uri,
                                    h.startMs - 500L,
                                    h.endMs + 500L
                                )
                                if (error != null) {
                                    message = error
                                    isError = true
                                } else {
                                    message = null
                                }
                            }
                        )
                        Text(
                            text = "${i + 1}. ${shClock(h.startMs)} → ${shClock(h.endMs)}  (${h.lengthMs} ms)",
                            color = Color.White,
                            fontSize = 12.sp,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                if (r.holes.size > 20) {
                    Text(
                        text = "…and ${r.holes.size - 20} more.",
                        color = ShSoft,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                ShChip(
                    text = "■ Stop sound",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { HolePlayer.stop() }
                )
            }
        }
    }
}

@Composable
private fun ShChip(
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
            .background(if (selected) ShBlue else ShCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else ShBlue.copy(alpha = 0.6f),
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
