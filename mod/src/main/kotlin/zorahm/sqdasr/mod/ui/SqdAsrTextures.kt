package zorahm.sqdasr.mod.ui

import net.minecraft.resources.Identifier

object SqdAsrTextures {
    val MIC_IDLE: Identifier = tex("textures/gui/mic_idle.png")
    val MIC_HOVER: Identifier = tex("textures/gui/mic_hover.png")
    val MIC_LISTENING: Identifier = tex("textures/gui/mic_listening.png")
    val MIC_PROCESSING: Identifier = tex("textures/gui/mic_processing.png")
    val MIC_ERROR: Identifier = tex("textures/gui/mic_error.png")

    val EDIT_IDLE: Identifier = tex("textures/gui/edit_idle.png")
    val EDIT_HOVER: Identifier = tex("textures/gui/edit_hover.png")

    val EQ_FRAMES: Array<Identifier> = Array(5) { idx ->
        tex("textures/gui/eq_$idx.png")
    }

    val STATUS_BG: Identifier = tex("textures/gui/status_bg.png")

    const val MIC_SIZE: Int = 16
    const val EQ_WIDTH: Int = 20
    const val EQ_HEIGHT: Int = 16
    const val STATUS_BG_TEX_WIDTH: Int = 48
    const val STATUS_BG_TEX_HEIGHT: Int = 22
    const val STATUS_BG_BORDER: Int = 3

    private fun tex(path: String): Identifier = Identifier.fromNamespaceAndPath("sqdasr", path)
}
