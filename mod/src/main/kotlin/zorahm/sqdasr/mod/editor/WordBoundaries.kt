package zorahm.sqdasr.mod.editor

/**
 * Unicode-aware word boundary utilities (Cyrillic, Latin, digits, internal hyphens)
 * and Minecraft chat-safe text sanitization.
 */
object WordBoundaries {

    private enum class CharClass {
        WORD,
        SPACE,
        PUNCT,
    }

    private fun isBaseWordChar(ch: Char): Boolean = Character.isLetterOrDigit(ch) || ch == '_'

    private fun charClassAt(text: String, index: Int): CharClass {
        val ch = text[index]
        if (ch.isWhitespace()) return CharClass.SPACE
        if (isBaseWordChar(ch)) return CharClass.WORD
        // Treat hyphen as part of a word when joining two word characters (e.g. "по-русски", "мини-игра").
        if (ch == '-' && index > 0 && index + 1 < text.length &&
            isBaseWordChar(text[index - 1]) && isBaseWordChar(text[index + 1])
        ) {
            return CharClass.WORD
        }
        return CharClass.PUNCT
    }

    /**
     * Finds the `[start, end)` range of the word / punctuation / whitespace token at [index]
     * for double-click selection.
     */
    fun selectWordRange(text: String, index: Int): IntRange {
        if (text.isEmpty()) return 0..0
        var pos = index.coerceIn(0, text.lastIndex)
        // If clicked right at the end of a word (on a space), prefer selecting the word immediately to the left
        // only when index == text.length; otherwise select the token under the cursor.
        if (index >= text.length) {
            pos = text.lastIndex
        }

        val targetClass = charClassAt(text, pos)
        var start = pos
        while (start > 0 && charClassAt(text, start - 1) == targetClass) {
            start--
        }
        var end = pos + 1
        while (end < text.length && charClassAt(text, end) == targetClass) {
            end++
        }
        return start..end
    }

    /**
     * Moves one word left from [cursor] (standard `Ctrl+Left` / `Ctrl+Backspace` semantics).
     */
    fun findPrevWordBoundary(text: String, cursor: Int): Int {
        var i = cursor.coerceIn(0, text.length)
        if (i == 0) return 0
        // 1. Skip any trailing whitespace left of cursor
        while (i > 0 && charClassAt(text, i - 1) == CharClass.SPACE) {
            i--
        }
        if (i == 0) return 0
        // 2. Skip the contiguous token class (WORD or PUNCT)
        val cls = charClassAt(text, i - 1)
        while (i > 0 && charClassAt(text, i - 1) == cls) {
            i--
        }
        return i
    }

    /**
     * Moves one word right from [cursor] (standard `Ctrl+Right` / `Ctrl+Delete` semantics).
     */
    fun findNextWordBoundary(text: String, cursor: Int): Int {
        var i = cursor.coerceIn(0, text.length)
        val n = text.length
        if (i >= n) return n
        // 1. Skip any whitespace right of cursor
        while (i < n && charClassAt(text, i) == CharClass.SPACE) {
            i++
        }
        if (i >= n) return n
        // 2. Skip the contiguous token class (WORD or PUNCT)
        val cls = charClassAt(text, i)
        while (i < n && charClassAt(text, i) == cls) {
            i++
        }
        return i
    }

    /**
     * Mirrors Minecraft's `StringUtil.isAllowedChatCharacter`: rejects control chars (< 0x20),
     * DEL (0x7F), and the section formatting sign `§` (0xA7) that servers reject with disconnect.
     */
    fun isAllowedChatChar(ch: Char): Boolean {
        val code = ch.code
        return code >= 0x20 && code != 0x7F && code != 0xA7
    }

    /**
     * Cleans clipboard/external text for single-line Minecraft chat: converts line breaks and tabs
     * into single spaces, strips disallowed characters (`§`, control codes), and avoids stray `\n`/`\r`.
     */
    fun sanitizeForMinecraftChat(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var prevWasBreakSpace = false
        for (ch in raw) {
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> {
                    if (!prevWasBreakSpace) {
                        sb.append(' ')
                        prevWasBreakSpace = true
                    }
                }

                isAllowedChatChar(ch) -> {
                    sb.append(ch)
                    prevWasBreakSpace = false
                }
            }
        }
        return sb.toString()
    }
}
