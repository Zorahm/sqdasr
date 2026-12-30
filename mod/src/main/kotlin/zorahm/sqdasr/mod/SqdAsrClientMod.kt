package zorahm.sqdasr.mod

import com.mojang.blaze3d.platform.InputConstants
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import org.lwjgl.glfw.GLFW
import org.slf4j.LoggerFactory
import zorahm.sqdasr.mod.command.SqdAsrClientCommand
import zorahm.sqdasr.mod.config.ConfigManager
import zorahm.sqdasr.mod.controller.SqdAsrController
import zorahm.sqdasr.mod.network.LocalTcpTransport
import zorahm.sqdasr.mod.network.MockAsrTransport
import zorahm.sqdasr.mod.network.PluginChannelTransport
import zorahm.sqdasr.mod.ui.QuickDictateHudRenderer

object SqdAsrClientMod : ClientModInitializer {

    const val MOD_ID: String = "sqdasr"

    private val logger = LoggerFactory.getLogger(MOD_ID)

    @Volatile
    private var _controller: SqdAsrController? = null

    lateinit var quickDictateKey: KeyMapping
        private set

    fun controllerOrNull(): SqdAsrController? = _controller

    override fun onInitializeClient() {
        val loader = FabricLoader.getInstance()
        val modVersion = loader.getModContainer(MOD_ID)
            .map { it.metadata.version.friendlyString }
            .orElse("1.0.0")

        val configPath = loader.configDir.resolve("sqdasr.json")
        val configManager = ConfigManager(configPath).also { it.load() }

        val pluginTransport = PluginChannelTransport(modVersion)
        val localTransport = LocalTcpTransport(
            clientVersion = modVersion,
            endpointProvider = {
                val cfg = configManager.current
                cfg.localWorkerHost to cfg.localWorkerPort
            },
            dispatchToMainThread = { runnable -> Minecraft.getInstance().execute(runnable) },
        )
        val mockTransport = MockAsrTransport { runnable ->
            Minecraft.getInstance().execute(runnable)
        }

        val controller = SqdAsrController(
            configManager = configManager,
            pluginTransport = pluginTransport,
            localTransport = localTransport,
            mockTransport = mockTransport,
        )
        _controller = controller

        pluginTransport.registerNetworkingOnce {
            controller.onServerChannelRegistered(Minecraft.getInstance())
        }

        // Register rebindable Quick Dictate key in standard Minecraft Controls
        val keyCategory = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "general"))
        quickDictateKey = KeyBindingHelper.registerKeyBinding(
            KeyMapping(
                "key.sqdasr.quick_dictate",
                InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_V,
                keyCategory,
            ),
        )

        // Register Quick Dictate HUD layer above vanilla chat
        HudElementRegistry.attachElementAfter(
            VanillaHudElements.CHAT,
            Identifier.fromNamespaceAndPath(MOD_ID, "quick_dictate_hud"),
            QuickDictateHudRenderer::render,
        )

        // World lifecycle hooks
        ClientPlayConnectionEvents.JOIN.register { _, _, client ->
            client.execute { controller.onWorldJoin(client) }
        }
        ClientPlayConnectionEvents.DISCONNECT.register { _, client ->
            client.execute { controller.onWorldDisconnect() }
        }

        // Tick hook for Quick Dictate hotkey, timeouts, and auto-send countdown
        ClientTickEvents.END_CLIENT_TICK.register { client ->
            controller.onClientTick(client, quickDictateKey)
        }

        // Client `/sqdasr` command for quick in-game testing & config switching
        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            SqdAsrClientCommand.register(dispatcher, controller)
        }

        // Clean thread/mic shutdown on client exit
        ClientLifecycleEvents.CLIENT_STOPPING.register {
            controller.shutdown()
        }

        logger.info("sqdasr v{} initialized (mockMode={}).", modVersion, configManager.current.mockMode)
    }
}
