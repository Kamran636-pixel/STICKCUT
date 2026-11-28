package com.kamran.stickcut

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.ByteOrder
import kotlin.math.floor

// ---------------------------------------------------------------------------
// Step 92: offline speech recognition (Whisper on the phone, no key, no internet).
// 1. The audio is read and turned into 16 kHz mono (WAV directly, MP3/M4A by the phone's decoder).
// 2. The Whisper model listens and gives words with times.
// 3. Words that Whisper gave as a group are split and their times are ESTIMATED;
//    the count of such words is always shown.
// Limits: audio up to 25 minutes, WAV only 16-bit or 32-bit float.
// ---------------------------------------------------------------------------

object WhisperEngine {
    // The C++ side is in stickcut_whisper.cpp. WhisperNative.ensureLoaded() loads the library.
    external fun nativeTranscribe(
        modelPath: String,
        samples: FloatArray,
        language: String?,
        threads: Int
    ): ByteArray

    external fun nativeCancel()
    external fun nativeProgress(): Int
}

private class FloatList(initial: Int) {
    var data = FloatArray(initial.coerceAtLeast(1024))
    var size = 0

    fun add(v: Float) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }

    fun toArray(): FloatArray = data.copyOf(size)
}

// Streaming linear resampler to 16 kHz.
private class Resampler(srcRate: Int, private val out: FloatList) {
    private val step = srcRate.toDouble() / AudioDecoder16k.RATE
    private var nextPos = 0.0
    private var base = 0L
    private var last = 0f

    fun feed(chunk: FloatArray, n: Int) {
        while (true) {
            val g0 = floor(nextPos).toLong()
            val frac = (nextPos - g0).toFloat()
            val i0 = (g0 - base).toInt()
            if (i0 + 1 >= n) break
            val a = if (i0 < 0) last else chunk[i0]
            val b = chunk[i0 + 1]
            out.add(a + (b - a) * frac)
            nextPos += step
        }
        if (n > 0) last = chunk[n - 1]
        base += n
    }
}

object AudioDecoder16k {
    const val RATE = 16000
    const val MAX_SECONDS = 25 * 60
    private const val MAX_SAMPLES = RATE * MAX_SECONDS

    @Volatile
    var cancelled = false

    fun decode(context: Context, uri: Uri): FloatArray {
        cancelled = false
        val wav = decodeWav(context, uri)
        val samples = wav ?: decodeWithCodec(context, uri)
        if (samples.isEmpty()) throw AsrException("No audio could be read from this file.")
        return samples
    }

    private fun tooLong(): AsrException =
        AsrException("This audio is longer than ${MAX_SECONDS / 60} minutes. Longer audio is not supported yet.")

    private fun readUpTo(input: InputStream, buffer: ByteArray, want: Int): Int {
        var got = 0
        while (got < want) {
            val n = input.read(buffer, got, want - got)
            if (n < 0) break
            got += n
        }
        return got
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val skipped = input.skip(left)
            if (skipped <= 0) {
                if (input.read() < 0) return
                left -= 1
            } else {
                left -= skipped
            }
        }
    }

    private fun le16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or
            ((b[i + 1].toLong() and 0xFF) shl 8) or
            ((b[i + 2].toLong() and 0xFF) shl 16) or
            ((b[i + 3].toLong() and 0xFF) shl 24)

    // Returns null when the file is not a WAV file.
    private fun decodeWav(context: Context, uri: Uri): FloatArray? {
        val raw = context.contentResolver.openInputStream(uri)
            ?: throw AsrException("The audio file could not be opened.")
        return raw.use { readWav(BufferedInputStream(it, 256 * 1024)) }
    }

    private fun readWav(input: InputStream): FloatArray? {
        val head = ByteArray(12)
        if (readUpTo(input, head, 12) < 12) return null
        if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF" || String(head, 8, 4, Charsets.US_ASCII) != "WAVE") {
            return null
        }
        var channels = 0
        var rate = 0
        var bits = 0
        var format = 0
        val chunkHead = ByteArray(8)
        for (attempt in 0 until 10000) {
            if (readUpTo(input, chunkHead, 8) < 8) break
            val id = String(chunkHead, 0, 4, Charsets.US_ASCII)
            val size = le32(chunkHead, 4)
            if (id == "fmt ") {
                if (size < 16L || size > 1024L) throw AsrException("The WAV header is not readable.")
                val fmt = ByteArray(size.toInt())
                if (readUpTo(input, fmt, fmt.size) < fmt.size) throw AsrException("The WAV header is cut.")
                format = le16(fmt, 0)
                channels = le16(fmt, 2)
                rate = le32(fmt, 4).toInt()
                bits = le16(fmt, 14)
                if (size % 2L == 1L) skipFully(input, 1)
            } else if (id == "data") {
                val isFloat = format == 3
                if (format != 1 && format != 3 && format != 0xFFFE) {
                    throw AsrException("This WAV type is not supported (format code $format).")
                }
                if (!((bits == 16 && !isFloat) || (bits == 32 && isFloat))) {
                    throw AsrException("Only 16-bit or 32-bit float WAV files are supported here (this one is $bits-bit).")
                }
                if (channels < 1 || rate < 8000) throw AsrException("The WAV header has strange values.")
                return readPcm(input, size, channels, rate, bits / 8, isFloat)
            } else {
                skipFully(input, size + (size and 1L))
            }
        }
        throw AsrException("The WAV file has no audio data.")
    }

    private fun readPcm(
        input: InputStream,
        declaredSize: Long,
        channels: Int,
        rate: Int,
        bytesPerSample: Int,
        isFloat: Boolean
    ): FloatArray {
        val frameBytes = bytesPerSample * channels
        var dataLeft = if (declaredSize == 0L || declaredSize == 0xFFFFFFFFL) Long.MAX_VALUE else declaredSize
        val estimate = if (dataLeft == Long.MAX_VALUE) {
            1_000_000L
        } else {
            dataLeft / frameBytes * RATE / rate + 1024L
        }
        val out = FloatList(estimate.coerceAtMost(MAX_SAMPLES.toLong()).toInt())
        val resampler = Resampler(rate, out)
        val frames = 8192
        val buffer = ByteArray(frameBytes * frames)
        val mono = FloatArray(frames)
        while (dataLeft > 0L) {
            if (cancelled) throw AsrException("Cancelled.")
            val want = minOf(buffer.size.toLong(), dataLeft).toInt()
            val got = readUpTo(input, buffer, want)
            val n = got / frameBytes
            if (n == 0) break
            for (f in 0 until n) {
                var sum = 0f
                for (c in 0 until channels) {
                    val idx = f * frameBytes + c * bytesPerSample
                    sum += if (isFloat) {
                        val bitsValue = (buffer[idx].toInt() and 0xFF) or
                            ((buffer[idx + 1].toInt() and 0xFF) shl 8) or
                            ((buffer[idx + 2].toInt() and 0xFF) shl 16) or
                            ((buffer[idx + 3].toInt() and 0xFF) shl 24)
                        Float.fromBits(bitsValue)
                    } else {
                        val s = ((buffer[idx + 1].toInt() shl 8) or (buffer[idx].toInt() and 0xFF)).toShort()
                        s / 32768f
                    }
                }
                mono[f] = sum / channels
            }
            resampler.feed(mono, n)
            if (out.size > MAX_SAMPLES) throw tooLong()
            if (dataLeft != Long.MAX_VALUE) dataLeft -= (n * frameBytes).toLong()
            if (got < want) break
        }
        return out.toArray()
    }

    // MP3, M4A/AAC and so on, with the phone's own decoder.
    private fun decodeWithCodec(context: Context, uri: Uri): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try {
                extractor.setDataSource(context, uri, null)
            } catch (e: Exception) {
                throw AsrException("The audio file could not be opened: ${e.message}")
            }
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = f
                    break
                }
            }
            if (trackIndex < 0 || trackFormat == null) throw AsrException("No audio track was found in this file.")
            extractor.selectTrack(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: ""
            val c = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw AsrException("This phone cannot decode this audio type ($mime): ${e.message}")
            }
            codec = c
            c.configure(trackFormat, null, null, 0)
            c.start()

            var channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var rate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT
            val out = FloatList(1_000_000)
            var resampler: Resampler? = null
            var mono = FloatArray(8192)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (cancelled) throw AsrException("Cancelled.")
                if (!inputDone) {
                    val inIndex = c.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuffer = c.getInputBuffer(inIndex)
                        val size = if (inBuffer != null) extractor.readSampleData(inBuffer, 0) else -1
                        if (size < 0) {
                            c.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = c.dequeueOutputBuffer(info, 10_000)
                if (outIndex >= 0) {
                    if (info.size > 0) {
                        val ob = c.getOutputBuffer(outIndex)
                        if (ob != null) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            ob.order(ByteOrder.nativeOrder())
                            val r = resampler ?: Resampler(rate, out).also { resampler = it }
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val fb = ob.asFloatBuffer()
                                val frames = fb.remaining() / channels
                                if (mono.size < frames) mono = FloatArray(frames)
                                for (f in 0 until frames) {
                                    var sum = 0f
                                    for (ch in 0 until channels) sum += fb.get(f * channels + ch)
                                    mono[f] = sum / channels
                                }
                                r.feed(mono, frames)
                            } else {
                                val sb = ob.asShortBuffer()
                                val frames = sb.remaining() / channels
                                if (mono.size < frames) mono = FloatArray(frames)
                                for (f in 0 until frames) {
                                    var sum = 0f
                                    for (ch in 0 until channels) sum += sb.get(f * channels + ch) / 32768f
                                    mono[f] = sum / channels
                                }
                                r.feed(mono, frames)
                            }
                        }
                    }
                    c.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    if (out.size > MAX_SAMPLES) throw tooLong()
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = c.outputFormat
                    channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    rate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    pcmEncoding = if (nf.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        nf.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else {
                        AudioFormat.ENCODING_PCM_16BIT
                    }
                }
            }
            return out.toArray()
        } finally {
            try {
                codec?.stop()
            } catch (e: Exception) {
                // ignore
            }
            try {
                codec?.release()
            } catch (e: Exception) {
                // ignore
            }
            extractor.release()
        }
    }
}

class OfflineAsrResult(
    val words: List<CaptionWord>,
    val estimatedWords: Int,
    val audioMs: Long,
    val tookMs: Long,
    val modelTitle: String
)

object OfflineAsr {

    fun cancel() {
        AudioDecoder16k.cancelled = true
        try {
            WhisperEngine.nativeCancel()
        } catch (e: Throwable) {
            // the library may not be loaded yet
        }
    }

    // Blocking. Call it away from the main thread.
    fun run(
        context: Context,
        uri: Uri,
        model: WhisperModelInfo,
        languageCode: String?,
        onStage: (String) -> Unit
    ): OfflineAsrResult {
        val started = System.currentTimeMillis()
        val modelFile = WhisperModels.fileOf(context, model)
        if (!modelFile.exists()) throw AsrException("The ${model.title} model is not downloaded.")
        val loadError = WhisperNative.ensureLoaded()
        if (loadError != null) throw AsrException(loadError)

        onStage("Reading and converting the audio…")
        val samples = AudioDecoder16k.decode(context, uri)
        if (samples.size < AudioDecoder16k.RATE / 2) throw AsrException("The audio is too short.")
        val audioMs = samples.size * 1000L / AudioDecoder16k.RATE

        onStage("Loading the model and listening…")
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val bytes = try {
            WhisperEngine.nativeTranscribe(modelFile.absolutePath, samples, languageCode, threads)
        } catch (e: UnsatisfiedLinkError) {
            throw AsrException("The offline engine in this build is missing a function: ${e.message}")
        }
        val text = String(bytes, Charsets.UTF_8)
        if (text.startsWith("ERROR:")) throw AsrException(text.removePrefix("ERROR:"))

        val whitespace = Regex("\\s+")
        val words = ArrayList<CaptionWord>()
        var estimated = 0
        var prevEnd = 0L
        for (line in text.split('\n')) {
            if (line.isBlank()) continue
            val parts = line.split('\t', limit = 3)
            if (parts.size < 3) continue
            val t0 = parts[0].toLongOrNull() ?: continue
            val t1 = parts[1].toLongOrNull() ?: continue
            val body = parts[2].trim()
            if (body.isEmpty()) continue
            // Special marks like [_BEG_] are not speech.
            if (body.startsWith("[") && body.endsWith("]")) continue
            val start = (t0 * 10L).coerceAtLeast(prevEnd)
            val end = (t1 * 10L).coerceAtLeast(start + 40L)
            val tokens = body.split(whitespace).filter { it.isNotEmpty() }
            if (tokens.size == 1) {
                words.add(CaptionWord(tokens[0], start, end))
            } else if (tokens.size > 1) {
                // Whisper gave a group: split it. These times are only estimated.
                estimated += tokens.size
                val letters = tokens.sumOf { it.length }.coerceAtLeast(1)
                var cursor = start
                tokens.forEachIndexed { i, token ->
                    val share = (end - start) * token.length / letters
                    val tokenEnd = if (i == tokens.size - 1) end else cursor + share
                    words.add(CaptionWord(token, cursor, tokenEnd.coerceAtLeast(cursor)))
                    cursor = tokenEnd
                }
            }
            prevEnd = end
        }
        if (words.isEmpty()) throw AsrException("No speech was found in the audio.")
        return OfflineAsrResult(
            words = words,
            estimatedWords = estimated,
            audioMs = audioMs,
            tookMs = System.currentTimeMillis() - started,
            modelTitle = model.title
        )
    }
}

private val OaBlue = Color(0xFF2D8CFF)
private val OaCard = Color(0xFF0F2F70)
private val OaDark = Color(0xFF0A1A44)
private val OaOk = Color(0xFF6BE3A0)
private val OaWarn = Color(0xFFFFC857)
private val OaSoft = Color(0xFFB8D4FF)

@Composable
fun OfflineAsrPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val audios = ProjectStore.audios

    var refresh by remember { mutableStateOf(0) }
    var modelIndex by remember { mutableStateOf(0) }
    var languageIndex by remember { mutableStateOf(0) }
    var audioIndex by remember { mutableStateOf(0) }
    var working by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf("") }
    var percent by remember { mutableStateOf(0) }
    var seconds by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<OfflineAsrResult?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    val languages = listOf("Bengali" to "bn", "English" to "en", "Auto" to null)
    // "refresh" makes this list read again after a download in the panel above.
    val installed = remember(refresh) {
        WhisperModels.all.filter { WhisperModels.isInstalled(context, it) }
    }
    val chosenModel = installed.getOrNull(modelIndex.coerceIn(0, (installed.size - 1).coerceAtLeast(0)))
    val chosenAudio = audios.getOrNull(audioIndex.coerceIn(0, (audios.size - 1).coerceAtLeast(0)))

    fun start() {
        val model = chosenModel ?: return
        val audio = chosenAudio ?: return
        error = null
        info = null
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
                    percent = try {
                        WhisperEngine.nativeProgress()
                    } catch (e: Throwable) {
                        0
                    }
                }
            }
            try {
                val outcome = withContext(Dispatchers.IO) {
                    OfflineAsr.run(
                        context = context,
                        uri = audio.uri,
                        model = model,
                        languageCode = languages[languageIndex].second,
                        onStage = { stage = it }
                    )
                }
                result = outcome
                info = "Done in ${outcome.tookMs / 1000} s (audio length ${outcome.audioMs / 1000} s)."
            } catch (e: AsrException) {
                error = e.message
            } catch (e: kotlinx.coroutines.CancellationException) {
                error = "Cancelled."
            } catch (e: OutOfMemoryError) {
                error = "The phone ran out of memory. Try a smaller model or a shorter audio."
            } catch (e: Exception) {
                error = "Something went wrong: ${e.message}"
            } finally {
                ticker.cancel()
                working = false
            }
        }
    }

    fun useAsCaptions(r: OfflineAsrResult) {
        val offset = audios.take(audioIndex).sumOf { it.durationMs }
        val sb = StringBuilder()
        for (w in r.words) {
            sb.append(CaptionFileParser.formatTime(w.startMs + offset)).append(' ')
            sb.append(CaptionFileParser.formatTime(w.endMs + offset)).append(' ')
            sb.append(w.text).append('\n')
        }
        val parsed = CaptionFileParser.parse(sb.toString(), null)
        if (parsed.cues.isEmpty()) {
            error = "The words could not be turned into captions."
            return
        }
        ImportedCaptionStore.load("Offline auto captions", parsed.cues)
        ImportedCaptionNotes.format = parsed.format
        ImportedCaptionNotes.messages = parsed.errors
        ImportedCaptionMode.useStudio = true
        info = "${parsed.cues.size} captions are ready. See the preview above."
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(OaDark)
            .border(1.dp, OaBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Auto captions (offline, no key)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Listens to your voiceover on this phone. Nothing is sent anywhere. It can take several minutes: stay on this screen until it finishes.",
            color = OaSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        if (audios.isEmpty()) {
            Text(
                text = "No voiceover audio in this project yet.",
                color = OaWarn,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        } else {
            Spacer(modifier = Modifier.height(8.dp))
            if (installed.isEmpty()) {
                Text(
                    text = "No model is downloaded yet. Download one in the \"Offline models\" box above.",
                    color = OaWarn,
                    fontSize = 12.sp
                )
            } else {
                Text(text = "Model", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                    installed.forEachIndexed { index, m ->
                        OaChip(
                            text = m.title,
                            selected = m.id == chosenModel?.id,
                            modifier = Modifier.weight(1f),
                            onClick = { modelIndex = index }
                        )
                    }
                }
            }
            Text(
                text = "↻ Refresh the model list",
                color = OaBlue,
                fontSize = 12.sp,
                modifier = Modifier
                    .clickable { refresh += 1 }
                    .padding(vertical = 6.dp)
            )

            if (audios.size > 1) {
                Text(text = "Audio", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                audios.forEachIndexed { index, audio ->
                    OaChip(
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
                Text(text = "Audio: ${audios[0].name}", color = OaSoft, fontSize = 12.sp)
            }

            Text(
                text = "Language",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 6.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 4.dp)) {
                languages.forEachIndexed { index, pair ->
                    OaChip(
                        text = pair.first,
                        selected = index == languageIndex,
                        modifier = Modifier.weight(1f),
                        onClick = { languageIndex = index }
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            if (working) {
                val listening = stage.startsWith("Loading")
                Text(
                    text = if (listening) "Listening… $percent% • $seconds s" else "$stage • $seconds s",
                    color = Color.White,
                    fontSize = 12.sp
                )
                Spacer(modifier = Modifier.height(6.dp))
                OaChip(
                    text = "Cancel",
                    selected = false,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { OfflineAsr.cancel() }
                )
            } else {
                OaChip(
                    text = "🎙 Make captions (offline)",
                    selected = chosenModel != null,
                    enabled = chosenModel != null,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { start() }
                )
            }

            val errorText = error
            if (errorText != null) {
                Text(
                    text = "⚠ $errorText",
                    color = OaWarn,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
            val infoText = info
            if (infoText != null) {
                Text(
                    text = infoText,
                    color = OaOk,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            val r = result
            if (r != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "${r.words.size} words • model: ${r.modelTitle}",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
                if (r.estimatedWords > 0) {
                    Text(
                        text = "${r.estimatedWords} of these words came in groups, so their times are only estimated.",
                        color = OaWarn,
                        fontSize = 11.sp
                    )
                } else {
                    Text(
                        text = "All word times came from Whisper (it calls this feature experimental).",
                        color = OaSoft,
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = "First words (check them against the audio):",
                    color = OaSoft,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp)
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
                    OaChip(
                        text = "Use as captions",
                        selected = true,
                        modifier = Modifier.weight(1f),
                        onClick = { useAsCaptions(r) }
                    )
                    OaChip(
                        text = "Discard",
                        selected = false,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            result = null
                            info = null
                        }
                    )
                }
                Text(
                    text = "\"Use as captions\" replaces the imported captions you have now.",
                    color = OaSoft,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun OaChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val chipShape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(chipShape)
            .background(if (selected && enabled) OaBlue else OaCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected && enabled) Color.White else OaBlue.copy(alpha = 0.6f),
                chipShape
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) Color.White else OaSoft,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}
