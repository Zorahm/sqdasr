package zorahm.sqdasr.plugin.text

import zorahm.sqdasr.plugin.config.DictionaryConfig
import zorahm.sqdasr.plugin.config.ReplacementRule
import java.util.logging.Logger
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Post-processing pipeline applied to confirmed `FINAL` transcripts before delivery to the player:
 * 1. Case-insensitive word/phrase & regex replacements from `config.yml` (`dictionary.replacements`).
 * 2. Safe sanitization of disallowed Minecraft chat characters (`§`, control codes, newlines).
 * 3. Whitespace normalization and strict 256-character chat ceiling.
 */
class TranscriptPostProcessor(
    dictionaryConfig: DictionaryConfig,
    private val logger: Logger = Logger.getLogger("SqdASR"),
) {
    private data class CompiledRule(
        val regex: Pattern,
        val replacement: String,
        val literalReplacement: Boolean,
    )

    private val rules: List<CompiledRule> = compileRules(dictionaryConfig.replacements)

    fun processFinal(rawText: String, maxChars: Int = MAX_MINECRAFT_CHAT_CHARS): String {
        if (rawText.isBlank()) return ""
        var text = sanitizeChatChars(rawText)
        for (rule in rules) {
            val replacement = if (rule.literalReplacement) {
                Matcher.quoteReplacement(rule.replacement)
            } else {
                rule.replacement
            }
            text = rule.regex.matcher(text).replaceAll(replacement)
        }
        val normalized = normalizeWhitespace(text)
        return if (normalized.length > maxChars) normalized.substring(0, maxChars).trimEnd() else normalized
    }

    fun processInterim(rawText: String, maxChars: Int = MAX_MINECRAFT_CHAT_CHARS): String {
        if (rawText.isBlank()) return ""
        val normalized = normalizeWhitespace(sanitizeChatChars(rawText))
        return if (normalized.length > maxChars) normalized.substring(0, maxChars).trimEnd() else normalized
    }

    private fun compileRules(rawRules: List<ReplacementRule>): List<CompiledRule> {
        val out = ArrayList<CompiledRule>(rawRules.size)
        for (rule in rawRules) {
            try {
                if (rule.isRegex) {
                    val compiled = Pattern.compile(
                        rule.pattern,
                        Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE or Pattern.UNICODE_CHARACTER_CLASS,
                    )
                    out.add(CompiledRule(compiled, rule.replacement, literalReplacement = false))
                } else {
                    // Unicode-aware word boundaries (`(?<![\p{L}\p{N}_])` ... `(?![\p{L}\p{N}_])`)
                    // so Cyrillic phrases like "тини аср" match whole words cleanly without mangling substrings.
                    val escaped = Pattern.quote(rule.pattern)
                    val startsWithWord = Character.isLetterOrDigit(rule.pattern.first()) || rule.pattern.first() == '_'
                    val endsWithWord = Character.isLetterOrDigit(rule.pattern.last()) || rule.pattern.last() == '_'
                    val prefix = if (startsWithWord) "(?<![\\p{L}\\p{N}_])" else ""
                    val suffix = if (endsWithWord) "(?![\\p{L}\\p{N}_])" else ""
                    val compiled = Pattern.compile(
                        prefix + escaped + suffix,
                        Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE,
                    )
                    out.add(CompiledRule(compiled, rule.replacement, literalReplacement = true))
                }
            } catch (e: Exception) {
                logger.warning("Skipping invalid replacement rule '${rule.pattern}': ${e.message}")
            }
        }
        return out
    }

    companion object {
        const val MAX_MINECRAFT_CHAT_CHARS: Int = 256

        fun sanitizeChatChars(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                val code = ch.code
                when {
                    ch == '\r' || ch == '\n' || ch == '\t' -> sb.append(' ')
                    code >= 0x20 && code != 0x7F && code != 0xA7 -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        fun normalizeWhitespace(input: String): String {
            val sb = StringBuilder(input.length)
            var prevSpace = true
            for (ch in input) {
                if (ch.isWhitespace()) {
                    if (!prevSpace) {
                        sb.append(' ')
                        prevSpace = true
                    }
                } else {
                    sb.append(ch)
                    prevSpace = false
                }
            }
            return sb.toString().trimEnd()
        }
    }
}
