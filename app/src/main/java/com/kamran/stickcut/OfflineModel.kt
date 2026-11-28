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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.UnknownHostException
import java.net.URL

// ---------------------------------------------------------------------------
// Step 91: offline Whisper model files (download, list, delete).
// - Nothing is downloaded until you tap "Yes, download".
// - The files are kept inside the app's private storage.
// - Speech recognition itself (a later step) will work without internet.
// ---------------------------------------------------------------------------

private const val MB = 1024L * 1024L

class WhisperModelInfo(
    val id: String,
    val title: String,
    val fileName: String,
    val approxBytes: Long,
    val ramMb: Int,
    val note: String
) {
    val url: String
        get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$fileName"
}

object WhisperModels {

    // Sizes and memory are the approximate numbers from the whisper.cpp README.
    val all = listOf(
        WhisperModelInfo(
            "tiny", "Tiny", "ggml-tiny.bin", 75L * MB, 273,
            "Fastest. Least accurate. Good only to test the download."
        ),
        WhisperModelInfo(
            "base", "Base", "ggml-base.bin", 142L * MB, 388,
            "Fast. Bengali is probably weak."
        ),
        WhisperModelInfo(
            "small", "Small", "ggml-small.bin", 466L * MB, 852,
            "Slower. Better for Bengali, but still not guaranteed."
        )
    )

    @Volatile
    private var cancelled = false

    @Volatile
    private var active: HttpURLConnection? = null

    fun directory(context: Context): File {
        val dir = File(context.filesDir, "whisper_models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun fileOf(context: Context, model: WhisperModelInfo): File =
        File(directory(context), model.fileName)

    fun isInstalled(context: Context, model: WhisperModelInfo): Boolean {
        val f = fileOf(context, model)
        return f.exists() && f.length() > 0L
    }

    fun delete(context: Context, model: WhisperModelInfo) {
        fileOf(context, model).delete()
        File(directory(context), model.fileName + ".part").delete()
    }

    fun freeBytes(context: Context): Long = directory(context).usableSpace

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
        model: WhisperModelInfo,
        onProgress: (done: Long, total: Long) -> Unit
    ) {
        val dir = directory(context)
        val need = model.approxBytes + 50L * MB
        val free = dir.usableSpace
        if (free < need) {
            throw AsrException(
                "Not enough storage. About ${need / MB} MB is needed, but only ${free / MB} MB is free."
            )
        }

        cancelled = false
        val part = File(dir, model.fileName + ".part")
        part.delete()
        val target = File(dir, model.fileName)

        val conn = URL(model.url).openConnection() as HttpURLConnection
        active = conn
        try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 30_000
            conn.readTimeout = 60_000
            val code = conn.responseCode
            if (code != 200) {
                throw AsrException("The download server answered with error $code.")
            }
            val declared = conn.contentLengthLong
            val total = if (declared > 0L) declared else model.approxBytes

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
            if (declared <= 0L && done < model.approxBytes * 9 / 10) {
                throw AsrException("The file looks too small ($done bytes). Please try again.")
            }
            target.delete()
            if (!part.renameTo(target)) {
                throw AsrException("The file could not be saved.")
            }
        } catch (e: AsrException) {
            part.delete()
            throw e
        } catch (e: UnknownHostException) {
            part.delete()
            throw AsrException("No internet connection (cannot reach huggingface.co).")
        } catch (e: SecurityException) {
            part.delete()
            throw AsrException("The app has no internet permission.")
        } catch (e: Exception) {
            part.delete()
            if (cancelled) throw AsrException("Cancelled.")
            val message = e.message ?: e.javaClass.simpleName
            if (message.contains("No space", ignoreCase = true)) {
                throw AsrException("The phone ran out of storage during the download.")
            }
            throw AsrException("The download failed: $message")
        } finally {
            active = null
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // ignore
            }
        }
    }
}

private val OmBlue = Color(0xFF2D8CFF)
private val OmCard = Color(0xFF0F2F70)
private val OmDark = Color(0xFF0A1A44)
private val OmOk = Color(0xFF6BE3A0)
private val OmWarn = Color(0xFFFFC857)
private val OmSoft = Color(0xFFB8D4FF)

private fun mbText(bytes: Long): String = "${bytes / MB} MB"

@Composable
fun OfflineModelPanel() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var refresh by remember { mutableStateOf(0) }
    var downloadingId by remember { mutableStateOf<String?>(null) }
    var doneBytes by remember { mutableStateOf(0L) }
    var totalBytes by remember { mutableStateOf(0L) }
    var message by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<WhisperModelInfo?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    val installedIds = remember(refresh) {
        WhisperModels.all.filter { WhisperModels.isInstalled(context, it) }.map { it.id }.toSet()
    }
    val freeText = remember(refresh) { mbText(WhisperModels.freeBytes(context)) }

    fun startDownload(model: WhisperModelInfo) {
        message = null
        isError = false
        downloadingId = model.id
        doneBytes = 0L
        totalBytes = model.approxBytes
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    WhisperModels.download(context, model) { done, total ->
                        doneBytes = done
                        totalBytes = total
                    }
                }
                message = "${model.title} model is ready."
                isError = false
            } catch (e: AsrException) {
                message = e.message
                isError = true
            } catch (e: kotlinx.coroutines.CancellationException) {
                WhisperModels.abort()
                message = "Cancelled."
                isError = true
            } catch (e: Exception) {
                message = "Something went wrong: ${e.message}"
                isError = true
            } finally {
                downloadingId = null
                refresh += 1
            }
        }
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(OmDark)
            .border(1.dp, OmBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Offline models (download once, no key)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "A model is the \"brain\" that listens to speech. It is downloaded once and kept on this phone. Free space now: $freeText.",
            color = OmSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        WhisperModels.all.forEach { model ->
            val installed = model.id in installedIds
            val busy = downloadingId == model.id
            Spacer(modifier = Modifier.height(10.dp))
            val cardShape = RoundedCornerShape(12.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(OmCard)
                    .border(1.dp, if (installed) OmOk else OmBlue.copy(alpha = 0.6f), cardShape)
                    .padding(12.dp)
            ) {
                Text(
                    text = "${model.title}  •  ${mbText(model.approxBytes)}" + if (installed) "  ✅ installed" else "",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "${model.note} Needs about ${model.ramMb} MB of memory while working.",
                    color = OmSoft,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
                if (busy) {
                    val percent = if (totalBytes > 0L) (doneBytes * 100L / totalBytes).toInt() else 0
                    Text(
                        text = "Downloading… ${mbText(doneBytes)} of ${mbText(totalBytes)} ($percent%)",
                        color = Color.White,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    OmChip(
                        text = "Cancel",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            WhisperModels.abort()
                            job?.cancel()
                        }
                    )
                } else if (installed) {
                    Spacer(modifier = Modifier.height(6.dp))
                    OmChip(
                        text = "Delete from phone",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            WhisperModels.delete(context, model)
                            message = "${model.title} model was deleted."
                            isError = false
                            refresh += 1
                        }
                    )
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                    OmChip(
                        text = "Download",
                        modifier = Modifier.fillMaxWidth(),
                        enabled = downloadingId == null,
                        onClick = { ask = model }
                    )
                }
            }
        }

        val text = message
        if (text != null) {
            Text(
                text = (if (isError) "⚠ " else "✅ ") + text,
                color = if (isError) OmWarn else OmOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
        Text(
            text = "Models are downloaded from huggingface.co (the whisper.cpp project). Making captions with them comes in a later step.",
            color = OmSoft,
            fontSize = 11.sp,
            modifier = Modifier.padding(top = 6.dp)
        )
    }

    val pending = ask
    if (pending != null) {
        AlertDialog(
            onDismissRequest = { ask = null },
            containerColor = OmDark,
            title = { Text("Download the ${pending.title} model?", color = Color.White) },
            text = {
                Text(
                    text = "Model: Whisper ${pending.title} (multilingual)\n" +
                        "Languages: about 100 languages including Bengali and English. " +
                        "How good the Bengali is has not been tested yet.\n" +
                        "Download size: about ${mbText(pending.approxBytes)} (use Wi-Fi if you can)\n" +
                        "Storage needed: about ${mbText(pending.approxBytes + 50L * MB)}, free now: $freeText\n" +
                        "From: huggingface.co\n" +
                        "After this, recognition will work without internet.",
                    color = OmSoft
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    ask = null
                    startDownload(pending)
                }) { Text("Yes, download", color = OmOk) }
            },
            dismissButton = {
                TextButton(onClick = { ask = null }) { Text("Cancel", color = OmSoft) }
            }
        )
    }
}

@Composable
private fun OmChip(
    text: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val chipShape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(chipShape)
            .background(if (enabled) OmBlue else OmCard)
            .border(1.dp, OmBlue.copy(alpha = 0.6f), chipShape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) Color.White else OmSoft,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}
