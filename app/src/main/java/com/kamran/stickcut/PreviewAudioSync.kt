package com.kamran.stickcut

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs

// ---------------------------------------------------------------------------
// Step 102: the AUDIO is the master clock while it plays.
// - While playing, if the preview clock differs from the audio by more than 120 ms,
//   the preview clock is moved to the audio (onCorrect). The audio is NOT moved.
// - The audio is moved only when the user jumps (slider, Previous, Next, loop) or
//   scrubs while paused. After a move, nothing is corrected for 0.7 s.
// Assumption: the preview time is the project time, where the audios follow one another
// (the same rule that was used when the captions were made).
// ---------------------------------------------------------------------------

private class PreviewAudioEngine(private val context: Context) {

    private var player: MediaPlayer? = null
    private var ready = false
    private var index = -1
    private var failedIndex = -1
    private var wantPlay = false
    private var wantLocal = 0L
    private var lastClock = -1L
    private var lastTickMs = 0L
    private var lastPlaying = false
    private var cooldownUntil = 0L

    var onError: (String) -> Unit = {}

    fun release() {
        val p = player
        player = null
        ready = false
        index = -1
        if (p != null) {
            try {
                p.setOnPreparedListener(null)
                p.setOnErrorListener(null)
                p.setOnCompletionListener(null)
                p.release()
            } catch (e: Exception) {
                // ignore
            }
        }
    }

    private fun open(uri: Uri, target: Int) {
        release()
        index = target
        try {
            val p = MediaPlayer()
            player = p
            p.setDataSource(context, uri)
            p.setOnErrorListener { _, _, _ ->
                failedIndex = target
                onError("The audio could not be played in the preview.")
                release()
                true
            }
            p.setOnPreparedListener { mp ->
                ready = true
                try {
                    mp.seekTo(wantLocal.toInt())
                    if (wantPlay) mp.start()
                    cooldownUntil = SystemClock.elapsedRealtime() + 700L
                } catch (e: Exception) {
                    failedIndex = target
                    onError("The audio could not be started in the preview.")
                }
            }
            p.prepareAsync()
        } catch (e: Exception) {
            failedIndex = target
            onError("The audio could not be opened: ${e.message ?: e.javaClass.simpleName}")
            release()
        }
    }

    // Called every 120 ms. positionMs is the preview clock.
    fun sync(
        uris: List<Uri>,
        durations: List<Long>,
        positionMs: Long,
        playing: Boolean,
        correct: (Long) -> Unit
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        val expected = when {
            lastClock < 0L -> positionMs
            lastPlaying -> lastClock + (nowMs - lastTickMs)
            else -> lastClock
        }
        val userJump = lastClock >= 0L && abs(positionMs - expected) > 500L
        lastClock = positionMs
        lastTickMs = nowMs
        lastPlaying = playing
        wantPlay = playing

        var offset = 0L
        var target = -1
        var local = 0L
        for (i in uris.indices) {
            val length = if (durations[i] > 0L) durations[i] else Long.MAX_VALUE / 4
            if (positionMs >= offset && positionMs < offset + length) {
                target = i
                local = positionMs - offset
                break
            }
            offset += length
        }
        wantLocal = local

        if (target < 0) {
            // The preview is past the end of the audio.
            val p0 = player
            if (p0 != null && ready) {
                try {
                    if (p0.isPlaying) p0.pause()
                } catch (e: Exception) {
                    // ignore
                }
            }
            return
        }
        if (target == failedIndex) return
        if (target != index) {
            open(uris[target], target)
            return
        }
        val p = player ?: return
        if (!ready) return
        try {
            val audioPos = p.currentPosition.toLong()
            if (userJump) {
                p.seekTo(local.toInt())
                cooldownUntil = nowMs + 700L
            } else if (nowMs >= cooldownUntil) {
                if (playing) {
                    if (abs(audioPos - local) > 120L) {
                        val global = offset + audioPos
                        correct(global)
                        lastClock = global
                        lastTickMs = nowMs
                    }
                } else if (abs(audioPos - local) > 150L) {
                    p.seekTo(local.toInt())
                    cooldownUntil = nowMs + 400L
                }
            }
            if (playing && !p.isPlaying) p.start()
            if (!playing && p.isPlaying) p.pause()
        } catch (e: Exception) {
            // ignore one bad moment
        }
    }
}

@Composable
fun PreviewAudioSync(
    positionProvider: () -> Long,
    onCorrect: (Long) -> Unit,
    playing: Boolean
) {
    val context = LocalContext.current
    val audios = ProjectStore.audios
    val engine = remember { PreviewAudioEngine(context) }
    var errorText by remember { mutableStateOf<String?>(null) }
    engine.onError = { errorText = it }

    DisposableEffect(Unit) {
        onDispose { engine.release() }
    }

    val uris = audios.map { it.uri }
    val durations = audios.map { it.durationMs }
    val latestPlaying by rememberUpdatedState(playing)
    val latestProvider by rememberUpdatedState(positionProvider)
    val latestCorrect by rememberUpdatedState(onCorrect)

    LaunchedEffect(uris, durations) {
        errorText = null
        while (true) {
            engine.sync(uris, durations, latestProvider(), latestPlaying) { latestCorrect(it) }
            delay(120)
        }
    }

    val text = errorText
    if (text != null) {
        Text(
            text = "⚠ $text",
            color = Color(0xFFFFC857),
            fontSize = 12.sp,
            modifier = Modifier.padding(bottom = 6.dp)
        )
    }
}
