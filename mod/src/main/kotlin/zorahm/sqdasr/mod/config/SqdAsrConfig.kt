package zorahm.sqdasr.mod.config

enum class HotkeyMode {
    HOLD,
    TOGGLE,
}

enum class QuickDictateAction {
    OPEN_CHAT,
    OPEN_EDITOR,
    AUTO_SEND,
}

enum class MockMode {
    AUTO,
    LOCAL_WORKER,
    ALWAYS,
    NEVER,
}

data class SqdAsrConfig(
    val microphoneName: String = "",
    val hotkeyMode: HotkeyMode = HotkeyMode.HOLD,
    val quickDictateAction: QuickDictateAction = QuickDictateAction.OPEN_CHAT,
    val quickDictateCancelWindowMs: Int = 1200,
    val mockMode: MockMode = MockMode.AUTO,
    val localWorkerHost: String = "127.0.0.1",
    val localWorkerPort: Int = 25599,
    val languageHint: String = "ru",
    val vadThresholdRms: Float = 0.014f,
    val silenceHangoverMs: Int = 380,
    val opusBitrateBps: Int = 24_000,
    val framesPerChunk: Int = 2,
) {
    fun sanitized(): SqdAsrConfig = copy(
        microphoneName = microphoneName.trim(),
        quickDictateCancelWindowMs = quickDictateCancelWindowMs.coerceIn(300, 5_000),
        localWorkerHost = localWorkerHost.trim().ifEmpty { "127.0.0.1" },
        localWorkerPort = localWorkerPort.coerceIn(1, 65_535),
        languageHint = languageHint.trim().ifEmpty { "ru" },
        vadThresholdRms = vadThresholdRms.coerceIn(0.002f, 0.25f),
        silenceHangoverMs = silenceHangoverMs.coerceIn(100, 2_000),
        opusBitrateBps = opusBitrateBps.coerceIn(8_000, 64_000),
        framesPerChunk = framesPerChunk.coerceIn(1, 4),
    )
}
