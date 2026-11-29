package com.kamran.stickcut

import android.media.MediaPlayer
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// Step 99: a simple audio player inside Caption Studio.
// It plays the project's voiceover with MediaPlayer. It does not change any caption.
// While it plays, it shows the caption and the word at that moment, so the user can
// compare what is heard with what is written.
// ---------------------------------------------------------------------------

private val SuBlue = Color(0xFF2D8CFF)
private val SuCard = Color(0xFF0F2F70)
private val SuDark = Color(0xFF0A1A44)
private val SuOk = Color(0xFF6BE3A0)
private val SuWarn = Color(0xFFFFC857)
private val SuSoft = Color(0xFFB8D4FF)

private fun suClock(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    val minutes = total / 60_000L
    val seconds = (total / 1000L) % 60L
    val tenth = (total % 1000L) / 100L
    return "$minutes:" + seconds.toString().padStart(2, '0') + "." + tenth
}

@Composable
fun StudioAudioPanel() {
    val context = LocalContext.current
    val audios = ProjectStore.audios
    if (audios.isEmpty()) return

    var audioIndex by remember { mutableStateOf(0) }
    val holder = remember { arrayOfNulls<MediaPlayer>(1) }
    var ready by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0L) }
    var duration by remember { mutableStateOf(0L) }
    var error by remember { mutableStateOf<String?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableStateOf(0f) }

    val safeIndex = audioIndex.coerceIn(0, audios.size - 1)
    val audio = audios[safeIndex]

    fun release() {
        val p = holder[0]
        holder[0] = null
        if (p != null) {
            try {
                p.setOnPreparedListener(null)
                p.setOnCompletionListener(null)
                p.setOnErrorListener(null)
                p.release()
            } catch (e: Exception) {
                // ignore
            }
        }
        ready = false
        loading = false
        playing = false
        position = 0L
        duration = 0L
    }

    DisposableEffect(Unit) {
        onDispose { release() }
    }

    // Loads the chosen audio. If startAt is given, playing starts there.
    fun load(startAt: Long?) {
        release()
        error = null
        loading = true
        try {
            val p = MediaPlayer()
            holder[0] = p
            p.setDataSource(context, audio.uri)
            p.setOnErrorListener { _, _, _ ->
                error = "The audio could not be played."
                release()
                true
            }
            p.setOnCompletionListener {
                playing = false
                position = 0L
                try {
                    it.seekTo(0)
                } catch (e: Exception) {
                    // ignore
                }
            }
            p.setOnPreparedListener { mp ->
                ready = true
                loading = false
                duration = mp.duration.toLong().coerceAtLeast(0L)
                if (startAt != null) {
                    try {
                        mp.seekTo(startAt.coerceIn(0L, duration).toInt())
                        mp.start()
                        playing = true
                    } catch (e: Exception) {
                        error = "The audio could not be played."
                    }
                }
            }
            p.prepareAsync()
        } catch (e: Exception) {
            error = "The audio could not be opened: ${e.message ?: e.javaClass.simpleName}"
            release()
        }
    }

    fun togglePlay() {
        val p = holder[0]
        if (p == null || !ready) {
            if (!loading) load(0L)
            return
        }
        try {
            if (p.isPlaying) {
                p.pause()
                playing = false
            } else {
                p.start()
                playing = true
            }
        } catch (e: Exception) {
            error = "The audio could not be played."
        }
    }

    fun jumpTo(ms: Long) {
        val p = holder[0]
        if (p == null || !ready) {
            if (!loading) load(ms)
            return
        }
        try {
            val target = ms.coerceIn(0L, duration)
            p.seekTo(target.toInt())
            position = target
        } catch (e: Exception) {
            error = "Could not move in the audio."
        }
    }

    LaunchedEffect(playing) {
        while (playing) {
            val p = holder[0]
            if (p != null) {
                try {
                    if (!dragging) position = p.currentPosition.toLong()
                } catch (e: Exception) {
                    // ignore
                }
            }
            delay(150)
        }
    }

    val offset = audios.take(safeIndex).sumOf { it.durationMs }
    val captionTime = position + offset
    val cues = ImportedCaptionStore.state.cues
    val cue = cues.firstOrNull { captionTime >= it.startMs && captionTime < it.endMs }
    var wordNow: String? = null
    if (cue != null && cue.words.isNotEmpty()) {
        for (w in cue.words) {
            if (w.startMs <= captionTime) wordNow = w.text else break
        }
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(SuDark)
            .border(1.dp, SuBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Listen (voiceover)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Plays your voiceover here, so you can hear it while you check the captions.",
            color = SuSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        if (audios.size > 1) {
            audios.forEachIndexed { index, a ->
                SuChip(
                    text = "${index + 1}. ${a.name}",
                    selected = index == safeIndex,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    onClick = {
                        if (index != audioIndex) {
                            audioIndex = index
                            release()
                        }
                    }
                )
            }
        } else {
            Text(
                text = "Audio: ${audio.name}",
                color = SuSoft,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        val shownDuration = if (duration > 0L) duration else audio.durationMs
        val sliderMax = shownDuration.coerceAtLeast(1L).toFloat()
        val sliderValue = if (dragging) dragValue else position.toFloat().coerceIn(0f, sliderMax)
        Slider(
            value = sliderValue,
            onValueChange = {
                dragging = true
                dragValue = it
            },
            onValueChangeFinished = {
                dragging = false
                jumpTo(dragValue.toLong())
            },
            valueRange = 0f..sliderMax,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = SuBlue,
                inactiveTrackColor = SuCard
            )
        )
        Text(
            text = "${suClock(if (dragging) dragValue.toLong() else position)} / ${suClock(shownDuration)}",
            color = Color.White,
            fontSize = 12.sp
        )

        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SuChip(
                text = "⏪ 5 s",
                modifier = Modifier.weight(1f),
                onClick = { jumpTo(position - 5000L) }
            )
            SuChip(
                text = if (loading) "Loading…" else if (playing) "⏸ Pause" else "▶ Play",
                selected = true,
                modifier = Modifier.weight(1.4f),
                onClick = { togglePlay() }
            )
            SuChip(
                text = "5 s ⏩",
                modifier = Modifier.weight(1f),
                onClick = { jumpTo(position + 5000L) }
            )
        }

        val err = error
        if (err != null) {
            Text(
                text = "⚠ $err",
                color = SuWarn,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        if (cues.isEmpty()) {
            Text(
                text = "No captions yet. Make or import captions to see them here while you listen.",
                color = SuSoft,
                fontSize = 12.sp
            )
        } else {
            Text(
                text = "Caption at this moment:",
                color = SuSoft,
                fontSize = 12.sp
            )
            Text(
                text = cue?.text ?: "(no caption here)",
                color = if (cue != null) Color.White else SuWarn,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
            if (wordNow != null) {
                Text(
                    text = "Word now: $wordNow",
                    color = SuOk,
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun SuChip(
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
            .background(if (selected) SuBlue else SuCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else SuBlue.copy(alpha = 0.6f),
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
