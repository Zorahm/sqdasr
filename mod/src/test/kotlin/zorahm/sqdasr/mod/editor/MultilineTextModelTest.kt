package zorahm.sqdasr.mod.editor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MultilineTextModelTest {

    private val fixedWidthMeasurer = TextMeasurer { it.length * 6 }

    @Test
    fun `double click selects Cyrillic, Latin, digits, and hyphenated words cleanly`() {
        val model = MultilineTextModel("Привет, по-русски test123 крипер!")
        // Click inside "по-русски" (index 8..17)
        model.selectWordAt(11)
        assertEquals("по-русски", model.selectedText)

        // Click inside "test123"
        val idxTest = model.text.indexOf("test123")
        model.selectWordAt(idxTest + 4)
        assertEquals("test123", model.selectedText)

        // Click inside "крипер" (does not grab trailing '!')
        val idxCreeper = model.text.indexOf("крипер")
        model.selectWordAt(idxCreeper + 2)
        assertEquals("крипер", model.selectedText)

        // Triple-click / selectAll selects everything
        model.selectAll()
        assertEquals(model.text, model.selectedText)
    }

    @Test
    fun `word wrapping, visual click hit-testing, and vertical up-down navigation work cleanly`() {
        // 10 chars per line = 60 px width
        val model = MultilineTextModel("один два три четыре пять", initialCursor = 0)
        val lines = model.wrapLines(60, fixedWidthMeasurer)
        assertTrue(lines.size >= 3, "Expected >=3 wrapped lines, got ${lines.size}")

        // Move to index 2 ("один" -> 'и'), then move down one visual line
        model.setCursorFromClick(2, extendSelection = false)
        model.moveVertical(1, extendSelection = false, lines = lines, measurer = fixedWidthMeasurer)
        val afterDown = model.cursorToVisual(lines, model.cursor, fixedWidthMeasurer)
        assertEquals(1, afterDown.lineIndex)
        assertEquals(12, afterDown.xPx)

        // Home / End move to start / end of current visual line
        model.moveLineHome(extendSelection = false, lines = lines)
        assertEquals(lines[1].startIndex, model.cursor)
        model.moveLineEnd(extendSelection = false, lines = lines)
        assertEquals(lines[1].displayEndIndex, model.cursor)

        // Visual-to-cursor snaps cleanly to closest glyph edge
        val clickedIdx = model.visualToCursor(lines, lineIndex = 0, targetXPx = 19, measurer = fixedWidthMeasurer)
        assertEquals(3, clickedIdx) // 3 * 6 = 18px is closest to 19px
    }

    @Test
    fun `ctrl word navigation and word deletion handle Cyrillic and punctuation`() {
        val model = MultilineTextModel("Привет, мир! Погнали в Незер")
        model.moveLeft(extendSelection = false, byWord = true)
        assertEquals("Привет, мир! Погнали в ".length, model.cursor)

        model.deleteBackward(byWord = true, nowMs = 1_000L)
        assertEquals("Привет, мир! Погнали Незер", model.text)

        model.moveLeft(extendSelection = false, byWord = true)
        model.deleteForward(byWord = true, nowMs = 2_000L)
        assertEquals("Привет, мир!  Незер", model.text)
    }

    @Test
    fun `clipboard paste strips newlines, tabs, section sign, and respects 256 limit`() {
        val model = MultilineTextModel("Чат: ")
        model.paste("первая\r\nвторая\t§cкрасная\u0007строка", nowMs = 100L)
        assertFalse(model.text.contains('\n'))
        assertFalse(model.text.contains('\r'))
        assertFalse(model.text.contains('§'))
        assertEquals("Чат: первая вторая cкраснаястрока", model.text)

        model.paste("а".repeat(500), nowMs = 200L)
        assertEquals(256, model.text.length)
    }

    @Test
    fun `undo groups continuous typing but keeps ASR insertions and replacements atomic`() {
        val model = MultilineTextModel("")
        // Continuous typing of a word within 700ms coalesces into 1 undo step
        model.insertTypedChar("п", 1_000L)
        model.insertTypedChar("р", 1_080L)
        model.insertTypedChar("и", 1_160L)
        model.insertTypedChar("в", 1_240L)
        assertEquals("прив", model.text)

        // ASR insertion is an atomic undo step
        val res = model.applyAsrFinal("там крипер!", targetStart = 4, targetEnd = 4, nowMs = 1_300L)
        assertEquals("прив там крипер!", model.text)
        assertEquals(" там крипер!", res.insertedText)

        // One Ctrl+Z removes the entire ASR dictation without touching manual typing
        assertTrue(model.undo())
        assertEquals("прив", model.text)

        // Second Ctrl+Z removes the typed word group
        assertTrue(model.undo())
        assertEquals("", model.text)

        // Redo restores step by step
        assertTrue(model.redo())
        assertEquals("прив", model.text)
        assertTrue(model.redo())
        assertEquals("прив там крипер!", model.text)
    }

    @Test
    fun `targeted redictation replaces selected word with clean spacing and strips stray mid-sentence period`() {
        val model = MultilineTextModel("Там за углом крипер стоит")
        val idx = model.text.indexOf("крипер")
        model.selectWordAt(idx + 2)
        assertEquals("крипер", model.selectedText)

        // ASR returns capitalized word with trailing period; mid-sentence replacement should keep spacing clean
        val res = model.applyAsrFinal("Зомби.", model.selectionStart, model.selectionEnd, nowMs = 5_000L)
        assertEquals("Там за углом Зомби стоит", model.text)
        assertEquals("Зомби", res.insertedText)
        assertFalse(model.text.contains("  "))

        // Single Ctrl+Z reverts the targeted redictation cleanly
        assertTrue(model.undo())
        assertEquals("Там за углом крипер стоит", model.text)

        // Replacing when selection accidentally includes trailing space still preserves single space
        val withSpaceStart = model.text.indexOf("крипер")
        val withSpaceEnd = withSpaceStart + "крипер ".length
        model.applyAsrFinal("скелет", withSpaceStart, withSpaceEnd, nowMs = 6_000L)
        assertEquals("Там за углом скелет стоит", model.text)

        // Replacing right before a comma does not insert a space before the comma
        val commaModel = MultilineTextModel("Осторожно, крипер, беги!")
        val cIdx = commaModel.text.indexOf("крипер")
        commaModel.selectWordAt(cIdx + 1)
        commaModel.applyAsrFinal("скелет.", commaModel.selectionStart, commaModel.selectionEnd, nowMs = 7_000L)
        assertEquals("Осторожно, скелет, беги!", commaModel.text)
    }
}
