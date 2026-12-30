package zorahm.sqdasr.plugin

import org.bukkit.Bukkit
import org.bukkit.plugin.java.JavaPlugin
import zorahm.sqdasr.plugin.command.SqdAsrCommand
import zorahm.sqdasr.plugin.config.ConfigFiles
import zorahm.sqdasr.plugin.config.MessageManager
import zorahm.sqdasr.plugin.config.PluginConfig
import zorahm.sqdasr.plugin.network.PluginMessagingBridge
import zorahm.sqdasr.plugin.provider.AsrProvider
import zorahm.sqdasr.plugin.provider.AsrProviderFactory
import zorahm.sqdasr.plugin.session.AsrMetrics
import zorahm.sqdasr.plugin.session.AsrSessionManager
import zorahm.sqdasr.plugin.session.PlayerLanguageStore
import zorahm.sqdasr.plugin.text.TranscriptPostProcessor
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicInteger

class SqdAsrPlugin : JavaPlugin() {

    private lateinit var pluginConfig: PluginConfig
    private lateinit var messages: MessageManager
    private lateinit var postProcessor: TranscriptPostProcessor
    private lateinit var provider: AsrProvider
    private lateinit var sessionManager: AsrSessionManager
    private lateinit var messagingBridge: PluginMessagingBridge
    private lateinit var workerExecutor: ExecutorService
    private lateinit var watchdogExecutor: ScheduledExecutorService

    private val languageStore = PlayerLanguageStore()
    private val metrics = AsrMetrics()

    override fun onEnable() {
        val configFile = File(dataFolder, "config.yml")
        ConfigFiles.saveDefaultIfAbsent(this, "config.yml", configFile)
        ConfigFiles.syncMissingKeys(this, "config.yml", configFile)
        reloadConfig()

        // Ensure models/ and bin/ directories exist for easy drag-and-drop setup.
        File(dataFolder, "models").mkdirs()
        File(dataFolder, "bin").mkdirs()

        pluginConfig = PluginConfig(config)
        messages = MessageManager(config, pluginConfig)
        postProcessor = TranscriptPostProcessor(pluginConfig.dictionary, logger)

        val workerCounter = AtomicInteger(1)
        val poolSize = (Runtime.getRuntime().availableProcessors().coerceIn(2, 8))
        workerExecutor = Executors.newFixedThreadPool(poolSize) { runnable ->
            Thread(runnable, "sqdasr-asr-worker-${workerCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        }
        watchdogExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "sqdasr-asr-watchdog").apply { isDaemon = true }
        }

        provider = createProvider()
        sessionManager = AsrSessionManager(
            plugin = this,
            pluginVersion = pluginMeta.version,
            pluginConfig = pluginConfig,
            messages = messages,
            postProcessor = postProcessor,
            provider = provider,
            languageStore = languageStore,
            metrics = metrics,
            workerExecutor = workerExecutor,
            watchdogExecutor = watchdogExecutor,
            packetSender = { player, bytes -> PluginMessagingBridge.sendPluginBytes(this, player, bytes) },
        )

        messagingBridge = PluginMessagingBridge(this, sessionManager).also { it.register() }

        getCommand("sqdasr")?.let { cmd ->
            val executor = SqdAsrCommand(
                configProvider = { pluginConfig },
                messagesProvider = { messages },
                sessionManager = sessionManager,
                reloadAction = ::reloadEverything,
            )
            cmd.setExecutor(executor)
            cmd.tabCompleter = executor
        }

        provider.start()

        logger.info(
            "SqdASR v${pluginMeta.version} enabled (provider=${provider.id}, defaultLang=${pluginConfig.defaultLanguage}, maxConcurrent=${pluginConfig.limits.maxConcurrentSessions}).",
        )
    }

    override fun onDisable() {
        if (::sessionManager.isInitialized) {
            sessionManager.cancelAllSessions("plugin_disable")
        }
        if (::messagingBridge.isInitialized) {
            messagingBridge.unregister()
        }
        if (::provider.isInitialized) {
            runCatching { provider.shutdown() }
        }
        if (::watchdogExecutor.isInitialized) {
            watchdogExecutor.shutdownNow()
        }
        if (::workerExecutor.isInitialized) {
            workerExecutor.shutdownNow()
        }
        logger.info("SqdASR disabled.")
    }

    fun reloadEverything(): Int {
        val configFile = File(dataFolder, "config.yml")
        ConfigFiles.saveDefaultIfAbsent(this, "config.yml", configFile)
        ConfigFiles.syncMissingKeys(this, "config.yml", configFile)
        reloadConfig()

        sessionManager.cancelAllSessions("plugin_reload")
        runCatching { provider.shutdown() }

        pluginConfig.reload(config)
        messages.reload(config, pluginConfig)
        postProcessor = TranscriptPostProcessor(pluginConfig.dictionary, logger)
        provider = createProvider()

        sessionManager.pluginConfig = pluginConfig
        sessionManager.messages = messages
        sessionManager.postProcessor = postProcessor
        sessionManager.provider = provider

        provider.start()
        val notified = sessionManager.broadcastServerConfig()
        logger.info("SqdASR reloaded (provider=${provider.id}, notifiedClients=$notified).")
        return notified
    }

    private fun createProvider(): AsrProvider = AsrProviderFactory.create(
        config = pluginConfig,
        dataFolder = dataFolder,
        workerExecutor = workerExecutor,
        watchdogExecutor = watchdogExecutor,
        logger = logger,
        onReadyChanged = {
            if (isEnabled && ::sessionManager.isInitialized) {
                Bukkit.getScheduler().runTask(this, Runnable {
                    if (isEnabled) {
                        sessionManager.broadcastServerConfig()
                    }
                })
            }
        },
    )
}
