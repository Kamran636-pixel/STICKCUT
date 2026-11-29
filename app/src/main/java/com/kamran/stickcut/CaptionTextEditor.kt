package com.kamran.stickcut

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---------------------------------------------------------------------------
// Step 96: caption text editor.
// It works on ImportedCaptionStore.state.cues and does not change CaptionFile.kt.
// Rule: word times are never invented. If the number of words changes, the word
// times of that caption are dropped and the caption keeps one time for the whole line.
// Splitting a caption that has no word times shares its time by letters (an estimate).
// ---------------------------------------------------------------------------

object CaptionTextEdit {

    const val FAILED = 0
    const val SAME = 1
    const val SAVED = 2
    const val TIMES_KEPT = 3
    const val TIMES_DROPPED = 4

    private const val MAX_STEPS = 50

    private val undoStack = ArrayList<List<CaptionCue>>()
    private val redoStack = ArrayList<List<CaptionCue>>()
    private var base: List<CaptionCue>? = null

    var undoCount by mutableStateOf(0)
        private set
    var redoCount by mutableStateOf(0)
        private set

    private fun refresh() {
        undoCount = undoStack.size
        redoCount = redoStack.size
    }

    // A new caption file or a new auto caption starts a fresh history.
    private fun syncBase() {
        val current = ImportedCaptionStore.state.originalCues
        if (base !== current) {
            undoStack.clear()
            redoStack.clear()
            base = current
            refresh()
        }
    }

    private fun commit(newCues: List<CaptionCue>) {
        syncBase()
        undoStack.add(ImportedCaptionStore.state.cues)
        if (undoStack.size > MAX_STEPS) undoStack.removeAt(0)
        redoStack.clear()
        ImportedCaptionStore.state =
            ImportedCaptionStore.state.copy(cues = newCues.sortedBy { it.startMs })
        refresh()
    }

    fun undo() {
        syncBase()
        if (undoStack.isEmpty()) return
        redoStack.add(ImportedCaptionStore.state.cues)
        val previous = undoStack.removeAt(undoStack.lastIndex)
        ImportedCaptionStore.state = ImportedCaptionStore.state.copy(cues = previous)
        refresh()
    }

    fun redo() {
        syncBase()
        if (redoStack.isEmpty()) return
        undoStack.add(ImportedCaptionStore.state.cues)
        val next = redoStack.removeAt(redoStack.lastIndex)
        ImportedCaptionStore.state = ImportedCaptionStore.state.copy(cues = next)
        refresh()
    }

    private fun newId(cues: List<CaptionCue>): Long = (cues.maxOfOrNull { it.id } ?: 0L) + 1L

    // Changes the text of one caption (see the rule at the top).
    fun setText(id: Long, text: String): Int {
        val cues = ImportedCaptionStore.state.cues
        val cue = cues.firstOrNull { it.id == id } ?: return FAILED
        val clean = CaptionFileParser.cleanText(text).take(CaptionFileParser.MAX_TEXT_CHARS).trim()
        if (clean.isEmpty()) return FAILED
        if (clean == cue.text) return SAME
        val tokens = clean.split(' ').filter { it.isNotEmpty() }
        val keep = cue.words.isNotEmpty() && tokens.size == cue.words.size
        val newWords = if (keep) {
            cue.words.mapIndexed { i, w -> CaptionWord(tokens[i], w.startMs, w.endMs) }
        } else {
            emptyList()
        }
        commit(
            cues.map {
                if (it.id == id) CaptionCue(id, it.startMs, it.endMs, clean, newWords) else it
            }
        )
        return when {
            keep -> TIMES_KEPT
            cue.words.isNotEmpty() -> TIMES_DROPPED
            else -> SAVED
        }
    }

    // The new caption starts with the word at wordIndex (1 or more).
    fun splitBefore(id: Long, wordIndex: Int): Boolean {
        val cues = ImportedCaptionStore.state.cues
        val cue = cues.firstOrNull { it.id == id } ?: return false
        val texts = if (cue.words.isNotEmpty()) {
            cue.words.map { it.text }
        } else {
            cue.text.split(' ').filter { it.isNotEmpty() }
        }
        if (wordIndex < 1 || wordIndex >= texts.size) return false
        if (cue.endMs - cue.startMs < 2L) return false

        val firstTexts = texts.subList(0, wordIndex)
        val secondTexts = texts.subList(wordIndex, texts.size)
        val splitAt: Long = if (cue.words.isNotEmpty()) {
            cue.words[wordIndex].startMs
        } else {
            val lettersA = firstTexts.sumOf { it.length.coerceAtLeast(1) }.toLong()
            val lettersAll = texts.sumOf { it.length.coerceAtLeast(1) }.toLong().coerceAtLeast(1L)
            cue.startMs + (cue.endMs - cue.startMs) * lettersA / lettersAll
        }.coerceIn(cue.startMs + 1L, cue.endMs - 1L)

        val firstWords = if (cue.words.isNotEmpty()) cue.words.subList(0, wordIndex) else emptyList()
        val secondWords = if (cue.words.isNotEmpty()) cue.words.subList(wordIndex, cue.words.size) else emptyList()
        val first = CaptionCue(cue.id, cue.startMs, splitAt, firstTexts.joinToString(" "), firstWords)
        val second = CaptionCue(newId(cues), splitAt, cue.endMs, secondTexts.joinToString(" "), secondWords)
        commit(cues.filter { it.id != id } + first + second)
        return true
    }

    // Joins the caption with the next one. Word times are kept only if both have them.
    fun mergeWithNext(id: Long): Boolean {
        val cues = ImportedCaptionStore.state.cues
        val index = cues.indexOfFirst { it.id == id }
        if (index < 0 || index >= cues.lastIndex) return false
        val a = cues[index]
        val b = cues[index + 1]
        val words = if (a.words.isNotEmpty() && b.words.isNotEmpty()) a.words + b.words else emptyList()
        val text = (a.text + " " + b.text).take(CaptionFileParser.MAX_TEXT_CHARS)
        val keepWords = if (words.isNotEmpty() && words.joinToString(" ") { it.text } == text) words else emptyList()
        val merged = CaptionCue(a.id, a.startMs, maxOf(a.endMs, b.endMs), text, keepWords)
        commit(cues.filter { it.id != a.id && it.id != b.id } + merged)
        return true
    }

    fun delete(id: Long): Boolean {
        val cues = ImportedCaptionStore.state.cues
        if (cues.none { it.id == id }) return false
        commit(cues.filter { it.id != id })
        return true
    }

    // Replaces text in all captions. Returns the number of captions that changed.
    fun replaceAll(find: String, with: String): Int {
        if (find.isEmpty()) return 0
        val cues = ImportedCaptionStore.state.cues
        var changed = 0
        val updated = cues.map { cue ->
            if (!cue.text.contains(find)) return@map cue
            changed += 1
            val wordLevel = cue.words.isNotEmpty() && !find.contains(' ')
            if (wordLevel) {
                val newTexts = cue.words.map { it.text.replace(find, with) }
                val safe = newTexts.all { it.isNotBlank() && !it.contains(' ') }
                if (safe) {
                    val words = cue.words.mapIndexed { i, w -> CaptionWord(newTexts[i], w.startMs, w.endMs) }
                    return@map CaptionCue(cue.id, cue.startMs, cue.endMs, newTexts.joinToString(" "), words)
                }
            }
            val text = CaptionFileParser.cleanText(cue.text.replace(find, with))
                .take(CaptionFileParser.MAX_TEXT_CHARS)
            if (text.isEmpty()) cue else CaptionCue(cue.id, cue.startMs, cue.endMs, text, emptyList())
        }
        if (changed > 0) commit(updated)
        return changed
    }
}

private val CeBlue = Color(0xFF2D8CFF)
private val CeCard = Color(0xFF0F2F70)
private val CeDark = Color(0xFF0A1A44)
private val CeOk = Color(0xFF6BE3A0)
private val CeWarn = Color(0xFFFFC857)
private val CeSoft = Color(0xFFB8D4FF)

private const val CE_PAGE = 15

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CaptionTextEditorPanel() {
    val state = ImportedCaptionStore.state
    val cues = state.cues
    if (cues.isEmpty()) return

    var page by remember { mutableStateOf(0) }
    var selectedId by remember { mutableStateOf<Long?>(null) }
    var draft by remember { mutableStateOf("") }
    var findText by remember { mutableStateOf("") }
    var replaceText by remember { mutableStateOf("") }
    var note by remember { mutableStateOf<String?>(null) }
    var noteIsError by remember { mutableStateOf(false) }

    fun say(text: String, error: Boolean = false) {
        note = text
        noteIsError = error
    }

    val pages = ((cues.size + CE_PAGE - 1) / CE_PAGE).coerceAtLeast(1)
    val safePage = page.coerceIn(0, pages - 1)
    val from = safePage * CE_PAGE
    val shown = cues.subList(from, minOf(from + CE_PAGE, cues.size))
    val selected = cues.firstOrNull { it.id == selectedId }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp)
            .clip(shape)
            .background(CeDark)
            .border(1.dp, CeBlue.copy(alpha = 0.5f), shape)
            .padding(14.dp)
    ) {
        Text(
            text = "Edit captions",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "${cues.size} captions. Tap one to fix its words, split it, join it or delete it.",
            color = CeSoft,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp)
        )

        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val canUndo = CaptionTextEdit.undoCount > 0
            val canRedo = CaptionTextEdit.redoCount > 0
            CeChip(
                text = "↩ Undo (${CaptionTextEdit.undoCount})",
                modifier = Modifier.weight(1f),
                enabled = canUndo,
                onClick = {
                    CaptionTextEdit.undo()
                    selectedId = null
                    say("Undone.")
                }
            )
            CeChip(
                text = "↪ Redo (${CaptionTextEdit.redoCount})",
                modifier = Modifier.weight(1f),
                enabled = canRedo,
                onClick = {
                    CaptionTextEdit.redo()
                    selectedId = null
                    say("Done again.")
                }
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CeChip(
                text = "◀",
                modifier = Modifier.weight(1f),
                enabled = safePage > 0,
                onClick = { page = safePage - 1 }
            )
            Text(
                text = "Page ${safePage + 1} of $pages",
                color = Color.White,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(2f)
            )
            CeChip(
                text = "▶",
                modifier = Modifier.weight(1f),
                enabled = safePage < pages - 1,
                onClick = { page = safePage + 1 }
            )
        }

        shown.forEachIndexed { offset, cue ->
            val number = from + offset + 1
            val isSelected = cue.id == selectedId
            val rowShape = RoundedCornerShape(12.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .clip(rowShape)
                    .background(if (isSelected) CeBlue.copy(alpha = 0.35f) else CeCard)
                    .border(1.dp, if (isSelected) Color.White else CeBlue.copy(alpha = 0.4f), rowShape)
                    .clickable {
                        selectedId = cue.id
                        draft = cue.text
                        note = null
                    }
                    .padding(10.dp)
            ) {
                Text(
                    text = "$number. ${CaptionFileParser.formatTime(cue.startMs)} → ${CaptionFileParser.formatTime(cue.endMs)}" +
                        if (cue.words.isNotEmpty()) "  • word times" else "  • line time only",
                    color = CeSoft,
                    fontSize = 11.sp
                )
                Text(text = cue.text, color = Color.White, fontSize = 14.sp)
            }
        }

        if (selected != null) {
            val chosen = selected
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "Fix the text of the chosen caption",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            CeField(
                value = draft,
                hint = "Caption text",
                onChange = { draft = it },
                modifier = Modifier.padding(top = 4.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CeChip(
                    text = "Save text",
                    selected = true,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        when (CaptionTextEdit.setText(chosen.id, draft)) {
                            CaptionTextEdit.FAILED -> say("The text cannot be empty.", true)
                            CaptionTextEdit.SAME -> say("Nothing changed.")
                            CaptionTextEdit.TIMES_KEPT -> say("Saved. The word times were kept.")
                            CaptionTextEdit.TIMES_DROPPED ->
                                say("Saved. The number of words changed, so this caption now uses one time for the whole line (no word times).")
                            else -> say("Saved.")
                        }
                    }
                )
                CeChip(
                    text = "Join with next",
                    modifier = Modifier.weight(1f),
                    onClick = {
                        if (CaptionTextEdit.mergeWithNext(chosen.id)) {
                            say("Joined with the next caption.")
                        } else {
                            say("This is the last caption, nothing to join.", true)
                        }
                    }
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            CeChip(
                text = "Delete this caption",
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    CaptionTextEdit.delete(chosen.id)
                    selectedId = null
                    say("Deleted. You can use Undo.")
                }
            )

            val pieces = if (chosen.words.isNotEmpty()) {
                chosen.words.map { it.text }
            } else {
                chosen.text.split(' ').filter { it.isNotEmpty() }
            }
            if (pieces.size > 1) {
                Text(
                    text = "Split: tap the word where the NEW caption should start" +
                        if (chosen.words.isEmpty()) " (this caption has no word times, so the split time is estimated by letters)." else ".",
                    color = CeSoft,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    pieces.forEachIndexed { index, word ->
                        if (index >= 1) {
                            CeChip(
                                text = "✂ $word",
                                onClick = {
                                    if (CaptionTextEdit.splitBefore(chosen.id, index)) {
                                        say("Split into two captions.")
                                    } else {
                                        say("This caption could not be split.", true)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Change a word in ALL captions",
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
        CeField(
            value = findText,
            hint = "Find",
            onChange = { findText = it },
            modifier = Modifier.padding(top = 4.dp)
        )
        CeField(
            value = replaceText,
            hint = "Replace with",
            onChange = { replaceText = it },
            modifier = Modifier.padding(top = 6.dp)
        )
        Spacer(modifier = Modifier.height(6.dp))
        CeChip(
            text = "Replace in all captions",
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (findText.isEmpty()) {
                    say("Type the word to find first.", true)
                } else {
                    val count = CaptionTextEdit.replaceAll(findText, replaceText)
                    selectedId = null
                    if (count == 0) say("That text was not found.", true) else say("Changed $count captions. You can use Undo.")
                }
            }
        )

        val text = note
        if (text != null) {
            Text(
                text = (if (noteIsError) "⚠ " else "✅ ") + text,
                color = if (noteIsError) CeWarn else CeOk,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
}

@Composable
private fun CeField(
    value: String,
    hint: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val fieldShape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(fieldShape)
            .background(CeCard)
            .border(1.dp, CeBlue.copy(alpha = 0.6f), fieldShape)
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        if (value.isEmpty()) {
            Text(text = hint, color = CeSoft.copy(alpha = 0.6f), fontSize = 14.sp)
        }
        BasicTextField(
            value = value,
            onValueChange = onChange,
            textStyle = TextStyle(color = Color.White, fontSize = 14.sp),
            cursorBrush = SolidColor(Color.White),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun CeChip(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val chipShape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(chipShape)
            .background(if (selected) CeBlue else CeCard)
            .border(
                if (selected) 2.dp else 1.dp,
                if (selected) Color.White else CeBlue.copy(alpha = 0.6f),
                chipShape
            )
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (enabled) Color.White else Color.White.copy(alpha = 0.35f),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}
