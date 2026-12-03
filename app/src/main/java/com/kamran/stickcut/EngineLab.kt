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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Step 103: "Engine lab". A second, TEST engine next to the Bengali Sherpa engine:
//   Silero VAD (cuts the audio into speech parts) + Omnilingual ASR 300M CTC (int8).
// - Nothing here changes the existing engine or captions until the user taps
//   "Use as captions" (and a Restore button keeps the old captions).
// - Whether this model is good at Bengali is NOT verified. The lab exists to measure it.
// - The licenses of both files have NOT been verified. No checksums.
// - If the model gives token times, they are used ("model" times). Otherwise the time of
//   every word is ESTIMATED inside its speech part (shared by letters). The result shows
//   how many words have which kind of time.
// ---------------------------------------------------------------------------

private const val EMB = 1024L * 1024L

object EngineLabFiles {
    const val OMNI_NAME = "sherpa-onnx-omnilingual-asr-1600-languages-300M-ctc-int8-2025-11-12"
    private const val OMNI_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$OMNI_NAME.tar.bz2"
    private const val VAD_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"

    const val OMNI_APPROX = 340L * EMB
    const val OMNI_NEED = 900L * EMB
    const val VAD_APPROX = 2L * EMB
    private const val VAD_NEED = 30L * EMB

    private val OMNI_REQUIRED = listOf("model.int8.onnx", "tokens.txt")

    @Volatile
    private var cancelled = false

    @Volatile
    private var active: HttpURLConnection? = null

    fun root(context: Context): File {
        val dir = File(context.filesDir, "engine_lab")
        dir.mkdirs()
        return dir
    }

    fun omniDir(context: Context): File = File(root(context), OMNI_NAME)

    fun vadFile(context: Context): File = File(root(context), "silero_vad.onnx")

    fun omniInstalled(context: Context): Boolean {
        val dir = omniDir(context)
        return OMNI_REQUIRED.all { File(dir, it).let { f -> f.exists() && f.length() > 0L } }
    }

    fun vadInstalled(context: Context): Boolean {
        val f = vadFile(context)
        return f.exists() && f.length() > 100L * 1024L
    }

    fun deleteOmni(context: Context) {
        omniDir(context).deleteRecursively()
    }

    fun deleteVad(context: Context) {
        vadFile(context).delete()
    }

    fun freeBytes(context: Context): Long = root(context).usableSpace

    fun abort() {
        cancelled = true
        try {
            active?.disconnect()
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun fetch(
        urlText: String,
        target: File,
        approx: Long,
        onProgress: (Long, Long) -> Unit
    ) {
        val conn = URL(urlText).openConnection() as HttpURLConnection
        active = conn
        try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            val code = conn.responseCode
            if (code != 200) throw AsrException("The download server answered with error $code.")
            val declared = conn.contentLengthLong
            val total = if (declared > 0L) declared else approx
            var done = 0L
            var lastReport = 0L
            conn.inputStream.use { input ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (cancelled) throw AsrException("Cancelled.")
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        done += count
                        if (done - lastReport >= 512L * 1024L) {
                            lastReport = done
                            onProgress(done, total)
                        }
                    }
                }
            }
            onProgress(done, total)
            if (declared > 0L && done != declared) {
                throw AsrException("The download stopped early ($done of $declared bytes). Please try again.")
            }
        } finally {
            active = null
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private fun <T> guarded(block: () -> T): T {
        try {
            return block()
        } catch (e: AsrException) {
            throw e
        } catch (e: UnknownHostException) {
            throw AsrException("No internet connection (cannot reach github.com).")
        } catch (e: SecurityException) {
            throw AsrException("The app has no internet permission.")
        } catch (e: Exception) {
            if (cancelled) throw AsrException("Cancelled.")
            val message = e.message ?: e.javaClass.simpleName
            if (message.contains("No space", ignoreCase = true)) {
                throw AsrException("The phone ran out of storage during the download.")
            }
            throw AsrException("The download failed: $message")
        }
    }

    // Blocking. Call it away from the main thread.
    fun downloadVad(context: Context, onStage: (String) -> Unit, onProgress: (Long, Long) -> Unit) {
        val root = root(context)
        if (root.usableSpace < VAD_NEED) throw AsrException("Not enough storage for the speech detector file.")
        cancelled = false
        val part = File(root, "silero_vad.onnx.part")
        part.delete()
        try {
            guarded {
                onStage("Downloading…")
                fetch(VAD_URL, part, VAD_APPROX, onProgress)
                if (part.length() < 100L * 1024L) throw AsrException("The speech detector file looks too small.")
                vadFile(context).delete()
                if (!part.renameTo(vadFile(context))) throw AsrException("The file could not be saved.")
            }
        } finally {
            part.delete()
        }
    }

    // Blocking. Call it away from the main thread.
    fun downloadOmni(context: Context, onStage: (String) -> Unit, onProgress: (Long, Long) -> Unit) {
        val root = root(context)
        if (root.usableSpace < OMNI_NEED) {
            throw AsrException(
                "Not enough storage. About ${OMNI_NEED / EMB} MB is needed, but only ${root.usableSpace / EMB} MB is free."
            )
        }
        cancelled = false
        val part = File(context.cacheDir, "$OMNI_NAME.tar.bz2.part")
        part.delete()
        val tmp = File(root, "$OMNI_NAME.tmp")
        tmp.deleteRecursively()
        try {
            guarded {
                onStage("Downloading…")
                fetch(OMNI_URL, part, OMNI_APPROX, onProgress)
                onStage("Unpacking the model…")
                unpack(part, tmp)
                omniDir(context).deleteRecursively()
                if (!tmp.renameTo(omniDir(context))) throw AsrException("The model files could not be saved.")
            }
        } finally {
            part.delete()
            tmp.deleteRecursively()
        }
    }

    @Suppress("DEPRECATION")
    private fun unpack(archive: File, outDir: File) {
        outDir.mkdirs()
        FileInputStream(archive).use { fis ->
            BZip2CompressorInputStream(BufferedInputStream(fis, 256 * 1024)).use { bz ->
                TarArchiveInputStream(bz).use { tar ->
                    while (true) {
                        if (cancelled) throw AsrException("Cancelled.")
                        val entry = tar.nextTarEntry ?: break
                        if (entry.isDirectory) continue
                        val base = entry.name.substringAfterLast('/')
                        if (base !in OMNI_REQUIRED) continue
                        FileOutputStream(File(outDir, base)).use { out -> tar.copyTo(out) }
                    }
                }
            }
        }
        val missing = OMNI_REQUIRED.filter { !File(outDir, it).exists() }
        if (missing.isNotEmpty()) throw AsrException("The model package is missing: ${missing.joinToString(", ")}")
        if (File(outDir, "model.int8.onnx").length() < 50L * EMB) {
            throw AsrException("The model file looks too small. Please download again.")
        }
    }
}

class EngineLabResult(
    val words: List<CaptionWord>,
    val segmentCount: Int,
    val audioMs: Long,
    val tookMs: Long,
    val modelTimeWords: Int,
    val estimatedTimeWords: Int,
    val report: HoleReport
)

object EngineLab {

    // Settings for fast speech: a sensitive detector, short minimum speech and short pauses,
    // and extra audio around every part. These numbers are NOT calibrated yet.
    private const val VAD_THRESHOLD = 0.4f
    private const val VAD_MIN_SILENCE = 0.2f
    private const val VAD_MIN_SPEECH = 0.1f
    private const val VAD_MAX_SPEECH = 15f
    private const val PAD_SAMPLES = 2400 // 0.15 s

    @Volatile
    var cancelled = false

    @Volatile
    var progress = 0

    @Volatile
    var segments = 0

    fun cancel() {
        cancelled = true
        AudioDecoder16k.cancelled = true
    }

    // limitSeconds = 0 means the whole audio. Blocking. Call it away from the main thread.
    fun run(
        context: Context,
        uri: android.net.Uri,
        limitSeconds: Int,
        onStage: (String) -> Unit
    ): EngineLabResult {
        val started = System.currentTimeMillis()
        cancelled = false
        progress = 0
        segments = 0
        if (!EngineLabFiles.omniInstalled(context)) throw AsrException("The test model is not downloaded yet.")
        if (!EngineLabFiles.vadInstalled(context)) throw AsrException("The speech detector file is not downloaded yet.")

        onStage("Reading and converting the audio…")
        AudioDecoder16k.cancelled = false
        val all = AudioDecoder16k.decode(context, uri)
        val limit = if (limitSeconds > 0) minOf(all.size, limitSeconds * AudioDecoder16k.RATE) else all.size
        val samples = if (limit == all.size) all else all.copyOf(limit)
        if (samples.size < AudioDecoder16k.RATE / 2) throw AsrException("The audio is too short.")
        val audioMs = samples.size * 1000L / AudioDecoder16k.RATE
        if (cancelled) throw AsrException("Cancelled.")

        onStage("Loading the engines…")
        val dir = EngineLabFiles.omniDir(context)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                omnilingual = OfflineOmnilingualAsrCtcModelConfig(
                    model = File(dir, "model.int8.onnx").absolutePath
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                numThreads = threads,
                provider = "cpu"
            ),
            decodingMethod = "greedy_search"
        )
        val recognizer = try {
            OfflineRecognizer(config = config)
        } catch (e: Throwable) {
            throw AsrException("The test engine could not start: ${e.message ?: e.javaClass.simpleName}")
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
        var modelTimeWords = 0
        var estimatedTimeWords = 0
        try {
            fun handle(seg: SpeechSegment) {
                val rate = AudioDecoder16k.RATE
                val segStart = seg.start.toInt().coerceIn(0, samples.size)
                val segEnd = (segStart + seg.samples.size).coerceAtMost(samples.size)
                val a = (segStart - PAD_SAMPLES).coerceAtLeast(0)
                val b = (segEnd + PAD_SAMPLES).coerceAtMost(samples.size)
                if (b - a < rate / 20) return
                val chunk = samples.copyOfRange(a, b)
                val stream = recognizer.createStream()
                val res: OfflineRecognizerResult = try {
                    stream.acceptWaveform(chunk, rate)
                    recognizer.decode(stream)
                    recognizer.getResult(stream)
                } finally {
                    stream.release()
                }
                segments += 1
                val built = segmentWords(
                    res,
                    procStartMs = a * 1000L / rate,
                    segStartMs = segStart * 1000L / rate,
                    segEndMs = segEnd * 1000L / rate
                )
                for (w in built.first) {
                    val last = words.lastOrNull()
                    if (last != null && last.text == w.text && abs(w.startMs - last.startMs) < 500L) continue
                    val start = if (last != null) maxOf(w.startMs, last.startMs) else w.startMs
                    words.add(CaptionWord(w.text, start, maxOf(w.endMs, start + 40L)))
                    if (built.second) modelTimeWords += 1 else estimatedTimeWords += 1
                }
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
        val cue = CaptionCue(
            1L,
            words.first().startMs,
            words.last().endMs,
            words.joinToString(" ") { it.text },
            words
        )
        val report = SpeechHoleScan.scan(samples, 0L, 7f, listOf(cue))
        return EngineLabResult(
            words = words,
            segmentCount = segments,
            audioMs = audioMs,
            tookMs = System.currentTimeMillis() - started,
            modelTimeWords = modelTimeWords,
            estimatedTimeWords = estimatedTimeWords,
            report = report
        )
    }

    // Words of one speech part. Returns the words and true when their start times come from
    // the model's token times, or false when they are estimated inside the speech part.
    private fun segmentWords(
        res: OfflineRecognizerResult,
        procStartMs: Long,
        segStartMs: Long,
        segEndMs: Long
    ): Pair<List<CaptionWord>, Boolean> {
        val texts = res.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (texts.isEmpty()) return Pair(emptyList(), true)
        val starts = LongArray(texts.size)
        var exact = false

        val tokens = res.tokens
        val times = res.timestamps
        if (tokens.isNotEmpty() && tokens.size == times.size) {
            val cleaned = tokens.map { it.replace("\u2581", "").replace(" ", "") }
            val joined = cleaned.joinToString("")
            val plain = texts.joinToString("")
            if (joined == plain && joined.isNotEmpty()) {
                val charToken = IntArray(joined.length)
                var c = 0
                for ((ti, t) in cleaned.withIndex()) {
                    for (k in t.indices) {
                        charToken[c] = ti
                        c += 1
                    }
                }
                var offset = 0
                for ((wi, w) in texts.withIndex()) {
                    val ti = charToken[offset.coerceAtMost(charToken.size - 1)]
                    starts[wi] = procStartMs + (times[ti] * 1000f).toLong()
                    offset += w.length
                }
                exact = true
            }
        }
        if (!exact) {
            val span = (segEndMs - segStartMs).coerceAtLeast(texts.size * 120L)
            val total = texts.sumOf { it.length.coerceAtLeast(1) }.toLong().coerceAtLeast(1L)
            var used = 0L
            for ((i, w) in texts.withIndex()) {
                starts[i] = segStartMs + span * used / total
                used += w.length.coerceAtLeast(1)
            }
        }

        val out = ArrayList<CaptionWord>(texts.size)
        var prev = 0L
        for (i in texts.indices) {
            val start = maxOf(starts[i], prev)
            val nextStart = if (i + 1 < texts.size) starts[i + 1] else maxOf(segEndMs, start + 40L)
            val end = nextStart.coerceIn(start + 40L, start + 1500L)
            out.add(CaptionWord(texts[i], start, end))
            prev = start
        }
        return Pair(out, exact)
    }
}

private val ElBlue = Color(0xFF2D8CFF)
private val ElCard = Color(0xFF0F2F70)
private val ElDark = Color(0xFF0A1A44)
private val ElOk = Color(0xFF6BE3A0)
private val ElWarn = Color(0xFFFFC857)
private val ElSoft = Color(0xFFB8D4FF)

private fun elMb(bytes: Long): String = "${bytes / EMB} MB"

private fun elClock(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    val minutes = total / 60_000L
    val seconds = (total / 1000L) % 60L
    val tenth = (total % 1000L) / 100L
    return "$minutes:" + seconds.toString().padStart(2, '0') + "." + tenth
}

@Composable
fun EngineLabPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audios = ProjectStore.audios

    var refresh by remember { mutableStateOf(0) }
    val omniOk = remember(refresh) { EngineLabFiles.omniInstalled(context) }
    val vadOk = remember(refresh) { EngineLabFiles.vadInstalled(context) }
    val freeText = remember(refresh) { elMb(EngineLabFiles.freeBytes(context)) }

    var downloading by remember { mutableStateOf<String?>(null) }
    var doneBytes by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf(0L) }
    var stage by remember { mutableStateOf("") }
    var askOmni by remember { mutableStateOf(false) }

    var audioIndex by remember { mutableStateOf(0) }
    var limitIndex by remember { mutableStateOf(0) }
    var working by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf(0) }
    var seconds by remember { mutableStateOf(0) }
    var parts by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<EngineLabResult?>(null) }
    var currentCount by remember { mutableStateOf(0) }
    var backup by remember { mutableStateOf<List<CaptionCue>?>(null) }

    val safeIndex = if (audios.isEmpty()) 0 else audioIndex.coerceIn(0, audios.size - 1)
    val chosenAudio = audios.getOrNull(safeIndex)
    val limits = intArrayOf(60, 180, 0)
    val limitNames = listOf("First 1 min", "First 3 min", "Whole audio")

    fun startDownload(kind: String) {
        message = null
        isError = false
        downloading = kind
        stage = "Starting…"
        doneBytes = 0L
        totalBytes = if (kind == "vad") EngineLabFiles.VAD_APPROX else EngineLabFiles.OMNI_APPROX
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (kind == "vad") {
                        EngineLabFiles.downloadVad(
                            context,
                            { stage = it },
                            { done, total ->
                                doneBytes = done
                                totalBytes = total
                            }
                        )
                    } else {
                        EngineLabFiles.downloadOmni(
                            context,
                            { stage = it },
                            { done, total ->
                                doneBytes = done
                                totalBytes = total
                            }
                        )
                    }
                }
                message = "Download finished."
                isError = false
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: Exception) {
                message = "Something went wrong: ${e.message}"
                isError = true
            } finally {
                downloading = null
                refresh += 1
            }
        }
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
        scope.launch {
            val ticker = launch {
                while (true) {
                    delay(1000)
                    seconds += 1
                    percent = EngineLab.progress
                    parts = EngineLab.segments
                }
            }
            try {
                val out = withContext(Dispatchers.Default) {
                    EngineLab.run(context, audio.uri, limit) { stage = it }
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
                result = out
                message = "Done in ${out.tookMs / 1000} s."
                isError = false
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: OutOfMemoryError) {
                message = "The phone ran out of memory with this engine."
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

    fun useAsCaptions(r: EngineLabResult) {
        val offset = audios.take(safeIndex).sumOf { it.durationMs }
        val sb = StringBuilder()
        for (w in r.words) {
            sb.append(CaptionFileParser.formatTime(w.startMs + offset)).append(' ')
            sb.append(CaptionFileParser.formatTime(w.endMs + offset)).append(' ')
            sb.append(w.text).append('\n')
        }
        val parsed = CaptionFileParser.parse(sb.toString(), null)
        if (parsed.cues.isEmpty()) {
            message = "The words could not be turned into captions."
            isError = true
            return
        }
        val before = ImportedCaptionStore.state.cues
        if (before.isNotEmpty()) backup = before
        ImportedCaptionStore.load("Engine lab captions", parsed.cues)
        ImportedCaptionNotes.format = parsed.format
        ImportedCaptionNotes.messages = parsed.errors
        ImportedCaptionMode.useStudio = true
        message = "${parsed.cues.size} captions are ready. You can restore the previous captions below."
        isError = false
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(ElDark)
            .border(1.dp, ElBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Engine lab (test)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "A second engine to test: Silero speech detector + Omnilingual 300M. It runs on this phone, nothing is sent anywhere. " +
                "Whether it is good at Bengali is NOT known yet, this box is to measure it. Free space now: $freeText.",
            color = ElSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        Spacer(modifier = Modifier.height(10.dp))
        val busy = downloading
        if (busy != null) {
            val shown = if (stage.startsWith("Downloading")) {
                val p = if (totalBytes > 0L) (doneBytes * 100L / totalBytes).toInt() else 0
                "Downloading… ${elMb(doneBytes)} of ${elMb(totalBytes)} ($p%)"
            } else {
                stage
            }
            Text(text = shown, color = Color.White, fontSize = 12.sp)
            Spacer(modifier = Modifier.height(6.dp))
            ElChip(
                text = "Cancel",
                modifier = Modifier.fillMaxWidth(),
                onClick = { EngineLabFiles.abort() }
            )
        } else {
            Text(
                text = if (vadOk) "✅ Speech detector file installed" else "Speech detector file: not installed (about ${elMb(EngineLabFiles.VAD_APPROX)})",
                color = if (vadOk) ElOk else ElWarn,
                fontSize = 12.sp
            )
            if (!vadOk) {
                ElChip(
                    text = "Download the speech detector",
                    selected = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    onClick = { startDownload("vad") }
                )
            }
            Text(
                text = if (omniOk) "✅ Test model installed" else "Test model: not installed (about ${elMb(EngineLabFiles.OMNI_APPROX)})",
                color = if (omniOk) ElOk else ElWarn,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
            if (!omniOk) {
                ElChip(
                    text = "Download the test model",
                    selected = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    onClick = { askOmni = true }
                )
            }
        }

        if (omniOk && vadOk && busy == null) {
            if (audios.isEmpty()) {
                Text(
                    text = "No voiceover audio in this project yet.",
                    color = ElWarn,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            } else {
                if (audios.size > 1) {
                    Text(
                        text = "Audio",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                    audios.forEachIndexed { index, a ->
                        ElChip(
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
                        text = "Audio: ${audios[0].name}",
                        color = ElSoft,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 10.dp)
                    )
                }
                Text(
                    text = "How much to test",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 8.dp)
                )
                Row(
                    modifier = Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    limitNames.forEachIndexed { i, name ->
                        ElChip(
                            text = name,
                            selected = limitIndex == i,
                            modifier = Modifier.weight(1f),
                            onClick = { limitIndex = i }
                        )
                    }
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
                    ElChip(
                        text = "Cancel",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { EngineLab.cancel() }
                    )
                } else {
                    ElChip(
                        text = "🧪 Run the test engine",
                        selected = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { startRun() }
                    )
                }
            }
        }

        val text = message
        if (text != null) {
            Text(
                text = (if (isError) "⚠ " else "✅ ") + text,
                color = if (isError) ElWarn else ElOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        val r = result
        if (r != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(text = "Result of the test engine", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            val speed = if (r.audioMs > 0L) r.tookMs.toDouble() / r.audioMs.toDouble() else 0.0
            Text(
                text = "Audio tested: ${elClock(r.audioMs)}. Time taken: ${r.tookMs / 1000} s " +
                    "(${String.format(Locale.US, "%.2f", speed)} s per second of audio).",
                color = ElSoft,
                fontSize = 12.sp
            )
            Text(
                text = "Words: ${r.words.size} (speech parts: ${r.segmentCount}). Current captions have $currentCount words in the same time range.",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Word times: ${r.modelTimeWords} from the model, ${r.estimatedTimeWords} ESTIMATED inside their speech part.",
                color = ElWarn,
                fontSize = 11.sp
            )
            Text(
                text = "Missed-speech check on this result (same method as Step 98): coverage ${r.report.coveragePercent}%, " +
                    "${r.report.holes.size} suspected holes, together ${elClock(r.report.unresolvedMs)}. Rough estimate, not accuracy.",
                color = ElSoft,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
            Text(
                text = "First words (check them against the audio):",
                color = ElSoft,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
            r.words.take(15).forEach { w ->
                Text(
                    text = "${elClock(w.startMs)}   ${w.text}",
                    color = Color.White,
                    fontSize = 12.sp
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ElChip(
                    text = "Use as captions",
                    selected = true,
                    modifier = Modifier.weight(1f),
                    onClick = { useAsCaptions(r) }
                )
                ElChip(
                    text = "Discard",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        result = null
                        message = null
                    }
                )
            }
            Text(
                text = "\"Use as captions\" replaces your current captions (they are kept for the Restore button below).",
                color = ElSoft,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        val saved = backup
        if (saved != null) {
            Spacer(modifier = Modifier.height(8.dp))
            ElChip(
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

        if (busy == null && !working && (omniOk || vadOk)) {
            Spacer(modifier = Modifier.height(10.dp))
            if (omniOk) {
                ElChip(
                    text = "Delete the test model",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        EngineLabFiles.deleteOmni(context)
                        message = "The test model was deleted."
                        isError = false
                        refresh += 1
                    }
                )
            }
            if (vadOk) {
                ElChip(
                    text = "Delete the speech detector file",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    onClick = {
                        EngineLabFiles.deleteVad(context)
                        message = "The speech detector file was deleted."
                        isError = false
                        refresh += 1
                    }
                )
            }
        }
        Text(
            text = "The licenses of both files have not been checked yet.",
            color = ElSoft,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 8.dp)
        )
    }

    if (askOmni) {
        AlertDialog(
            onDismissRequest = { askOmni = false },
            containerColor = ElDark,
            title = { Text("Download the test model?", color = Color.White) },
            text = {
                Text(
                    text = "Model: ${EngineLabFiles.OMNI_NAME}\n" +
                        "Languages: 1600 (Bengali support is NOT verified)\n" +
                        "Download size: about ${elMb(EngineLabFiles.OMNI_APPROX)} (use Wi-Fi)\n" +
                        "Storage needed: about ${elMb(EngineLabFiles.OMNI_NEED)} for a moment, free now: $freeText\n" +
                        "From: github.com (the Sherpa-ONNX project)\n" +
                        "License: not verified yet.\n" +
                        "After this, it works without internet.",
                    color = ElSoft
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askOmni = false
                    startDownload("omni")
                }) { Text("Yes, download", color = ElOk) }
            },
            dismissButton = {
                TextButton(onClick = { askOmni = false }) { Text("Cancel", color = ElSoft) }
            }
        )
    }
}

@Composable
private fun ElChip(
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
            .background(if (selected) ElBlue else ElCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else ElBlue.copy(alpha = 0.6f),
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
