package zorahm.sqdasr.plugin.config

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.entity.Player

/**
 * Adventure MiniMessage formatter strictly following the single-accent + white aesthetic,
 * toggleable prefix (single-line only, never auto-added to blocks or ActionBar),
 * and automatic omission of empty optional standalone placeholder lines.
 */
class MessageManager(
    private var config: FileConfiguration,
    private var pluginConfig: PluginConfig,
) {
    private val mm: MiniMessage = MiniMessage.miniMessage()

    fun reload(newConfig: FileConfiguration, newPluginConfig: PluginConfig) {
        this.config = newConfig
        this.pluginConfig = newPluginConfig
    }

    fun prefixString(): String {
        if (!config.getBoolean("prefix.enabled", true)) return ""
        val raw = config.getString("prefix.value", "<#F5B041>SqdASR</#F5B041> <white>»</white> ") ?: ""
        return raw.replace("{accent}", pluginConfig.accentColor)
    }

    fun formatRaw(
        raw: String,
        placeholders: Map<String, String> = emptyMap(),
        autoPrefix: Boolean = false,
    ): String {
        val prefix = prefixString()
        val hasExplicitPrefix = raw.contains("{prefix}")
        var text = raw.replace("{prefix}", prefix).replace("{accent}", pluginConfig.accentColor)
        for ((key, value) in placeholders) {
            text = text.replace("{$key}", value)
        }
        return if (autoPrefix && !hasExplicitPrefix && prefix.isNotEmpty()) {
            prefix + text
        } else {
            text
        }
    }

    fun formatLine(
        raw: String,
        placeholders: Map<String, String> = emptyMap(),
        autoPrefix: Boolean = false,
    ): Component = mm.deserialize(formatRaw(raw, placeholders, autoPrefix))

    fun send(sender: CommandSender, path: String, placeholders: Map<String, String> = emptyMap()) {
        val raw = config.getString("messages.$path") ?: return
        if (raw.isEmpty()) return
        sender.sendMessage(formatLine(raw, placeholders, autoPrefix = true))
    }

    fun sendBlock(
        sender: CommandSender,
        path: String,
        placeholders: Map<String, String> = emptyMap(),
        multiLinePlaceholders: Map<String, List<String>> = emptyMap(),
    ) {
        val lines = expandBlockLines(config.getStringList("messages.$path"), placeholders, multiLinePlaceholders)
        for (line in lines) {
            if (line.isEmpty()) {
                sender.sendMessage(Component.empty())
            } else {
                sender.sendMessage(mm.deserialize(line))
            }
        }
    }

    fun sendActionBar(player: Player, path: String, placeholders: Map<String, String> = emptyMap()) {
        val raw = config.getString("messages.actionbar.$path") ?: return
        if (raw.isEmpty()) return
        player.sendActionBar(formatLine(raw, placeholders, autoPrefix = false))
    }

    fun rawMessage(path: String, default: String = ""): String =
        config.getString("messages.$path", default) ?: default

    fun plainError(key: String, placeholders: Map<String, String> = emptyMap(), fallback: String = "ASR error"): String {
        var text = config.getString("messages.errors.$key", fallback) ?: fallback
        for ((k, v) in placeholders) {
            text = text.replace("{$k}", v)
        }
        return text
    }

    /**
     * Expands template block lines while omitting any standalone optional `{placeholder}` line
     * whose substituted value is blank — preventing awkward empty gaps in `help` and `status`.
     */
    fun expandBlockLines(
        templateLines: List<String>,
        placeholders: Map<String, String> = emptyMap(),
        multiLinePlaceholders: Map<String, List<String>> = emptyMap(),
    ): List<String> {
        val prefix = prefixString()
        val accent = pluginConfig.accentColor
        val out = ArrayList<String>(templateLines.size)

        for (line in templateLines) {
            val trimmed = line.trim()
            val isStandalonePlaceholder = trimmed.length >= 3 && trimmed.startsWith("{") && trimmed.endsWith("}")
            if (isStandalonePlaceholder) {
                val key = trimmed.substring(1, trimmed.length - 1)
                val multi = multiLinePlaceholders[key]
                if (multi != null) {
                    for (sub in multi) {
                        out.add(sub.replace("{prefix}", prefix).replace("{accent}", accent))
                    }
                    continue
                }
            }

            var replaced = line.replace("{prefix}", prefix)
            for ((key, value) in placeholders) {
                replaced = replaced.replace("{$key}", value)
            }
            replaced = replaced.replace("{accent}", accent)

            if (isStandalonePlaceholder && replaced.isBlank()) {
                continue
            }
            out.add(replaced)
        }
        return out
    }
}
