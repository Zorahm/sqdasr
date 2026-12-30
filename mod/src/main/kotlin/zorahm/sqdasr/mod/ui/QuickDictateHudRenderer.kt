package zorahm.sqdasr.mod.ui

import net.minecraft.client.DeltaTracker
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.network.chat.Component
import zorahm.sqdasr.mod.SqdAsrClientMod
import zorahm.sqdasr.mod.controller.SqdAsrController
import zorahm.sqdasr.protocol.AsrState
import kotlin.math.roundToInt

/**
 * Compact bottom HUD pill for Quick Dictate mode (works without opening `ChatScreen`,
 * keeping WASD movement and camera look completely unobstructed).
 */
object QuickDictateHudRenderer {

    private const val PILL_HEIGHT = 24
    private const val BOTTOM_CLEARANCE = 62 // sits cleanly above hotbar + hearts/armor/XP
    private const val INTERIM_RGB = 0x9A9A9A
    private const val FINAL_RGB = 0xFFFFFF

    fun render(guiGraphics: GuiGraphics, deltaTracker: DeltaTracker) {
        val minecraft = Minecraft.getInstance()
        val controller = SqdAsrClientMod.controllerOrNull() ?: return

        // When ChatScreen is open, ChatOverlayRenderer handles all visuals.
        if (minecraft.screen != null) return

        controller.updateAnimations(chatButtonHovered = false)
        val rawVis = controller.quickHudVisibility
        if (rawVis <= 0.01f) return

        val vis = PixelArtRenderer.easeOutCubic(rawVis)
        val font = minecraft.font
        val now = controller.nowMs()
        val screenW = guiGraphics.guiWidth()
        val screenH = guiGraphics.guiHeight()

        val state = controller.state
        val autoSendArmed = controller.isQuickAutoSendArmed
        val showEq = !autoSendArmed && state == AsrState.LISTENING

        val iconTex = when {
            autoSendArmed -> SqdAsrTextures.MIC_HOVER
            state == AsrState.LISTENING -> SqdAsrTextures.MIC_LISTENING
            state == AsrState.PROCESSING -> SqdAsrTextures.MIC_PROCESSING
            state == AsrState.ERROR -> SqdAsrTextures.MIC_ERROR
            else -> SqdAsrTextures.MIC_IDLE
        }

        val committedText = if (autoSendArmed) controller.quickAutoSendText else controller.quickCommittedText
        val interimText = if (autoSendArmed) "" else controller.quickInterimText
        val hasTranscript = committedText.isNotEmpty() || interimText.isNotEmpty()

        val cancelHint = if (autoSendArmed) " " + Component.translatable("sqdasr.status.cancel_hint").string else ""
        val fallbackLabel: String
        val fallbackRgb: Int
        when {
            autoSendArmed -> {
                fallbackLabel = Component.translatable("sqdasr.status.sending").string
                fallbackRgb = 0xE8F4FF
            }

            state == AsrState.LISTENING -> {
                fallbackLabel = Component.translatable("sqdasr.status.listening").string + "..."
                fallbackRgb = 0xFFDAD0
            }

            state == AsrState.PROCESSING -> {
                val dots = ((controller.processingElapsedMs / 320L) % 3L).toInt() + 1
                fallbackLabel = Component.translatable("sqdasr.status.processing").string + ".".repeat(dots)
                fallbackRgb = 0xC8FFF8
            }

            state == AsrState.ERROR -> {
                fallbackLabel = controller.errorReason ?: Component.translatable("sqdasr.status.error").string
                fallbackRgb = 0xF09A90
            }

            else -> {
                fallbackLabel = ""
                fallbackRgb = 0xF0F2F8
            }
        }

        // Calculate natural pill width clamped safely to viewport
        val iconsSpanW = 5 + SqdAsrTextures.MIC_SIZE + (if (showEq) 4 + SqdAsrTextures.EQ_WIDTH else 0) + 6
        val hintW = if (cancelHint.isNotEmpty()) font.width(cancelHint) else 0
        val maxTextViewportW = (screenW - iconsSpanW - hintW - 44).coerceIn(72, 240)

        val naturalTextW = if (hasTranscript) {
            val sep = if (committedText.isNotEmpty() && interimText.isNotEmpty()) " " else ""
            font.width(committedText) + font.width(sep) + font.width(interimText)
        } else {
            font.width(fallbackLabel)
        }
        val textViewportW = naturalTextW.coerceAtMost(maxTextViewportW).coerceAtLeast(36)
        val pillW = (iconsSpanW + textViewportW + hintW + 7).coerceAtLeast(64)
        val pillH = PILL_HEIGHT

        val slideY = ((1f - vis) * 6f).roundToInt()
        val pillX = (screenW - pillW) / 2
        val pillY = (screenH - BOTTOM_CLEARANCE - pillH + slideY).coerceAtLeast(8)

        // 1. Crisp 9-slice status_bg backing
        PixelArtRenderer.drawStatusBg9Slice(guiGraphics, pillX, pillY, pillW, pillH, alpha = vis)

        // 2. Strict 1:1 mic icon (+ optional 1px processing bob) and live RMS equalizer
        var drawX = pillX + 5
        val iconY = pillY + (pillH - SqdAsrTextures.MIC_SIZE) / 2
        val bobY = if (!autoSendArmed && state == AsrState.PROCESSING && ((now / 450L) % 2L == 1L)) -1 else 0
        PixelArtRenderer.drawMicIcon(guiGraphics, iconTex, drawX, iconY + bobY, alpha = vis)
        drawX += SqdAsrTextures.MIC_SIZE

        if (showEq) {
            drawX += 4
            PixelArtRenderer.drawEqualizer(guiGraphics, controller.equalizerModel.activePhase, drawX, iconY, alpha = vis)
            drawX += SqdAsrTextures.EQ_WIDTH
        }

        drawX += 6
        val textY = pillY + (pillH - font.lineHeight) / 2 + 1

        // 3. Running animated transcript (white FINAL with word pop-in + grey #9A9A9A INTERIM)
        guiGraphics.enableScissor(drawX, pillY + 2, drawX + textViewportW, pillY + pillH - 2)
        if (hasTranscript) {
            renderRunningTranscript(
                controller = controller,
                font = font,
                guiGraphics = guiGraphics,
                viewportX = drawX,
                textY = textY,
                viewportW = textViewportW,
                committed = committedText,
                interim = interimText,
                vis = vis,
                now = now,
            )
        } else if (fallbackLabel.isNotEmpty()) {
            guiGraphics.drawString(font, fallbackLabel, drawX, textY, PixelArtRenderer.argbText(vis, fallbackRgb), true)
        }
        guiGraphics.disableScissor()

        // 4. Auto-send [Esc: cancel] hint
        if (cancelHint.isNotEmpty()) {
            val hintX = drawX + textViewportW + 2
            guiGraphics.drawString(font, cancelHint, hintX, textY, PixelArtRenderer.argbText(vis * 0.9f, 0xFFCC80), true)
        }

        // 5. Bottom interior 1px bar: Sculk shimmer during PROCESSING, shrinking countdown during AUTO_SEND
        val barLeft = pillX + 3
        val barW = pillW - 6
        val barY = pillY + pillH - 3
        if (autoSendArmed && controller.quickAutoSendWindowMs > 0L) {
            val remaining = (controller.quickAutoSendDeadlineMs - now).coerceAtLeast(0L)
            val ratio = (remaining.toFloat() / controller.quickAutoSendWindowMs.toFloat()).coerceIn(0f, 1f)
            guiGraphics.fill(barLeft, barY, barLeft + barW, barY + 1, PixelArtRenderer.argb(0.35f * vis, 0x4A5264))
            val fillW = (barW * ratio).roundToInt()
            if (fillW > 0) {
                guiGraphics.fill(barLeft, barY, barLeft + fillW, barY + 1, PixelArtRenderer.argb(0.95f * vis, 0x54E8DA))
            }
        } else if (state == AsrState.PROCESSING) {
            PixelArtRenderer.drawProcessingShimmerBar(guiGraphics, barLeft, barY, barW, now, alpha = vis)
        }
    }

    private fun renderRunningTranscript(
        controller: SqdAsrController,
        font: Font,
        guiGraphics: GuiGraphics,
        viewportX: Int,
        textY: Int,
        viewportW: Int,
        committed: String,
        interim: String,
        vis: Float,
        now: Long,
    ) {
        val sep = if (committed.isNotEmpty() && interim.isNotEmpty()) " " else ""
        val totalW = font.width(committed) + font.width(sep) + font.width(interim)
        val scrollShift = (totalW - viewportW).coerceAtLeast(0)
        var curX = viewportX - scrollShift

        // Draw FINAL committed characters with per-word pop-in animation
        if (committed.isNotEmpty()) {
            val animator = controller.quickWordPopAnimator
            val hasPop = animator.hasActive(now)
            if (!hasPop) {
                guiGraphics.drawString(font, committed, curX, textY, PixelArtRenderer.argbText(vis, FINAL_RGB), true)
                curX += font.width(committed)
            } else {
                var i = 0
                while (i < committed.length) {
                    val cp = committed.codePointAt(i)
                    val charLen = Character.charCount(cp)
                    val ch = committed.substring(i, i + charLen)
                    val sample = animator.sampleChar(i, now)
                    if (sample != null) {
                        val drawColor = PixelArtRenderer.argbText(vis * sample.alpha, FINAL_RGB)
                        guiGraphics.drawString(font, ch, curX, textY + sample.offsetY, drawColor, true)
                    } else {
                        guiGraphics.drawString(font, ch, curX, textY, PixelArtRenderer.argbText(vis, FINAL_RGB), true)
                    }
                    curX += font.width(ch)
                    i += charLen
                }
            }
        }

        if (sep.isNotEmpty()) {
            curX += font.width(sep)
        }

        // Draw INTERIM draft in muted grey #9A9A9A
        if (interim.isNotEmpty()) {
            guiGraphics.drawString(font, interim, curX, textY, PixelArtRenderer.argbText(vis, INTERIM_RGB), true)
        }
    }
}
