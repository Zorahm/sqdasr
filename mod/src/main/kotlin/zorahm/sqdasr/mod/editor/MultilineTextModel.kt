package zorahm.sqdasr.mod.editor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

fun interface TextMeasurer {
    fun width(str: String): Int
}

/**
 * One wrapped visual row referencing logical indices in the source string.
 * - `[startIndex, displayEndIndex)` is the rendered slice (excluding a single trailing wrap space).
 * - `[startIndex, endIndex)` covers the full logical slice owned by this visual line.
 */
data class VisualLine(
    val startIndex: Int,
    val endIndex: Int,
    val displayEndIndex: Int,
) {
    fun displayText(source: String): String = source.substring(startIndex, displayEndIndex)
}

data class VisualCursorPos(
    val lineIndex: Int,
    val xPx: Int,
)

data class AsrApplyResult(
    val insertedStart: Int,
    val insertedEnd: Int,
    val insertedText: String,
)

/**
 * Pure-Kotlin multiline chat editor state with word wrapping, selection, mouse hit-testing,
 * Unicode word navigation, grouped typing Undo/Redo, atomic ASR history steps,
 * and smart targeted selection replacement.
 */
class MultilineTextModel(
    initialText: String = "",
    initialCursor: Int = initialText.length,
    initialAnchor: Int = initialCursor,
    val maxLength: Int = DEFAULT_MAX_LENGTH,
) {
    private data class Snapshot(
        val text: String,
        val cursor: Int,
        val selectionAnchor: Int,
    )

    private enum class EditGroupKind {
        NONE,
        TYPING,
        DELETING,
    }

    var text: String = WordBoundaries.sanitizeForMinecraftChat(initialText).take(maxLength)
        private set

    var cursor: Int = initialCursor.coerceIn(0, text.length)
        private set

    var selectionAnchor: Int = initialAnchor.coerceIn(0, text.length)
        private set

    private var preferredVisualX: Int? = null

    private val undoStack = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()
    private var lastGroupKind: EditGroupKind = EditGroupKind.NONE
    private var lastEditTimeMs: Long = 0L

    val hasSelection: Boolean get() = cursor != selectionAnchor
    val selectionStart: Int get() = min(cursor, selectionAnchor)
    val selectionEnd: Int get() = max(cursor, selectionAnchor)
    val selectedText: String get() = if (hasSelection) text.substring(selectionStart, selectionEnd) else ""
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    // --- Word wrapping & visual layout ---

    fun wrapLines(maxWidthPx: Int, measurer: TextMeasurer): List<VisualLine> =
        wrapString(text, maxWidthPx, measurer)

    fun cursorToVisual(lines: List<VisualLine>, charIndex: Int, measurer: TextMeasurer): VisualCursorPos =
        indexToVisual(text, lines, charIndex, measurer)

    fun visualToCursor(lines: List<VisualLine>, lineIndex: Int, targetXPx: Int, measurer: TextMeasurer): Int =
        visualToIndex(text, lines, lineIndex, targetXPx, measurer)

    // --- Selection & cursor movement ---

    fun setCursorFromClick(index: Int, extendSelection: Boolean) {
        val clamped = index.coerceIn(0, text.length)
        cursor = clamped
        if (!extendSelection) {
            selectionAnchor = clamped
        }
        preferredVisualX = null
        sealUndoGroup()
    }

    fun dragSelectionTo(index: Int) {
        cursor = index.coerceIn(0, text.length)
        preferredVisualX = null
        sealUndoGroup()
    }

    fun selectWordAt(index: Int) {
        if (text.isEmpty()) {
            cursor = 0
            selectionAnchor = 0
            return
        }
        val range = WordBoundaries.selectWordRange(text, index)
        selectionAnchor = range.first
        cursor = range.last
        preferredVisualX = null
        sealUndoGroup()
    }

    fun selectAll() {
        selectionAnchor = 0
        cursor = text.length
        preferredVisualX = null
        sealUndoGroup()
    }

    fun moveLeft(extendSelection: Boolean, byWord: Boolean) {
        preferredVisualX = null
        sealUndoGroup()
        if (!extendSelection && hasSelection && !byWord) {
            cursor = selectionStart
            selectionAnchor = cursor
            return
        }
        val next = if (byWord) {
            WordBoundaries.findPrevWordBoundary(text, cursor)
        } else {
            (cursor - 1).coerceAtLeast(0)
        }
        cursor = next
        if (!extendSelection) selectionAnchor = next
    }

    fun moveRight(extendSelection: Boolean, byWord: Boolean) {
        preferredVisualX = null
        sealUndoGroup()
        if (!extendSelection && hasSelection && !byWord) {
            cursor = selectionEnd
            selectionAnchor = cursor
            return
        }
        val next = if (byWord) {
            WordBoundaries.findNextWordBoundary(text, cursor)
        } else {
            (cursor + 1).coerceAtMost(text.length)
        }
        cursor = next
        if (!extendSelection) selectionAnchor = next
    }

    fun moveVertical(deltaLines: Int, extendSelection: Boolean, lines: List<VisualLine>, measurer: TextMeasurer) {
        if (lines.isEmpty()) return
        sealUndoGroup()
        val current = indexToVisual(text, lines, cursor, measurer)
        val targetX = preferredVisualX ?: current.xPx
        preferredVisualX = targetX

        val targetLine = (current.lineIndex + deltaLines).coerceIn(0, lines.lastIndex)
        if (targetLine == current.lineIndex) {
            val edge = if (deltaLines < 0) 0 else text.length
            cursor = edge
            if (!extendSelection) selectionAnchor = edge
            return
        }
        val nextIdx = visualToIndex(text, lines, targetLine, targetX, measurer)
        cursor = nextIdx
        if (!extendSelection) selectionAnchor = nextIdx
    }

    fun moveLineHome(extendSelection: Boolean, lines: List<VisualLine>, toDocumentStart: Boolean = false) {
        preferredVisualX = null
        sealUndoGroup()
        val target = if (toDocumentStart || lines.isEmpty()) {
            0
        } else {
            val lineIdx = findVisualLineForIndex(lines, cursor)
            lines[lineIdx].startIndex
        }
        cursor = target
        if (!extendSelection) selectionAnchor = target
    }

    fun moveLineEnd(extendSelection: Boolean, lines: List<VisualLine>, toDocumentEnd: Boolean = false) {
        preferredVisualX = null
        sealUndoGroup()
        val target = if (toDocumentEnd || lines.isEmpty()) {
            text.length
        } else {
            val lineIdx = findVisualLineForIndex(lines, cursor)
            lines[lineIdx].displayEndIndex
        }
        cursor = target
        if (!extendSelection) selectionAnchor = target
    }

    // --- Editing operations ---

    fun insertTypedChar(raw: String, nowMs: Long): Boolean {
        val clean = WordBoundaries.sanitizeForMinecraftChat(raw)
        if (clean.isEmpty()) return false

        val isWordBreak = clean.any { it.isWhitespace() }
        val shouldStartNewGroup = hasSelection ||
            lastGroupKind != EditGroupKind.TYPING ||
            (nowMs - lastEditTimeMs) > TYPING_COALESCE_MS ||
            isWordBreak

        if (shouldStartNewGroup) {
            pushUndoSnapshot()
        }

        val changed = replaceRangeInternal(selectionStart, selectionEnd, clean)
        if (changed) {
            lastGroupKind = if (isWordBreak) EditGroupKind.NONE else EditGroupKind.TYPING
            lastEditTimeMs = nowMs
        }
        return changed
    }

    fun paste(rawClipboard: String, nowMs: Long): Boolean {
        val clean = WordBoundaries.sanitizeForMinecraftChat(rawClipboard)
        if (clean.isEmpty()) return false
        pushUndoSnapshot()
        val changed = replaceRangeInternal(selectionStart, selectionEnd, clean)
        sealUndoGroup()
        lastEditTimeMs = nowMs
        return changed
    }

    fun cutSelected(nowMs: Long): String {
        if (!hasSelection) return ""
        val copied = selectedText
        pushUndoSnapshot()
        replaceRangeInternal(selectionStart, selectionEnd, "")
        sealUndoGroup()
        lastEditTimeMs = nowMs
        return copied
    }

    fun deleteBackward(byWord: Boolean, nowMs: Long): Boolean {
        if (hasSelection) {
            pushUndoSnapshot()
            val changed = replaceRangeInternal(selectionStart, selectionEnd, "")
            sealUndoGroup()
            lastEditTimeMs = nowMs
            return changed
        }
        if (cursor == 0) return false
        val start = if (byWord) WordBoundaries.findPrevWordBoundary(text, cursor) else cursor - 1
        val shouldPush = byWord ||
            lastGroupKind != EditGroupKind.DELETING ||
            (nowMs - lastEditTimeMs) > TYPING_COALESCE_MS
        if (shouldPush) {
            pushUndoSnapshot()
        }
        val changed = replaceRangeInternal(start, cursor, "")
        if (changed) {
            lastGroupKind = if (byWord) EditGroupKind.NONE else EditGroupKind.DELETING
            lastEditTimeMs = nowMs
        }
        return changed
    }

    fun deleteForward(byWord: Boolean, nowMs: Long): Boolean {
        if (hasSelection) {
            pushUndoSnapshot()
            val changed = replaceRangeInternal(selectionStart, selectionEnd, "")
            sealUndoGroup()
            lastEditTimeMs = nowMs
            return changed
        }
        if (cursor >= text.length) return false
        val end = if (byWord) WordBoundaries.findNextWordBoundary(text, cursor) else cursor + 1
        val shouldPush = byWord ||
            lastGroupKind != EditGroupKind.DELETING ||
            (nowMs - lastEditTimeMs) > TYPING_COALESCE_MS
        if (shouldPush) {
            pushUndoSnapshot()
        }
        val changed = replaceRangeInternal(cursor, end, "")
        if (changed) {
            lastGroupKind = if (byWord) EditGroupKind.NONE else EditGroupKind.DELETING
            lastEditTimeMs = nowMs
        }
        return changed
    }

    fun clearAll(nowMs: Long): Boolean {
        if (text.isEmpty()) return false
        pushUndoSnapshot()
        text = ""
        cursor = 0
        selectionAnchor = 0
        preferredVisualX = null
        sealUndoGroup()
        lastEditTimeMs = nowMs
        return true
    }

    /**
     * Applies a confirmed `FINAL` ASR transcript as a single atomic Undo step, replacing
     * `[targetStart, targetEnd)` (which is either an empty range at the caret or a user-selected
     * word/phrase for targeted redictation) while maintaining clean boundary spacing.
     */
    fun applyAsrFinal(
        rawTranscript: String,
        targetStart: Int,
        targetEnd: Int,
        nowMs: Long,
    ): AsrApplyResult {
        val clean = WordBoundaries.sanitizeForMinecraftChat(rawTranscript).trim()
        val start = targetStart.coerceIn(0, text.length)
        val end = targetEnd.coerceIn(start, text.length)
        if (clean.isEmpty()) {
            return AsrApplyResult(start, start, "")
        }

        val before = text.substring(0, start)
        val replaced = text.substring(start, end)
        val after = text.substring(end)

        // When redictating a single mid-sentence fragment followed by continuing text,
        // avoid injecting a stray trailing sentence period if the replaced fragment had none.
        val adjustedCore = adjustMidSentencePeriod(clean, before, replaced, after)
        val piece = buildSmartSpacedInsertion(before, adjustedCore, after)

        // Also avoid double space when `before` ends with space AND `after` starts with space
        // and `piece` itself had edge trimming handled cleanly.
        pushUndoSnapshot()
        val available = maxLength - (before.length + after.length)
        val clampedPiece = if (available <= 0) "" else piece.take(available)

        text = before + clampedPiece + after
        val newEnd = before.length + clampedPiece.length
        cursor = newEnd
        selectionAnchor = newEnd
        preferredVisualX = null
        sealUndoGroup()
        lastEditTimeMs = nowMs

        return AsrApplyResult(
            insertedStart = before.length,
            insertedEnd = newEnd,
            insertedText = clampedPiece,
        )
    }

    fun undo(): Boolean {
        val prev = undoStack.removeLastOrNull() ?: return false
        redoStack.addLast(Snapshot(text, cursor, selectionAnchor))
        text = prev.text
        cursor = prev.cursor.coerceIn(0, text.length)
        selectionAnchor = prev.selectionAnchor.coerceIn(0, text.length)
        preferredVisualX = null
        sealUndoGroup()
        return true
    }

    fun redo(): Boolean {
        val next = redoStack.removeLastOrNull() ?: return false
        undoStack.addLast(Snapshot(text, cursor, selectionAnchor))
        text = next.text
        cursor = next.cursor.coerceIn(0, text.length)
        selectionAnchor = next.selectionAnchor.coerceIn(0, text.length)
        preferredVisualX = null
        sealUndoGroup()
        return true
    }

    fun sealUndoGroup() {
        lastGroupKind = EditGroupKind.NONE
    }

    private fun pushUndoSnapshot() {
        val snap = Snapshot(text, cursor, selectionAnchor)
        if (undoStack.lastOrNull() != snap) {
            if (undoStack.size >= MAX_UNDO_DEPTH) {
                undoStack.removeFirst()
            }
            undoStack.addLast(snap)
        }
        redoStack.clear()
    }

    private fun replaceRangeInternal(start: Int, end: Int, replacement: String): Boolean {
        val s = start.coerceIn(0, text.length)
        val e = end.coerceIn(s, text.length)
        val remainingBudget = maxLength - (text.length - (e - s))
        val fitted = if (remainingBudget <= 0) "" else replacement.take(remainingBudget)
        val nextText = text.substring(0, s) + fitted + text.substring(e)
        if (nextText == text && cursor == s + fitted.length && selectionAnchor == s + fitted.length) {
            return false
        }
        text = nextText
        cursor = s + fitted.length
        selectionAnchor = cursor
        preferredVisualX = null
        return true
    }

    companion object {
        const val DEFAULT_MAX_LENGTH: Int = 256
        private const val MAX_UNDO_DEPTH: Int = 64
        private const val TYPING_COALESCE_MS: Long = 700L
        private const val LEADING_PUNCT_NO_SPACE = ",.!?:;)]»"
        private const val TRAILING_PUNCT_NO_SPACE = ",.!?:;)]»"

        fun adjustMidSentencePeriod(
            transcript: String,
            before: String,
            replaced: String,
            after: String,
        ): String {
            if (replaced.isEmpty()) return transcript
            if (!transcript.endsWith(".") || transcript.endsWith("...")) return transcript
            if (replaced.trimEnd().endsWith(".")) return transcript
            val nextNonSpace = after.firstOrNull { !it.isWhitespace() } ?: return transcript
            if (Character.isLowerCase(nextNonSpace) || nextNonSpace in ",;:)") {
                return transcript.dropLast(1).trimEnd()
            }
            return transcript
        }

        fun buildSmartSpacedInsertion(before: String, core: String, after: String): String {
            if (core.isEmpty()) return ""
            val trimmed = core.trim()
            if (trimmed.isEmpty()) return ""

            val charBefore = before.lastOrNull()
            val charAfter = after.firstOrNull()

            val needsLeadingSpace = charBefore != null &&
                !charBefore.isWhitespace() &&
                charBefore != '(' &&
                charBefore != '«' &&
                charBefore != '"' &&
                trimmed[0] !in LEADING_PUNCT_NO_SPACE

            val needsTrailingSpace = charAfter != null &&
                !charAfter.isWhitespace() &&
                charAfter !in TRAILING_PUNCT_NO_SPACE

            return buildString {
                if (needsLeadingSpace) append(' ')
                append(trimmed)
                if (needsTrailingSpace) append(' ')
            }
        }

        fun wrapString(source: String, maxWidthPx: Int, measurer: TextMeasurer): List<VisualLine> {
            val budget = maxWidthPx.coerceAtLeast(24)
            if (source.isEmpty()) {
                return listOf(VisualLine(0, 0, 0))
            }

            val lines = ArrayList<VisualLine>(6)
            var lineStart = 0
            val n = source.length

            while (lineStart < n) {
                var pos = lineStart
                var lastBreakAfterSpace = -1
                var lastDisplayBeforeSpace = -1

                while (pos < n) {
                    val candidateEnd = pos + 1
                    val w = measurer.width(source.substring(lineStart, candidateEnd))
                    if (w > budget && pos > lineStart) {
                        break
                    }
                    if (source[pos] == ' ') {
                        lastDisplayBeforeSpace = pos
                        lastBreakAfterSpace = pos + 1
                    }
                    pos = candidateEnd
                }

                if (pos >= n) {
                    lines.add(VisualLine(lineStart, n, n))
                    break
                }

                if (lastBreakAfterSpace > lineStart) {
                    lines.add(
                        VisualLine(
                            startIndex = lineStart,
                            endIndex = lastBreakAfterSpace,
                            displayEndIndex = lastDisplayBeforeSpace,
                        ),
                    )
                    lineStart = lastBreakAfterSpace
                } else {
                    // Single unbroken token wider than line budget: hard-break cleanly by char width.
                    val cut = pos.coerceAtLeast(lineStart + 1)
                    lines.add(VisualLine(lineStart, cut, cut))
                    lineStart = cut
                }
            }

            // If the string ended right on a wrapped break, keep a trailing empty row for the caret.
            if (lines.last().endIndex < n) {
                lines.add(VisualLine(n, n, n))
            }
            return lines
        }

        fun findVisualLineForIndex(lines: List<VisualLine>, charIndex: Int): Int {
            if (lines.isEmpty()) return 0
            for (i in lines.indices) {
                val line = lines[i]
                val isLast = i == lines.lastIndex
                if (charIndex < line.endIndex || (isLast && charIndex <= line.endIndex)) {
                    return i
                }
            }
            return lines.lastIndex
        }

        fun indexToVisual(
            source: String,
            lines: List<VisualLine>,
            charIndex: Int,
            measurer: TextMeasurer,
        ): VisualCursorPos {
            if (lines.isEmpty()) return VisualCursorPos(0, 0)
            val clamped = charIndex.coerceIn(0, source.length)
            val lineIdx = findVisualLineForIndex(lines, clamped)
            val line = lines[lineIdx]
            val localEnd = clamped.coerceIn(line.startIndex, line.displayEndIndex)
            val x = measurer.width(source.substring(line.startIndex, localEnd))
            return VisualCursorPos(lineIdx, x)
        }

        fun visualToIndex(
            source: String,
            lines: List<VisualLine>,
            lineIndex: Int,
            targetXPx: Int,
            measurer: TextMeasurer,
        ): Int {
            if (lines.isEmpty()) return 0
            val line = lines[lineIndex.coerceIn(0, lines.lastIndex)]
            if (targetXPx <= 0 || line.startIndex >= line.displayEndIndex) {
                return line.startIndex
            }

            var bestIdx = line.startIndex
            var bestDist = targetXPx
            var accX = 0
            var i = line.startIndex
            while (i < line.displayEndIndex) {
                val cp = source.codePointAt(i)
                val step = Character.charCount(cp)
                val gw = measurer.width(source.substring(i, i + step))
                accX += gw
                val dist = abs(targetXPx - accX)
                if (dist <= bestDist) {
                    bestDist = dist
                    bestIdx = i + step
                } else {
                    break
                }
                i += step
            }
            return bestIdx
        }
    }
}
