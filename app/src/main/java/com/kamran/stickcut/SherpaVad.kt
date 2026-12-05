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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Steps 104/105/110: the Bengali Sherpa engine (the same model as SherpaBengali.kt) run on
// speech parts found by the Silero speech detector, with extra audio around each part.
// Step 110 adds, in ONE tap:
//   1) automatic search for missed words (only words found in 2 or 3 of the 3 listening
//      ways are added; one-vote words are not added),
//   2) optional script matching (spelling and missing words taken from the pasted script),
//   3) the captions are put in place automatically (the old ones can be restored).
// - Only the Bengali model is used, so Hindi letters cannot appear.
// - It can still miss or mis-hear words. Added words and script words not heard in the
//   audio have ESTIMATED times; all word end times are derived, not measured.
// - If the script is not the text of the audio, the result is wrong; the match percentage
//   is shown so this can be noticed.
// - The licence of the Bengali model has NOT been verified.
// ---------------------------------------------------------------------------

class SherpaVadResult(
    val words: List<CaptionWord>,
    val segmentCount: Int,
    val audioMs: Long,
    val tookMs: Long,
    val report: HoleReport,
    val autoAdded: Int,
    val autoNote: String?,
    val scriptReport: ScriptReport?
)

object SherpaVadAsr {
    private const val VAD_THRESHOLD = 0.4f
    private const val VAD_MIN_SILENCE = 0.2f
    private const val VAD_MIN_SPEECH = 0.1f
    private const val VAD_MAX_SPEECH = 15f
    private const val PAD_BEFORE = 4800 // 0.3 s
    private const val PAD_AFTER = 6400 // 0.4 s
    private const val TAIL_SILENCE = 10560 // lets the last word finish

    @Volatile
    var cancelled = false

    @Volatile
    var progress = 0

    @Volatile
    var segments = 0

    fun cancel() {
        cancelled = true
        AudioDecoder16k.cancelled = true
        WordRecovery.cancelled = true
    }

    // limitSeconds = 0 means the whole audio. Blocking. Call it away from the main thread.
    fun run(
        context: Context,
        uri: android.net.Uri,
        limitSeconds: Int,
        autoRecover: Boolean,
        script: String,
        onStage: (String) -> Unit
    ): SherpaVadResult {
        val started = System.currentTimeMillis()
        cancelled = false
        progress = 0
        segments = 0
        if (!SherpaBengaliModel.isInstalled(context)) throw AsrException("The Bengali model is not downloaded yet.")
        if (!EngineLabFiles.vadInstalled(context)) throw AsrException("The speech detector file is not downloaded yet.")

        val scriptWords = if (script.isBlank()) emptyList() else ScriptAlign.parseScript(script)
        if (script.isNotBlank() && scriptWords.size < 5) {
            throw AsrException("The script is too short (fewer than 5 words). Paste the whole script or clear it.")
        }
        if (scriptWords.isNotEmpty() && limitSeconds > 0) {
            throw AsrException("With a script, please choose \"Whole audio\" (or clear the script).")
        }

        onStage("Reading and converting the audio…")
        AudioDecoder16k.cancelled = false
        val all = AudioDecoder16k.decode(context, uri)
        val limit = if (limitSeconds > 0) minOf(all.size, limitSeconds * AudioDecoder16k.RATE) else all.size
        val samples = if (limit == all.size) all else all.copyOf(limit)
        if (samples.size < AudioDecoder16k.RATE / 2) throw AsrException("The audio is too short.")
        val audioMs = samples.size * 1000L / AudioDecoder16k.RATE
        if (cancelled) throw AsrException("Cancelled.")

        onStage("Loading the engines…")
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
        val vad = try {
            Vad(
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = EngineLabFiles.vadFile(context).absolutePath,
                        threshold = VAD_THRESHOLD,
                        minSilenceDuration = VAD_MIN_SILENCE,
                        minSpeechDuration = VAD_MIN_SPEECH,
                        windowSize = 512,
                        maxSpeechDuration = VAD_MAX_SPEECH
                    ),
                    sampleRate = 16000,
                    numThreads = 1,
                    provider = "cpu",
                    debug = false
                )
            )
        } catch (e: Throwable) {
            recognizer.release()
            throw AsrException("The speech detector could not start: ${e.message ?: e.javaClass.simpleName}")
        }

        val words = ArrayList<CaptionWord>()
        var prevCoreEndMs = 0L
        try {
            fun handle(seg: SpeechSegment) {
                val rate = AudioDecoder16k.RATE
                val segStart = seg.start.toInt().coerceIn(0, samples.size)
                val segEnd = (segStart + seg.samples.size).coerceAtMost(samples.size)
                val a = (segStart - PAD_BEFORE).coerceAtLeast(0)
                val b = (segEnd + PAD_AFTER).coerceAtMost(samples.size)
                if (b - a < rate / 20) return
                val chunk = samples.copyOfRange(a, b)
                val stream = recognizer.createStream()
                val tokens: Array<String>
                val times: FloatArray
                try {
                    stream.acceptWaveform(chunk, rate)
                    stream.acceptWaveform(FloatArray(TAIL_SILENCE), rate)
                    stream.inputFinished()
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    val result = recognizer.getResult(stream)
                    tokens = result.tokens
                    times = result.timestamps
                } finally {
                    stream.release()
                }
                segments += 1
                if (tokens.isEmpty() || times.size != tokens.size) return
                val offsetMs = a * 1000L / rate
                val coreEndMs = segEnd * 1000L / rate
                for (w in svWords(tokens, times, offsetMs)) {
                    val last = words.lastOrNull()
                    if (w.startMs < prevCoreEndMs) continue
                    if (last != null && last.text == w.text && abs(w.startMs - last.startMs) < 500L) continue
                    val start = if (last != null) maxOf(w.startMs, last.startMs) else w.startMs
                    words.add(CaptionWord(w.text, start, maxOf(w.endMs, start + 40L)))
                }
                prevCoreEndMs = maxOf(prevCoreEndMs, coreEndMs)
            }

            onStage("Listening…")
            val window = 512
            var pos = 0
            while (pos < samples.size) {
                if (cancelled) throw AsrException("Cancelled.")
                val end = minOf(pos + window, samples.size)
                vad.acceptWaveform(samples.copyOfRange(pos, end))
                while (!vad.empty()) {
                    val seg = vad.front()
                    vad.pop()
                    handle(seg)
                }
                pos = end
                progress = (pos.toLong() * 100L / samples.size).toInt()
            }
            vad.flush()
            while (!vad.empty()) {
                if (cancelled) throw AsrException("Cancelled.")
                val seg = vad.front()
                vad.pop()
                handle(seg)
            }
        } finally {
            vad.release()
            recognizer.release()
        }

        if (words.isEmpty()) throw AsrException("No speech was recognised in this audio.")

        var autoAdded = 0
        var autoNote: String? = null
        if (autoRecover) {
            onStage("Looking for missed words…")
            try {
                autoAdded = recoverInto(context, samples, words)
            } catch (e: AsrException) {
                if (cancelled || e.message == "Cancelled.") throw e
                autoNote = e.message
            } catch (e: Exception) {
                autoNote = e.message ?: e.javaClass.simpleName
            }
        }
        if (cancelled) throw AsrException("Cancelled.")

        val cue = CaptionCue(
            1L,
            words.first().startMs,
            words.last().endMs,
            words.joinToString(" ") { it.text },
            ArrayList(words)
        )
        val report = SpeechHoleScan.scan(samples, 0L, 7f, listOf(cue))

        var finalWords: List<CaptionWord> = words
        var scriptReport: ScriptReport? = null
        if (scriptWords.isNotEmpty()) {
            onStage("Matching the script…")
            val aligned = ScriptAlign.align(words, scriptWords)
            finalWords = aligned.words
            scriptReport = aligned.report
        }

        return SherpaVadResult(
            words = finalWords,
            segmentCount = segments,
            audioMs = audioMs,
            tookMs = System.currentTimeMillis() - started,
            report = report,
            autoAdded = autoAdded,
            autoNote = autoNote,
            scriptReport = scriptReport
        )
    }

    // Looks again around the suspected holes and adds the best word of each spot, but only
    // when it was found in at least 2 of the 3 listening ways. Returns how many were added.
    private fun recoverInto(context: Context, samples: FloatArray, words: ArrayList<CaptionWord>): Int {
        val cue = CaptionCue(
            1L,
            words.first().startMs,
            words.last().endMs,
            words.joinToString(" ") { it.text },
            ArrayList(words)
        )
        val res = WordRecovery.run(context, samples, 0L, listOf(cue))
        if (res.candidates.isEmpty()) return 0
        val sorted = res.candidates.sortedBy { it.startMs }
        val picked = ArrayList<RecoveryCandidate>()
        var i = 0
        while (i < sorted.size) {
            var best = sorted[i]
            var j = i + 1
            while (j < sorted.size && sorted[j].startMs - sorted[i].startMs < 500L) {
                if (sorted[j].votes > best.votes) best = sorted[j]
                j += 1
            }
            if (best.votes >= 2) picked.add(best)
            i = j
        }
        var added = 0
        for (c in picked) {
            val clean = c.text.trim()
            if (clean.isEmpty() || clean.contains(' ')) continue
            if (words.any { abs(it.startMs - c.startMs) < 150L && it.text == clean }) continue
            val next = words.filter { it.startMs > c.startMs }.minByOrNull { it.startMs }
            val limitMs = next?.startMs ?: (c.startMs + 450L)
            val end = minOf(c.startMs + 450L, limitMs).coerceAtLeast(c.startMs + 40L)
            words.add(CaptionWord(clean, c.startMs, end))
            added += 1
        }
        words.sortBy { it.startMs }
        return added
    }
}

// Word pieces start with "▁" (U+2581). Start time = time of the first piece (+ offset).
// The end of a word is DERIVED (start of the next word, at most 1.5 s).
private fun svWords(tokens: Array<String>, times: FloatArray, offsetMs: Long): List<CaptionWord> {
    val mark = '\u2581'
    val hasMark = tokens.any { it.startsWith(mark) }
    val hasSpace = tokens.any { it.startsWith(" ") }
    if (!hasMark && !hasSpace) return emptyList()
    val starts = ArrayList<Float>()
    val texts = ArrayList<StringBuilder>()
    for (i in tokens.indices) {
        val raw = tokens[i]
        val startsWord = if (hasMark) raw.startsWith(mark) else raw.startsWith(" ")
        val piece = raw.trimStart(mark, ' ')
        if (texts.isEmpty() || startsWord) {
            starts.add(times[i])
            texts.add(StringBuilder())
        }
        texts[texts.size - 1].append(piece)
    }
    val out = ArrayList<CaptionWord>()
    val keep = texts.indices.filter { texts[it].isNotEmpty() }
    var prevStart = 0L
    for ((n, idx) in keep.withIndex()) {
        val start = (offsetMs + (starts[idx] * 1000f).toLong()).coerceAtLeast(prevStart)
        val nextStart = if (n + 1 < keep.size) {
            offsetMs + (starts[keep[n + 1]] * 1000f).toLong()
        } else {
            start + 400L
        }
        val end = nextStart.coerceIn(start + 40L, start + 1500L)
        out.add(CaptionWord(texts[idx].toString(), start, end))
        prevStart = start
    }
    return out
}

private val SvBlue = Color(0xFF2D8CFF)
private val SvCard = Color(0xFF0F2F70)
private val SvDark = Color(0xFF0A1A44)
private val SvOk = Color(0xFF6BE3A0)
private val SvWarn = Color(0xFFFFC857)
private val SvSoft = Color(0xFFB8D4FF)

private fun svClock(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    val minutes = total / 60_000L
    val seconds = (total / 1000L) % 60L
    val tenth = (total % 1000L) / 100L
    return "$minutes:" + seconds.toString().padStart(2, '0') + "." + tenth
}

@Composable
private fun svFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    cursorColor = Color.White,
    focusedBorderColor = SvBlue,
    unfocusedBorderColor = SvBlue.copy(alpha = 0.5f),
    focusedLabelColor = SvSoft,
    unfocusedLabelColor = SvSoft
)

@Composable
fun SherpaVadPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audios = ProjectStore.audios

    var refresh by remember { mutableStateOf(0) }
    val modelOk = remember(refresh) { SherpaBengaliModel.isInstalled(context) }
    val vadOk = remember(refresh) { EngineLabFiles.vadInstalled(context) }

    var downloading by remember { mutableStateOf(false) }
    var audioIndex by remember { mutableStateOf(0) }
    var limitIndex by remember { mutableStateOf(2) }
    var autoRecover by remember { mutableStateOf(true) }
    var scriptText by remember { mutableStateOf(ScriptStore.load(context)) }
    var working by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf(0) }
    var seconds by remember { mutableStateOf(0) }
    var parts by remember { mutableStateOf(0) }
    var stage by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SherpaVadResult?>(null) }
    var currentCount by remember { mutableStateOf(0) }
    var backup by remember { mutableStateOf<List<CaptionCue>?>(null) }

    val scriptCount = remember(scriptText) { ScriptAlign.parseScript(scriptText).size }
    val safeIndex = if (audios.isEmpty()) 0 else audioIndex.coerceIn(0, audios.size - 1)
    val chosenAudio = audios.getOrNull(safeIndex)
    val limits = intArrayOf(60, 180, 0)
    val limitNames = listOf("First 1 min", "First 3 min", "Whole audio")

    fun startVadDownload() {
        message = null
        isError = false
        downloading = true
        stage = "Downloading the speech detector…"
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    EngineLabFiles.downloadVad(context, { stage = it }, { _, _ -> })
                }
                message = "Download finished."
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: Exception) {
                message = "Something went wrong: ${e.message}"
                isError = true
            } finally {
                downloading = false
                refresh += 1
            }
        }
    }

    // Puts the words in place as the captions. Returns an error text or null.
    fun applyCaptions(r: SherpaVadResult): String? {
        val offset = audios.take(safeIndex).sumOf { it.durationMs }
        val sb = StringBuilder()
        for (w in r.words) {
            sb.append(CaptionFileParser.formatTime(w.startMs + offset)).append(' ')
            sb.append(CaptionFileParser.formatTime(w.endMs + offset)).append(' ')
            sb.append(w.text).append('\n')
        }
        val parsed = CaptionFileParser.parse(sb.toString(), null)
        if (parsed.cues.isEmpty()) return "The words could not be turned into captions."
        val before = ImportedCaptionStore.state.cues
        if (before.isNotEmpty()) backup = before
        ImportedCaptionStore.load("Bengali auto captions", parsed.cues)
        ImportedCaptionNotes.format = parsed.format
        ImportedCaptionNotes.messages = parsed.errors
        ImportedCaptionMode.useStudio = true
        return null
    }

    fun startRun() {
        val audio = chosenAudio ?: return
        message = null
        isError = false
        result = null
        working = true
        stage = "Starting…"
        percent = 0
        seconds = 0
        parts = 0
        val limit = limits[limitIndex]
        val offset = audios.take(safeIndex).sumOf { it.durationMs }
        val script = scriptText
        val recover = autoRecover
        scope.launch {
            val ticker = launch {
                while (true) {
                    delay(1000)
                    seconds += 1
                    percent = SherpaVadAsr.progress
                    parts = SherpaVadAsr.segments
                }
            }
            try {
                val out = withContext(Dispatchers.Default) {
                    SherpaVadAsr.run(context, audio.uri, limit, recover, script) { stage = it }
                }
                currentCount = ImportedCaptionStore.state.cues.sumOf { cue ->
                    if (cue.words.isNotEmpty()) {
                        cue.words.count { it.startMs - offset in 0L..out.audioMs }
                    } else if (cue.startMs - offset in 0L..out.audioMs) {
                        cue.text.split(' ').count { it.isNotEmpty() }
                    } else {
                        0
                    }
                }
                val error = applyCaptions(out)
                result = out
                if (error == null) {
                    message = "Done in ${out.tookMs / 1000} s. ${ImportedCaptionStore.state.cues.size} captions are ready (see the preview above)."
                    isError = false
                } else {
                    message = error
                    isError = true
                }
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: OutOfMemoryError) {
                message = "The phone ran out of memory."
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
            .background(SvDark)
            .border(1.dp, SvBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Bengali auto captions (one tap)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Listens with the Bengali model on this phone (nothing is sent anywhere), looks for missed words by itself, " +
                "and, if you paste your script, uses the script's spelling. The captions are put in place automatically. It can still be wrong, so check.",
            color = SvSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        if (!modelOk) {
            Text(
                text = "⚠ Download the Bengali model in the box below first.",
                color = SvWarn,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        } else if (!vadOk) {
            if (downloading) {
                Text(text = stage, color = Color.White, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            } else {
                Text(
                    text = "Speech detector file: not installed (about 2 MB).",
                    color = SvWarn,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
                SvChip(
                    text = "Download the speech detector",
                    selected = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    onClick = { startVadDownload() }
                )
            }
        } else if (audios.isEmpty()) {
            Text(
                text = "No voiceover audio in this project yet.",
                color = SvWarn,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        } else {
            if (audios.size > 1) {
                audios.forEachIndexed { index, a ->
                    SvChip(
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
                    text = "Audio: ${audios[0].name}",
                    color = SvSoft,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            Row(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                limitNames.forEachIndexed { i, name ->
                    SvChip(
                        text = name,
                        selected = limitIndex == i,
                        modifier = Modifier.weight(1f),
                        onClick = { limitIndex = i }
                    )
                }
            }
            SvChip(
                text = "Auto-add missed words: " + (if (autoRecover) "ON" else "OFF"),
                selected = autoRecover,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                onClick = { autoRecover = !autoRecover }
            )

            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = scriptText,
                onValueChange = {
                    scriptText = it
                    ScriptStore.save(context, it)
                },
                label = { Text("Your script (optional, paste it here)") },
                minLines = 3,
                maxLines = 6,
                colors = svFieldColors(),
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = if (scriptText.isBlank()) {
                    "No script: the captions use what the engine heard."
                } else {
                    "Script: $scriptCount words found. The captions will use the script's spelling (needs \"Whole audio\"). Time stamps in the script are ignored."
                },
                color = SvSoft,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 4.dp)
            )
            if (scriptText.isNotBlank()) {
                SvChip(
                    text = "Clear the script",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    onClick = {
                        scriptText = ""
                        ScriptStore.save(context, "")
                    }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            if (working) {
                val listening = stage.startsWith("Listening")
                Text(
                    text = if (listening) "Listening… $percent% • $parts parts • $seconds s" else "$stage • $seconds s",
                    color = Color.White,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                SvChip(
                    text = "Cancel",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { SherpaVadAsr.cancel() }
                )
            } else {
                SvChip(
                    text = "▶ Make captions",
                    selected = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { startRun() }
                )
            }
        }

        val text = message
        if (text != null) {
            Text(
                text = (if (isError) "⚠ " else "✅ ") + text,
                color = if (isError) SvWarn else SvOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        val r = result
        if (r != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(text = "Result", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            val speed = if (r.audioMs > 0L) r.tookMs.toDouble() / r.audioMs.toDouble() else 0.0
            Text(
                text = "Audio: ${svClock(r.audioMs)}. Time taken: ${r.tookMs / 1000} s " +
                    "(${String.format(Locale.US, "%.2f", speed)} s per second of audio).",
                color = SvSoft,
                fontSize = 12.sp
            )
            Text(
                text = "Words in the captions: ${r.words.size} (speech parts: ${r.segmentCount}). " +
                    "Captions before this run had $currentCount words in the same time range.",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Missed words added by itself: ${r.autoAdded} (only words found in 2 or 3 of the 3 listening ways).",
                color = SvSoft,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
            val note = r.autoNote
            if (note != null) {
                Text(
                    text = "⚠ The search for missed words had a problem: $note",
                    color = SvWarn,
                    fontSize = 11.sp
                )
            }
            val sr = r.scriptReport
            if (sr != null) {
                Text(
                    text = "Script: ${sr.scriptWords} words. Matched with the voice: ${sr.matched} (${sr.matchedPercent}%). " +
                        "Placed by estimate: ${sr.estimated}. Heard words that are not in the script (left out): ${sr.droppedRecognised}.",
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
                if (sr.matchedPercent < 70) {
                    Text(
                        text = "⚠ Less than 70% matched. This may not be the script of this audio, or the voice differs a lot from it. Check the captions carefully.",
                        color = SvWarn,
                        fontSize = 11.sp
                    )
                }
            }
            Text(
                text = "Missed-speech check (heard words, before the script): coverage ${r.report.coveragePercent}%, " +
                    "${r.report.holes.size} suspected holes, together ${svClock(r.report.unresolvedMs)}. Rough estimate, not accuracy.",
                color = SvSoft,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
            Text(
                text = "Times of added words and of script words that were not heard are estimated. Word end times are derived, not measured.",
                color = SvWarn,
                fontSize = 11.sp
            )
        }

        val saved = backup
        if (saved != null) {
            Spacer(modifier = Modifier.height(8.dp))
            SvChip(
                text = "↩ Restore the previous captions",
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    ImportedCaptionStore.load("Restored captions", saved)
                    ImportedCaptionMode.useStudio = true
                    backup = null
                    message = "The previous captions are back."
                    isError = false
                }
            )
        }
    }
}

@Composable
private fun SvChip(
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
            .background(if (selected) SvBlue else SvCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else SvBlue.copy(alpha = 0.6f),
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
