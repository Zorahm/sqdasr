package zorahm.sqdasr.mod.command

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.argument
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager.literal
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import zorahm.sqdasr.mod.audio.MicrophoneCapture
import zorahm.sqdasr.mod.config.HotkeyMode
import zorahm.sqdasr.mod.config.MockMode
import zorahm.sqdasr.mod.config.QuickDictateAction
import zorahm.sqdasr.mod.controller.SqdAsrController

/**
 * Client-side `/sqdasr` utility command for inspecting status, switching Mock/Hold/Toggle/Quick modes,
 * listing microphones, and reloading `config/sqdasr.json` without restarting Minecraft.
 */
object SqdAsrClientCommand {

    fun register(dispatcher: CommandDispatcher<FabricClientCommandSource>, controller: SqdAsrController) {
        // Registered under `/sqdasr-client` and `/sqdasrc` so `/sqdasr` always reaches the Paper server plugin.
        for (rootName in listOf("sqdasr-client", "sqdasrc")) {
            dispatcher.register(buildCommandTree(rootName, controller))
        }
    }

    private fun buildCommandTree(
        rootName: String,
        controller: SqdAsrController,
    ): com.mojang.brigadier.builder.LiteralArgumentBuilder<FabricClientCommandSource> =
        literal(rootName)
                .then(
                    literal("status").executes { ctx ->
                        val cfg = controller.configManager.current
                        val transport = controller.activeTransport?.name ?: "none"
                        val micLabel = cfg.microphoneName.ifEmpty { "<system default>" }
                        ctx.source.sendFeedback(
                            Component.literal(
                                "[sqdasr] transport=$transport | mock=${cfg.mockMode} | lang=${cfg.languageHint} | worker=${cfg.localWorkerHost}:${cfg.localWorkerPort} | hotkey=${cfg.hotkeyMode} | quick=${cfg.quickDictateAction} | mic=$micLabel",
                            ).withStyle(ChatFormatting.AQUA),
                        )
                        1
                    },
                )
                .then(
                    literal("mock")
                        .then(literal("auto").executes { setMock(it.source, controller, MockMode.AUTO) })
                        .then(literal("local").executes { setMock(it.source, controller, MockMode.LOCAL_WORKER) })
                        .then(literal("always").executes { setMock(it.source, controller, MockMode.ALWAYS) })
                        .then(literal("never").executes { setMock(it.source, controller, MockMode.NEVER) }),
                )
                .then(
                    literal("lang")
                        .then(
                            argument("code", StringArgumentType.word()).executes { ctx ->
                                val lang = StringArgumentType.getString(ctx, "code").trim()
                                controller.configManager.update { it.copy(languageHint = lang) }
                                ctx.source.sendFeedback(
                                    Component.literal("[sqdasr] languageHint=$lang.").withStyle(ChatFormatting.GREEN),
                                )
                                1
                            },
                        ),
                )
                .then(
                    literal("worker")
                        .then(
                            argument("host", StringArgumentType.word())
                                .then(
                                    argument("port", IntegerArgumentType.integer(1, 65_535)).executes { ctx ->
                                        val host = StringArgumentType.getString(ctx, "host")
                                        val port = IntegerArgumentType.getInteger(ctx, "port")
                                        controller.configManager.update {
                                            it.copy(
                                                localWorkerHost = host,
                                                localWorkerPort = port,
                                                mockMode = MockMode.LOCAL_WORKER,
                                            )
                                        }
                                        controller.rebindTransport(ctx.source.client)
                                        ctx.source.sendFeedback(
                                            Component.literal("[sqdasr] Connecting to TinyASR worker at $host:$port.")
                                                .withStyle(ChatFormatting.GREEN),
                                        )
                                        1
                                    },
                                ),
                        ),
                )
                .then(
                    literal("mode")
                        .then(literal("hold").executes { setHotkeyMode(it.source, controller, HotkeyMode.HOLD) })
                        .then(literal("toggle").executes { setHotkeyMode(it.source, controller, HotkeyMode.TOGGLE) }),
                )
                .then(
                    literal("quick")
                        .then(literal("open_chat").executes { setQuickAction(it.source, controller, QuickDictateAction.OPEN_CHAT) })
                        .then(literal("open_editor").executes { setQuickAction(it.source, controller, QuickDictateAction.OPEN_EDITOR) })
                        .then(literal("auto_send").executes { setQuickAction(it.source, controller, QuickDictateAction.AUTO_SEND) }),
                )
                .then(
                    literal("mics").executes { ctx ->
                        val devices = MicrophoneCapture.listInputDevices()
                        if (devices.isEmpty()) {
                            ctx.source.sendError(Component.literal("[sqdasr] No 16 kHz mono recording devices detected."))
                        } else {
                            ctx.source.sendFeedback(
                                Component.literal("[sqdasr] Available microphones (${devices.size}):")
                                    .withStyle(ChatFormatting.AQUA),
                            )
                            devices.forEachIndexed { index, name ->
                                ctx.source.sendFeedback(
                                    Component.literal("  ${index + 1}. $name").withStyle(ChatFormatting.GRAY),
                                )
                            }
                        }
                        1
                    },
                )
                .then(
                    literal("mic")
                        .then(
                            literal("default").executes { ctx ->
                                controller.configManager.update { it.copy(microphoneName = "") }
                                ctx.source.sendFeedback(
                                    Component.literal("[sqdasr] Microphone set to system default.")
                                        .withStyle(ChatFormatting.GREEN),
                                )
                                1
                            },
                        )
                        .then(
                            argument("name", StringArgumentType.greedyString()).executes { ctx ->
                                val name = StringArgumentType.getString(ctx, "name").trim()
                                controller.configManager.update { it.copy(microphoneName = name) }
                                ctx.source.sendFeedback(
                                    Component.literal("[sqdasr] Microphone set to: $name")
                                        .withStyle(ChatFormatting.GREEN),
                                )
                                1
                            },
                        ),
                )
                .then(
                    literal("reload").executes { ctx ->
                        controller.configManager.load()
                        controller.rebindTransport(ctx.source.client)
                        ctx.source.sendFeedback(
                            Component.literal("[sqdasr] Config reloaded (transport=${controller.activeTransport?.name}).")
                                .withStyle(ChatFormatting.GREEN),
                        )
                        1
                    },
                )

    private fun setMock(source: FabricClientCommandSource, controller: SqdAsrController, mode: MockMode): Int {
        controller.configManager.update { it.copy(mockMode = mode) }
        controller.rebindTransport(source.client)
        source.sendFeedback(
            Component.literal("[sqdasr] mockMode=$mode (active transport=${controller.activeTransport?.name}).")
                .withStyle(ChatFormatting.GREEN),
        )
        return 1
    }

    private fun setHotkeyMode(source: FabricClientCommandSource, controller: SqdAsrController, mode: HotkeyMode): Int {
        controller.configManager.update { it.copy(hotkeyMode = mode) }
        source.sendFeedback(
            Component.literal("[sqdasr] hotkeyMode=$mode.").withStyle(ChatFormatting.GREEN),
        )
        return 1
    }

    private fun setQuickAction(
        source: FabricClientCommandSource,
        controller: SqdAsrController,
        action: QuickDictateAction,
    ): Int {
        controller.configManager.update { it.copy(quickDictateAction = action) }
        source.sendFeedback(
            Component.literal("[sqdasr] quickDictateAction=$action.").withStyle(ChatFormatting.GREEN),
        )
        return 1
    }
}
