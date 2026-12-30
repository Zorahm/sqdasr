package zorahm.sqdasr.plugin.config

import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.Plugin
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

object ConfigFiles {

    fun saveDefaultIfAbsent(plugin: Plugin, resourcePath: String, target: File) {
        if (!target.exists()) {
            target.parentFile?.mkdirs()
            plugin.saveResource(resourcePath, false)
        }
    }

    /**
     * Appends missing keys from the bundled default YAML without touching customized values.
     */
    fun syncMissingKeys(plugin: Plugin, resourcePath: String, target: File): Boolean {
        val stream = plugin.getResource(resourcePath) ?: return false
        val defaults = stream.use {
            YamlConfiguration.loadConfiguration(InputStreamReader(it, StandardCharsets.UTF_8))
        }
        val current = YamlConfiguration.loadConfiguration(target)

        var changed = false
        for (key in defaults.getKeys(true)) {
            if (defaults.isConfigurationSection(key)) continue
            if (!current.contains(key)) {
                current.set(key, defaults.get(key))
                changed = true
            }
        }
        if (changed) {
            try {
                current.save(target)
            } catch (e: IOException) {
                plugin.logger.warning("Failed to add missing default keys to ${target.name}: ${e.message}")
            }
        }
        return changed
    }
}
