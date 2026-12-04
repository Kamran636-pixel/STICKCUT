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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import org.json.JSONArray

// ---------------------------------------------------------------------------
// Step 106: "Fix list". Your own list of "wrong word -> right word".
// - Kept on this phone only (SharedPreferences), at most 200 entries.
// - "Apply" replaces WHOLE words only (punctuation at the end of a word is kept).
// - Word times stay the same. If one word becomes several, its time is split equally.
// - It goes through CaptionTextEdit.commit, so the caption editor's Undo can take it back.
// - The wrong word must be one word (no spaces).
// ---------------------------------------------------------------------------

object WordFixStore {
    private const val PREFS = "stickcut_fix"
    private const val KEY = "pairs"
    const val MAX = 200

    fun load(context: Context): List<Pair<String, String>> {
        val text = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null) ?: return emptyList()
        return try {
            val array = JSONArray(text)
            val out = ArrayList<Pair<String, String>>()
            for (i in 0 until array.length()) {
                val item = array.optJSONArray(i) ?: continue
                val wrong = item.optString(0, "")
                val right = item.optString(1, "")
                if (wrong.isNotEmpty() && right.isNotEmpty()) out.add(Pair(wrong, right))
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, pairs: List<Pair<String, String>>) {
        val array = JSONArray()
        for (p in pairs.take(MAX)) {
            val item = JSONArray()
            item.put(p.first)
            item.put(p.second)
            array.put(item)
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY, array.toString())
            .apply()
    }
}

object WordFix {
    private const val TAIL = "।,.?!;:\"'”“’‘)(-–—"

    private fun splitTail(word: String): Pair<String, String> {
        var end = word.length
        while (end > 0 && TAIL.indexOf(word[end - 1]) >= 0) end -= 1
        return Pair(word.substring(0, end), word.substring(end))
    }

    // Returns the new captions and the number of replaced words.
    fun applyTo(cues: List<CaptionCue>, pairs: List<Pair<String, String>>): Pair<List<CaptionCue>, Int> {
        val map = HashMap<String, String>()
        for (p in pairs) {
            val wrong = p.first.trim()
            val right = p.second.trim()
            if (wrong.isNotEmpty() && right.isNotEmpty() && !wrong.contains(' ')) map[wrong] = right
        }
        if (map.isEmpty()) return Pair(cues, 0)
        var count = 0
        val out = cues.map { cue ->
            if (cue.words.isNotEmpty()) {
                var changedHere = false
                val newWords = ArrayList<CaptionWord>()
                for (w in cue.words) {
                    val parts = splitTail(w.text)
                    val fixed = if (parts.first.isNotEmpty()) map[parts.first] else null
                    val tokens = fixed?.split(' ')?.filter { it.isNotEmpty() }
                    if (fixed == null || tokens == null || tokens.isEmpty()) {
                        newWords.add(w)
                        continue
                    }
                    changedHere = true
                    count += 1
                    if (tokens.size == 1) {
                        newWords.add(CaptionWord(tokens[0] + parts.second, w.startMs, w.endMs))
                    } else {
                        val total = (w.endMs - w.startMs).coerceAtLeast(tokens.size * 2L)
                        val step = total / tokens.size
                        for ((i, t) in tokens.withIndex()) {
                            val s = w.startMs + step * i
                            val e = if (i == tokens.size - 1) w.startMs + total else s + step
                            val text = if (i == tokens.size - 1) t + parts.second else t
                            newWords.add(CaptionWord(text, s, e))
                        }
                    }
                }
                if (!changedHere) {
                    cue
                } else {
                    CaptionCue(cue.id, cue.startMs, cue.endMs, newWords.joinToString(" ") { it.text }, newWords)
                }
            } else {
                var changedHere = false
                val pieces = cue.text.split(' ').map { piece ->
                    val parts = splitTail(piece)
                    val fixed = if (parts.first.isNotEmpty()) map[parts.first] else null
                    if (fixed != null) {
                        changedHere = true
                        count += 1
                        fixed + parts.second
                    } else {
                        piece
                    }
                }
                if (!changedHere) {
                    cue
                } else {
                    val text = CaptionFileParser.cleanText(pieces.joinToString(" "))
                        .take(CaptionFileParser.MAX_TEXT_CHARS)
                    if (text.isEmpty()) cue else CaptionCue(cue.id, cue.startMs, cue.endMs, text, emptyList())
                }
            }
        }
        return Pair(out, count)
    }
}

private val WfBlue = Color(0xFF2D8CFF)
private val WfCard = Color(0xFF0F2F70)
private val WfDark = Color(0xFF0A1A44)
private val WfOk = Color(0xFF6BE3A0)
private val WfWarn = Color(0xFFFFC857)
private val WfSoft = Color(0xFFB8D4FF)

@Composable
fun WordFixPanel() {
    val context = LocalContext.current
    var pairs by remember { mutableStateOf(WordFixStore.load(context)) }
    var wrong by remember { mutableStateOf("") }
    var right by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    fun say(text: String, error: Boolean = false) {
        note = text
        isError = error
    }

    fun add() {
        val w = wrong.trim()
        val r = right.trim()
        if (w.isEmpty() || r.isEmpty()) {
            say("Write both the wrong word and the right word.", true)
            return
        }
        if (w.contains(' ')) {
            say("The wrong word must be one word (no spaces).", true)
            return
        }
        if (w == r) {
            say("Both words are the same.", true)
            return
        }
        if (pairs.size >= WordFixStore.MAX) {
            say("The list is full (${WordFixStore.MAX}). Delete some first.", true)
            return
        }
        val next = pairs.filter { it.first != w } + Pair(w, r)
        pairs = next
        WordFixStore.save(context, next)
        wrong = ""
        right = ""
        say("Added.")
    }

    fun apply() {
        val cues = ImportedCaptionStore.state.cues
        if (cues.isEmpty()) {
            say("There are no captions yet.", true)
            return
        }
        if (pairs.isEmpty()) {
            say("The list is empty.", true)
            return
        }
        val result = WordFix.applyTo(cues, pairs)
        if (result.second == 0) {
            say("No word matched the list.")
            return
        }
        CaptionTextEdit.commit(result.first)
        say("${result.second} words were replaced. You can take it back with Undo in the caption editor.")
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(WfDark)
            .border(1.dp, WfBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Fix list (wrong word → right word)",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Your own list, kept on this phone. \"Apply\" replaces whole words only, word times stay the same.",
            color = WfSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = wrong,
            onValueChange = { wrong = it },
            singleLine = true,
            label = { Text("Wrong word (as it appears)") },
            colors = wfFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(6.dp))
        OutlinedTextField(
            value = right,
            onValueChange = { right = it },
            singleLine = true,
            label = { Text("Right word") },
            colors = wfFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            WfChip(text = "Add to the list", selected = true, modifier = Modifier.weight(1f), onClick = { add() })
            WfChip(text = "Apply to captions", modifier = Modifier.weight(1f), onClick = { apply() })
        }

        if (pairs.isNotEmpty()) {
            Text(
                text = "List (${pairs.size}):",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 10.dp)
            )
            pairs.forEach { p ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${p.first}  →  ${p.second}",
                        color = Color.White,
                        fontSize = 13.sp,
                        modifier = Modifier.weight(1f)
                    )
                    WfChip(
                        text = "✕",
                        modifier = Modifier.width(48.dp),
                        onClick = {
                            val next = pairs.filter { it != p }
                            pairs = next
                            WordFixStore.save(context, next)
                        }
                    )
                }
            }
        }

        val text = note
        if (text != null) {
            Text(
                text = (if (isError) "⚠ " else "✅ ") + text,
                color = if (isError) WfWarn else WfOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
}

@Composable
private fun wfFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    cursorColor = Color.White,
    focusedBorderColor = WfBlue,
    unfocusedBorderColor = WfBlue.copy(alpha = 0.5f),
    focusedLabelColor = WfSoft,
    unfocusedLabelColor = WfSoft
)

@Composable
private fun WfChip(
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
            .background(if (selected) WfBlue else WfCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else WfBlue.copy(alpha = 0.6f),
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
