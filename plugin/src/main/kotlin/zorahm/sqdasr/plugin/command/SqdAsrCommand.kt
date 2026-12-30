package zorahm.sqdasr.plugin.command

import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.entity.Player
import zorahm.sqdasr.plugin.config.MessageManager
import zorahm.sqdasr.plugin.config.PluginConfig
import zorahm.sqdasr.plugin.session.AsrSessionManager

class SqdAsrCommand(
    private val configProvider: () -> PluginConfig,
    private val messagesProvider: () -> MessageManager,
    private val sessionManager: AsrSessionManager,
    private val reloadAction: () -> Int,
) : CommandExecutor, TabCompleter {

    override fun onCommand(
        sender: CommandSender,
        command: Command,
        label: String,
        args: Array<out String>,
    ): Boolean {
        val messages = messagesProvider()
        val sub = args.firstOrNull()?.lowercase() ?: "help"

        when (sub) {
            "help" -> handleHelp(sender, messages)
            "status" -> handleStatus(sender, messages)
            "lang" -> handleLang(sender, messages, args)
            "reload" -> handleReload(sender, messages)
            else -> messages.send(sender, "unknown-subcommand")
        }
        return true
    }

    private fun handleHelp(sender: CommandSender, messages: MessageManager) {
        val isAdmin = sender.hasPermission(AsrSessionManager.PERM_ADMIN)
        val placeholders = mapOf(
            "admin_help_status" to if (isAdmin) messages.rawMessage("help-admin-status") else "",
            "admin_help_reload" to if (isAdmin) messages.rawMessage("help-admin-reload") else "",
        )
        messages.sendBlock(sender, "help", placeholders)
    }

    private fun handleStatus(sender: CommandSender, messages: MessageManager) {
        if (!sender.hasPermission(AsrSessionManager.PERM_ADMIN)) {
            messages.send(sender, "no-permission")
            return
        }
        val cfg = configProvider()
        val provider = sessionManager.provider
        val metrics = sessionManager.metrics
        val readyLabel = if (provider.isReady && cfg.enabled) {
            messages.rawMessage("status-ready-yes", "готов")
        } else {
            messages.rawMessage("status-ready-no", "не готов")
        }

        val detailLine = if (provider.statusDetail.isNotBlank()) {
            messages.formatRaw(
                messages.rawMessage("status-detail-line"),
                mapOf("detail" to provider.statusDetail),
                autoPrefix = false,
            )
        } else {
            ""
        }

        val languages = sessionManager.effectiveAvailableLanguages().joinToString(", ")
        val placeholders = mapOf(
            "provider" to provider.id,
            "ready" to readyLabel,
            "detail_line" to detailLine,
            "default_lang" to sessionManager.effectiveDefaultLanguage(),
            "languages" to languages,
            "active_sessions" to sessionManager.activeSessionCount.toString(),
            "max_sessions" to cfg.limits.maxConcurrentSessions.toString(),
            "total_sessions" to metrics.startedCount.toString(),
            "avg_ms" to metrics.averageLatencyMs.toString(),
            "modded_players" to sessionManager.moddedPlayerCount.toString(),
        )
        messages.sendBlock(sender, "status", placeholders)
    }

    private fun handleLang(sender: CommandSender, messages: MessageManager, args: Array<out String>) {
        if (sender !is Player) {
            messages.send(sender, "player-only")
            return
        }
        if (!sender.hasPermission(AsrSessionManager.PERM_USE)) {
            messages.send(sender, "no-permission")
            return
        }
        val cfg = configProvider()
        if (!cfg.allowPlayerLanguageOverride) {
            messages.send(sender, "lang-override-disabled")
            return
        }

        val available = sessionManager.effectiveAvailableLanguages()
        val languagesText = available.joinToString(", ")
        if (args.size < 2) {
            messages.send(sender, "lang-usage", mapOf("languages" to languagesText))
            return
        }

        val requested = args[1].trim().lowercase()
        if (requested == "auto") {
            sessionManager.languageStore.clear(sender.uniqueId)
            sessionManager.sendServerConfigTo(sender)
            messages.send(sender, "lang-reset-auto", mapOf("default_lang" to sessionManager.effectiveDefaultLanguage()))
            return
        }

        if (available.isNotEmpty() && requested !in available) {
            messages.send(
                sender,
                "lang-invalid",
                mapOf("lang" to requested, "languages" to languagesText),
            )
            return
        }

        sessionManager.languageStore.set(sender.uniqueId, requested)
        sessionManager.sendServerConfigTo(sender)
        messages.send(sender, "lang-set", mapOf("lang" to requested))
    }

    private fun handleReload(sender: CommandSender, messages: MessageManager) {
        if (!sender.hasPermission(AsrSessionManager.PERM_ADMIN)) {
            messages.send(sender, "no-permission")
            return
        }
        val notifiedClients = reloadAction()
        val updatedMessages = messagesProvider()
        val cfg = configProvider()
        val provider = sessionManager.provider
        val readyLabel = if (provider.isReady && cfg.enabled) {
            updatedMessages.rawMessage("status-ready-yes", "готов")
        } else {
            updatedMessages.rawMessage("status-ready-no", "не готов")
        }
        updatedMessages.send(
            sender,
            "reloaded",
            mapOf(
                "provider" to provider.id,
                "ready" to readyLabel,
                "clients" to notifiedClients.toString(),
            ),
        )
    }

    override fun onTabComplete(
        sender: CommandSender,
        command: Command,
        alias: String,
        args: Array<out String>,
    ): List<String> {
        if (args.size == 1) {
            val prefix = args[0].lowercase()
            val options = buildList {
                add("help")
                if (sender.hasPermission(AsrSessionManager.PERM_USE) && configProvider().allowPlayerLanguageOverride) {
                    add("lang")
                }
                if (sender.hasPermission(AsrSessionManager.PERM_ADMIN)) {
                    add("status")
                    add("reload")
                }
            }
            return options.filter { it.startsWith(prefix) }
        }

        if (args.size == 2 && args[0].equals("lang", ignoreCase = true)) {
            if (!sender.hasPermission(AsrSessionManager.PERM_USE) || !configProvider().allowPlayerLanguageOverride) {
                return emptyList()
            }
            val prefix = args[1].lowercase()
            val options = listOf("auto") + sessionManager.effectiveAvailableLanguages()
            return options.distinct().filter { it.startsWith(prefix) }
        }

        return emptyList()
    }
}
