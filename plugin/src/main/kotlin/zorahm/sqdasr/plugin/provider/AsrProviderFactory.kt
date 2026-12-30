package zorahm.sqdasr.plugin.provider

import zorahm.sqdasr.plugin.config.PluginConfig
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.logging.Logger

object AsrProviderFactory {

    fun create(
        config: PluginConfig,
        dataFolder: File,
        workerExecutor: ExecutorService,
        watchdogExecutor: ScheduledExecutorService,
        logger: Logger,
        onReadyChanged: () -> Unit,
    ): AsrProvider {
        return when (config.providerId) {
            "tinyasr" -> TinyAsrProvider(
                config = config.tinyAsr,
                defaultLanguage = config.defaultLanguage,
                dataFolder = dataFolder,
                workerExecutor = workerExecutor,
                logger = logger,
                onReadyChanged = onReadyChanged,
            )

            "openai-http", "openai", "http" -> OpenAiHttpAsrProvider(
                config = config.openAiHttp,
                configuredLanguages = config.availableLanguages,
                maxBufferBytes = config.limits.maxAudioBufferBytes,
                workerExecutor = workerExecutor,
                logger = logger,
            )

            "websocket", "ws" -> WebSocketAsrProvider(
                config = config.webSocket,
                configuredLanguages = config.availableLanguages,
                workerExecutor = workerExecutor,
                watchdogExecutor = watchdogExecutor,
                logger = logger,
            )

            else -> {
                logger.warning("Unknown provider '${config.providerId}' in config.yml, falling back to tinyasr.")
                TinyAsrProvider(
                    config = config.tinyAsr,
                    defaultLanguage = config.defaultLanguage,
                    dataFolder = dataFolder,
                    workerExecutor = workerExecutor,
                    logger = logger,
                    onReadyChanged = onReadyChanged,
                )
            }
        }
    }
}
