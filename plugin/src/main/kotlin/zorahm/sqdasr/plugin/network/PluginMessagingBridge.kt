package zorahm.sqdasr.plugin.network

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerRegisterChannelEvent
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.messaging.PluginMessageListener
import zorahm.sqdasr.plugin.session.AsrSessionManager
import zorahm.sqdasr.protocol.AsrProtocol

/**
 * Standard Bukkit/Paper Plugin Messaging bridge on channel `sqdasr:main`.
 * Completely invisible to vanilla clients without the `sqdasr` mod.
 */
class PluginMessagingBridge(
    private val plugin: Plugin,
    private val sessionManager: AsrSessionManager,
) : PluginMessageListener, Listener {

    fun register() {
        val messenger = plugin.server.messenger
        messenger.registerIncomingPluginChannel(plugin, AsrProtocol.CHANNEL_ID, this)
        messenger.registerOutgoingPluginChannel(plugin, AsrProtocol.CHANNEL_ID)
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    fun unregister() {
        val messenger = plugin.server.messenger
        messenger.unregisterIncomingPluginChannel(plugin, AsrProtocol.CHANNEL_ID, this)
        messenger.unregisterOutgoingPluginChannel(plugin, AsrProtocol.CHANNEL_ID)
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel != AsrProtocol.CHANNEL_ID) return
        if (message.size < 2 || message.size > AsrProtocol.MAX_PLUGIN_MESSAGE_BYTES) return

        // Snapshot main-thread Bukkit state cheaply before handing off to the async ASR worker pool.
        val hasUse = player.hasPermission(AsrSessionManager.PERM_USE)
        val bypassCooldown = player.hasPermission(AsrSessionManager.PERM_BYPASS_COOLDOWN)
        val isSessionStart = (message[1].toInt() and 0xFF) == AsrProtocol.PACKET_C2S_SESSION_START
        val onlineNames = if (isSessionStart && sessionManager.pluginConfig.dictionary.includeOnlinePlayers) {
            Bukkit.getOnlinePlayers().map { it.name }
        } else {
            emptyList()
        }

        sessionManager.handleIncomingPayload(
            player = player,
            rawBytes = message,
            hasUsePermission = hasUse,
            bypassCooldown = bypassCooldown,
            onlinePlayerNamesSnapshot = onlineNames,
        )
    }

    @EventHandler
    fun onChannelRegister(event: PlayerRegisterChannelEvent) {
        if (event.channel != AsrProtocol.CHANNEL_ID) return
        sessionManager.onChannelRegistered(event.player)
    }

    @EventHandler
    fun onPlayerQuit(event: PlayerQuitEvent) {
        sessionManager.onPlayerQuit(event.player.uniqueId)
    }

    companion object {
        fun sendPluginBytes(plugin: Plugin, player: Player, payload: ByteArray) {
            if (!player.isOnline) return
            player.sendPluginMessage(plugin, AsrProtocol.CHANNEL_ID, payload)
        }
    }
}
