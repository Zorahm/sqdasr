package zorahm.sqdasr.plugin.session

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe in-memory per-player ASR language preference store (`null` = server default / auto).
 */
class PlayerLanguageStore {
    private val overrides = ConcurrentHashMap<UUID, String>()

    fun get(playerUuid: UUID): String? = overrides[playerUuid]

    fun set(playerUuid: UUID, language: String) {
        overrides[playerUuid] = language.trim().lowercase()
    }

    fun clear(playerUuid: UUID) {
        overrides.remove(playerUuid)
    }

    fun clearAll() {
        overrides.clear()
    }
}
