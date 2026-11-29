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
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import java.net.UnknownHostException
import java.net.URL

// ---------------------------------------------------------------------------
// Step 93: Bengali speech recognition on the phone with Sherpa-ONNX
// (streaming Zipformer, model "sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09").
// - No key, no internet after the model is downloaded.
// - The audio never leaves the phone.
// - The model gives the START time of every piece of a word. The END of a word is
//   derived (start of the next word, at most 1.5 s) and is NOT a measured value.
// - The license of this Bengali model has NOT been verified yet.
// Step 97: "Careful mode" uses modified_beam_search instead of greedy_search (test).
// ---------------------------------------------------------------------------

private const val SMB = 1024L * 1024L

object SherpaBengaliModel {
    const val NAME = "sherpa-onnx-streaming-zipformer-bn-vosk-2026-02-09"
    private const val URL_TEXT =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$NAME.tar.bz2"

    // About 90 MB of model files; the package and the unpacked files are both on the phone for a moment.
    const val DOWNLOAD_APPROX = 100L * SMB
    const val NEED_BYTES = 250L * SMB

    private val REQUIRED = listOf("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")

    @Volatile
    private var cancelled = false

    @Volatile
    private var active: HttpURLConnection? = null

    fun directory(context: Context): File = File(File(context.filesDir, "sherpa_models"), NAME)

    fun isInstalled(context: Context): Boolean {
        val dir = directory(context)
        return REQUIRED.all { name ->
            val f = File(dir, name)
            f.exists() && f.length() > 0L
        }
    }

    fun delete(context: Context) {
        directory(context).deleteRecursively()
    }

    fun freeBytes(context: Context): Long {
        val root = File(context.filesDir, "sherpa_models")
        root.mkdirs()
        return root.usableSpace
    }

    fun abort() {
        cancelled = true
        try {
            active?.disconnect()
        } catch (e: Exception) {
            // ignore
        }
    }

    // Blocking. Call it away from the main thread.
    fun download(
        context: Context,
        onStage: (String) -> Unit,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        val root = File(context.filesDir, "sherpa_models")
        root.mkdirs()
        val free = root.usableSpace
        if (free < NEED_BYTES) {
            throw AsrException(
                "Not enough storage. About ${NEED_BYTES / SMB} MB is needed, but only ${free / SMB} MB is free."
            )
        }

        cancelled = false
        val part = File(context.cacheDir, "$NAME.tar.bz2.part")
        part.delete()
        val tmpDir = File(root, "$NAME.tmp")
        tmpDir.deleteRecursively()

        val conn = URL(URL_TEXT).openConnection() as HttpURLConnection
        active = conn
        try {
            onStage("Downloading…")
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            val code = conn.responseCode
            if (code != 200) throw AsrException("The download server answered with error $code.")
            val declared = conn.contentLengthLong
            val total = if (declared > 0L) declared else DOWNLOAD_APPROX

            var done = 0L
            var lastReport = 0L
            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        if (cancelled) throw AsrException("Cancelled.")
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        done += count
                        if (done - lastReport >= 256L * 1024L) {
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

            onStage("Unpacking the model…")
            unpack(part, tmpDir)

            directory(context).deleteRecursively()
            if (!tmpDir.renameTo(directory(context))) {
                throw AsrException("The model files could not be saved.")
            }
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
        } finally {
            active = null
            part.delete()
            tmpDir.deleteRecursively()
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // ignore
            }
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
                        if (base !in REQUIRED) continue
                        FileOutputStream(File(outDir, base)).use { out -> tar.copyTo(out) }
                    }
                }
            }
        }
        val missing = REQUIRED.filter { !File(outDir, it).exists() }
        if (missing.isNotEmpty()) {
            throw AsrException("The model package is missing: ${missing.joinToString(", ")}")
        }
        if (File(outDir, "encoder.onnx").length() < 10L * SMB) {
            throw AsrException("The model file looks too small. Please download again.")
        }
    }
}

class SherpaResult(
    val words: List<CaptionWord>,
    val audioMs: Long,
    val tookMs: Long,
    val tokenCount: Int
)

object SherpaAsr {

    @Volatile
    var cancelled = false

    @Volatile
    var progress = 0

    fun cancel() {
        cancelled = true
        AudioDecoder16k.cancelled = true
    }

    // Blocking. Call it away from the main thread.
    // careful = true uses modified_beam_search (slower, may miss fewer words; not yet measured).
    fun run(
        context: Context,
        uri: android.net.Uri,
        careful: Boolean = false,
        onStage: (String) -> Unit
    ): SherpaResult {
        val started = System.currentTimeMillis()
        cancelled = false
        progress = 0
        if (!SherpaBengaliModel.isInstalled(context)) {
            throw AsrException("The Bengali model is not downloaded yet.")
        }

        onStage("Reading and converting the audio…")
        val samples = AudioDecoder16k.decode(context, uri)
        if (samples.size < AudioDecoder16k.RATE / 2) throw AsrException("The audio is too short.")
        val audioMs = samples.size * 1000L / AudioDecoder16k.RATE
        if (cancelled) throw AsrException("Cancelled.")

        onStage("Loading the model…")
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
            decodingMethod = if (careful) "modified_beam_search" else "greedy_search"
        )
        val recognizer = try {
            OnlineRecognizer(config = config)
        } catch (e: Throwable) {
            throw AsrException("The Bengali engine could not start: ${e.message ?: e.javaClass.simpleName}")
        }

        val tokens: Array<String>
        val times: FloatArray
        try {
            val stream = recognizer.createStream()
            try {
                onStage("Listening…")
                val chunk = 3200 // 0.2 seconds
                var pos = 0
                while (pos < samples.size) {
                    if (cancelled) throw AsrException("Cancelled.")
                    val end = minOf(pos + chunk, samples.size)
                    stream.acceptWaveform(samples.copyOfRange(pos, end), AudioDecoder16k.RATE)
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    pos = end
                    progress = (pos.toLong() * 100L / samples.size).toInt()
                }
                // Silence at the end so the last words are finished.
                stream.acceptWaveform(FloatArray(10560), AudioDecoder16k.RATE)
                stream.inputFinished()
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                val result = recognizer.getResult(stream)
                tokens = result.tokens
                times = result.timestamps
            } finally {
                stream.release()
            }
        } finally {
            recognizer.release()
        }

        if (tokens.isEmpty()) throw AsrException("No speech was recognised in this audio.")
        if (times.size != tokens.size) {
            throw AsrException(
                "The model gave ${tokens.size} pieces but ${times.size} times, so word times cannot be made. " +
                    "First pieces: ${tokens.take(10).joinToString(" | ")}"
            )
        }

        val words = wordsFromTokens(tokens, times)
        if (words.isEmpty()) throw AsrException("No words could be made from the recognised pieces.")
        return SherpaResult(
            words = words,
            audioMs = audioMs,
            tookMs = System.currentTimeMillis() - started,
            tokenCount = tokens.size
        )
    }

    private class Building(val startSec: Float) {
        val text = StringBuilder()
    }

    // Word pieces (BPE) start with the mark "▁" (U+2581). The start time of a word is the
    // time of its first piece. The end of a word is DERIVED (see the note at the top).
    private fun wordsFromTokens(tokens: Array<String>, times: FloatArray): List<CaptionWord> {
        val mark = '\u2581'
        val hasMark = tokens.any { it.startsWith(mark) }
        val hasSpacePieces = tokens.any { it.startsWith(" ") }
        if (!hasMark && !hasSpacePieces) {
            throw AsrException(
                "Word boundaries could not be found in the model's pieces. First pieces: " +
                    tokens.take(15).joinToString(" | ")
            )
        }
        val built = ArrayList<Building>()
        var current: Building? = null
        for (i in tokens.indices) {
            val raw = tokens[i]
            val startsWord = if (hasMark) raw.startsWith(mark) else raw.startsWith(" ")
            val piece = raw.trimStart(mark, ' ')
            if (current == null || startsWord) {
                current = Building(times[i])
                built.add(current)
            }
            current.text.append(piece)
        }
        val clean = built.filter { it.text.isNotEmpty() }
        val out = ArrayList<CaptionWord>(clean.size)
        var prevStart = 0L
        for (i in clean.indices) {
            val start = (clean[i].startSec * 1000f).toLong().coerceAtLeast(prevStart)
            val nextStart = if (i + 1 < clean.size) {
                (clean[i + 1].startSec * 1000f).toLong()
            } else {
                start + 400L
            }
            val end = nextStart.coerceIn(start + 40L, start + 1500L)
            out.add(CaptionWord(clean[i].text.toString(), start, end))
            prevStart = start
        }
        return out
    }
}

private val SbBlue = Color(0xFF2D8CFF)
private val SbCard = Color(0xFF0F2F70)
private val SbDark = Color(0xFF0A1A44)
private val SbOk = Color(0xFF6BE3A0)
private val SbWarn = Color(0xFFFFC857)
private val SbSoft = Color(0xFFB8D4FF)

private fun sbMb(bytes: Long): String = "${bytes / SMB} MB"

@Composable
fun SherpaPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audios = ProjectStore.audios

    var refresh by remember { mutableStateOf(0) }
    val installed = remember(refresh) { SherpaBengaliModel.isInstalled(context) }
    val freeText = remember(refresh) { sbMb(SherpaBengaliModel.freeBytes(context)) }

    var audioIndex by remember { mutableStateOf(0) }
    var downloading by remember { mutableStateOf(false) }
    var doneBytes by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf(0L) }
    var working by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf("") }
    var percent by remember { mutableStateOf(0) }
    var seconds by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SherpaResult?>(null) }
    var askDownload by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var careful by remember { mutableStateOf(false) }

    val chosenAudio = audios.getOrNull(audioIndex.coerceIn(0, (audios.size - 1).coerceAtLeast(0)))

    fun startDownload() {
        message = null
        isError = false
        downloading = true
        stage = "Starting…"
        doneBytes = 0L
        totalBytes = SherpaBengaliModel.DOWNLOAD_APPROX
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    SherpaBengaliModel.download(
                        context = context,
                        onStage = { stage = it },
                        onProgress = { done, total ->
                            doneBytes = done
                            totalBytes = total
                        }
                    )
                }
                message = "The Bengali model is ready."
                isError = false
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                SherpaBengaliModel.abort()
                message = "Cancelled."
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

    fun startRecognize() {
        val audio = chosenAudio ?: return
        message = null
        isError = false
        result = null
        working = true
        stage = "Starting…"
        percent = 0
        seconds = 0
        job = scope.launch {
            val ticker = launch {
                while (true) {
                    delay(1000)
                    seconds += 1
                    percent = SherpaAsr.progress
                }
            }
            try {
                val outcome = withContext(Dispatchers.IO) {
                    SherpaAsr.run(context, audio.uri, careful) { stage = it }
                }
                result = outcome
                message = "Done in ${outcome.tookMs / 1000} s (audio length ${outcome.audioMs / 1000} s, " +
                    (if (careful) "careful mode" else "fast mode") + ")."
                isError = false
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                message = "Cancelled."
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

    fun useAsCaptions(r: SherpaResult) {
        val offset = audios.take(audioIndex).sumOf { it.durationMs }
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
        ImportedCaptionStore.load("Bengali auto captions", parsed.cues)
        ImportedCaptionNotes.format = parsed.format
        ImportedCaptionNotes.messages = parsed.errors
        ImportedCaptionMode.useStudio = true
        message = "${parsed.cues.size} captions are ready. See the preview above."
        isError = false
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(SbDark)
            .border(1.dp, SbBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Bengali auto captions (offline, no key)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Listens to your voiceover on this phone with the Sherpa-ONNX Bengali model. Nothing is sent anywhere. Free space now: $freeText.",
            color = SbSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        Spacer(modifier = Modifier.height(10.dp))
        if (downloading) {
            val shown = if (stage.startsWith("Downloading")) {
                val p = if (totalBytes > 0L) (doneBytes * 100L / totalBytes).toInt() else 0
                "Downloading… ${sbMb(doneBytes)} of ${sbMb(totalBytes)} ($p%)"
            } else {
                stage
            }
            Text(text = shown, color = Color.White, fontSize = 12.sp)
            Spacer(modifier = Modifier.height(6.dp))
            SbChip(
                text = "Cancel",
                modifier = Modifier.fillMaxWidth(),
                onClick = { SherpaBengaliModel.abort() }
            )
        } else if (!installed) {
            Text(
                text = "The Bengali model is not on this phone yet (about ${sbMb(SherpaBengaliModel.DOWNLOAD_APPROX)}).",
                color = SbWarn,
                fontSize = 12.sp
            )
            Spacer(modifier = Modifier.height(6.dp))
            SbChip(
                text = "Download the Bengali model",
                selected = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = { askDownload = true }
            )
        } else {
            Text(
                text = "✅ Bengali model installed",
                color = SbOk,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }

        if (installed && !downloading) {
            if (audios.isEmpty()) {
                Text(
                    text = "No voiceover audio in this project yet.",
                    color = SbWarn,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            } else {
                Spacer(modifier = Modifier.height(8.dp))
                if (audios.size > 1) {
                    Text(text = "Audio", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    audios.forEachIndexed { index, audio ->
                        SbChip(
                            text = "${index + 1}. ${audio.name}",
                            selected = index == audioIndex,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            onClick = { audioIndex = index }
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                } else {
                    Text(text = "Audio: ${audios[0].name}", color = SbSoft, fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(6.dp))
                }

                if (!working) {
                    SbChip(
                        text = if (careful) "Careful mode: ON (slower)" else "Careful mode: OFF (fast)",
                        selected = careful,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { careful = !careful }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
                if (working) {
                    val listening = stage.startsWith("Listening")
                    Text(
                        text = if (listening) "Listening… $percent% • $seconds s" else "$stage • $seconds s",
                        color = Color.White,
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    SbChip(
                        text = "Cancel",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { SherpaAsr.cancel() }
                    )
                } else {
                    SbChip(
                        text = "🎙 Make Bengali captions",
                        selected = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { startRecognize() }
                    )
                }
            }
        }

        val text = message
        if (text != null) {
            Text(
                text = (if (isError) "⚠ " else "✅ ") + text,
                color = if (isError) SbWarn else SbOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        val r = result
        if (r != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "${r.words.size} words",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "The start of every word comes from the model. The end of each word is derived (the start of the next word, at most 1.5 s), so it is not a measured value.",
                color = SbWarn,
                fontSize = 11.sp
            )
            Text(
                text = "First words (check them against the audio):",
                color = SbSoft,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp)
            )
            r.words.take(12).forEach { w ->
                Text(
                    text = "${CaptionFileParser.formatTime(w.startMs)} → ${CaptionFileParser.formatTime(w.endMs)}   ${w.text}",
                    color = Color.White,
                    fontSize = 12.sp
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SbChip(
                    text = "Use as captions",
                    selected = true,
                    modifier = Modifier.weight(1f),
                    onClick = { useAsCaptions(r) }
                )
                SbChip(
                    text = "Discard",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        result = null
                        message = null
                    }
                )
            }
            Text(
                text = "\"Use as captions\" replaces the imported captions you have now.",
                color = SbSoft,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        if (installed && !downloading && !working) {
            Spacer(modifier = Modifier.height(10.dp))
            SbChip(
                text = "Delete the model from the phone",
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    SherpaBengaliModel.delete(context)
                    message = "The Bengali model was deleted."
                    isError = false
                    refresh += 1
                }
            )
        }
        Text(
            text = "Model: ${SherpaBengaliModel.NAME} (Vosk small Bengali, converted for Sherpa-ONNX). Its license has not been checked yet.",
            color = SbSoft,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 8.dp)
        )
    }

    if (askDownload) {
        AlertDialog(
            onDismissRequest = { askDownload = false },
            containerColor = SbDark,
            title = { Text("Download the Bengali model?", color = Color.White) },
            text = {
                Text(
                    text = "Model: ${SherpaBengaliModel.NAME}\n" +
                        "Language: Bengali only (mixed English words may not work)\n" +
                        "Download size: about ${sbMb(SherpaBengaliModel.DOWNLOAD_APPROX)} (use Wi-Fi if you can)\n" +
                        "Storage needed: about ${sbMb(SherpaBengaliModel.NEED_BYTES)} for a moment, free now: $freeText\n" +
                        "From: github.com (the Sherpa-ONNX project)\n" +
                        "License: not verified yet.\n" +
                        "After this, recognition works without internet.",
                    color = SbSoft
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askDownload = false
                    startDownload()
                }) { Text("Yes, download", color = SbOk) }
            },
            dismissButton = {
                TextButton(onClick = { askDownload = false }) { Text("Cancel", color = SbSoft) }
            }
        )
    }
}

@Composable
private fun SbChip(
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
            .background(if (selected) SbBlue else SbCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else SbBlue.copy(alpha = 0.6f),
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
