package zorahm.sqdasr.mod.ui

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.gui.screens.ChatScreen
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.util.FormattedCharSequence
import zorahm.sqdasr.mod.SqdAsrClientMod
import zorahm.sqdasr.mod.controller.DictationSurface
import zorahm.sqdasr.mod.controller.SqdAsrController
import zorahm.sqdasr.mod.mixin.EditBoxAccessor
import zorahm.sqdasr.protocol.AsrState
import kotlin.math.roundToInt

/**
 * Renders the pixel-exact left-docked microphone button, 1px Sculk processing shimmer,
 * floating 9-slice status pill with live RMS equalizer, inline `#9A9A9A` interim draft,
 * and per-word pop-in animations inside Minecraft's `ChatScreen`.
 */
object ChatOverlayRenderer {

    private const val MIC_BTN_SIZE = 18 // 1px crisp frame around exact 16x16 nearest-neighbor icon
    private const val EDIT_BTN_SIZE = 18
    private const val BTN_PAIR_GAP = 2
    private const val CHAT_BAR_GAP = 3
    private const val LEFT_MARGIN = 2
    private const val RIGHT_MARGIN = 2
    private const val BOTTOM_MARGIN = 2

    private const val INTERIM_TEXT_COLOR = 0xFF9A9A9A.toInt()
    private const val PILL_HEIGHT = 22

    // Harmonized Minecraft-friendly tooltip palette
    private val STYLE_TITLE_IDLE: Style = Style.EMPTY.withColor(0xF5F2E8)
    private val STYLE_TITLE_LISTENING: Style = Style.EMPTY.withColor(0xFF6E62)
    private val STYLE_TITLE_PROCESSING: Style = Style.EMPTY.withColor(0x54E8DA)
    private val STYLE_TITLE_ERROR: Style = Style.EMPTY.withColor(0xF07068)
    private val STYLE_DESC: Style = Style.EMPTY.withColor(0xB0B5C0)
    private val STYLE_DESC_ERROR: Style = Style.EMPTY.withColor(0xD8B4B0)
    private val STYLE_FOOTER_MOCK: Style = Style.EMPTY.withColor(0x62BDB8)
    private val STYLE_FOOTER_LOCAL: Style = Style.EMPTY.withColor(0x6FE0A8)
    private val STYLE_FOOTER_SERVER: Style = Style.EMPTY.withColor(0xF5B041)
    private val STYLE_FOOTER_HINT: Style = Style.EMPTY.withColor(0x888E9C)
    private val STYLE_KEY_ACCENT: Style = Style.EMPTY.withColor(0xE8DFC5)

    fun computeMicButtonX(): Int = LEFT_MARGIN

    fun computeMicButtonY(screenHeight: Int): Int = screenHeight - BOTTOM_MARGIN - MIC_BTN_SIZE

    fun computeEditButtonX(): Int = LEFT_MARGIN + MIC_BTN_SIZE + BTN_PAIR_GAP

    fun computeEditButtonY(screenHeight: Int): Int = screenHeight - BOTTOM_MARGIN - EDIT_BTN_SIZE

    fun computeChatBarLeft(): Int = computeEditButtonX() + EDIT_BTN_SIZE + CHAT_BAR_GAP

    fun computeChatBarRight(screenWidth: Int): Int = (screenWidth - RIGHT_MARGIN).coerceAtLeast(computeChatBarLeft() + 48)

    fun computeInputX(): Int = computeChatBarLeft() + 2

    fun computeInputWidth(screenWidth: Int): Int = (computeChatBarRight(screenWidth) - computeInputX() - 2).coerceAtLeast(40)

    fun isMouseOverMicButton(screenWidth: Int, screenHeight: Int, mouseX: Double, mouseY: Double): Boolean {
        val bx = computeMicButtonX()
        val by = computeMicButtonY(screenHeight)
        return mouseX >= bx && mouseX < (bx + MIC_BTN_SIZE) && mouseY >= by && mouseY < (by + MIC_BTN_SIZE)
    }

    fun isMouseOverEditButton(screenHeight: Int, mouseX: Double, mouseY: Double): Boolean {
        val bx = computeEditButtonX()
        val by = computeEditButtonY(screenHeight)
        return mouseX >= bx && mouseX < (bx + EDIT_BTN_SIZE) && mouseY >= by && mouseY < (by + EDIT_BTN_SIZE)
    }

    fun renderChatOverlay(
        screen: ChatScreen,
        input: EditBox,
        guiGraphics: GuiGraphics,
        mouseX: Int,
        mouseY: Int,
    ) {
        val controller = SqdAsrClientMod.controllerOrNull() ?: return
        val minecraft = Minecraft.getInstance()
        val font = minecraft.font

        val hovered = isMouseOverMicButton(screen.width, screen.height, mouseX.toDouble(), mouseY.toDouble())
        val editHovered = isMouseOverEditButton(screen.height, mouseX.toDouble(), mouseY.toDouble())
        controller.updateAnimations(chatButtonHovered = hovered)

        val now = controller.nowMs()
        val btnX = computeMicButtonX()
        val btnY = computeMicButtonY(screen.height)
        val editX = computeEditButtonX()
        val editY = computeEditButtonY(screen.height)
        val chatBarLeft = computeChatBarLeft()
        val chatBarRight = computeChatBarRight(screen.width)
        val chatBarBottom = screen.height - BOTTOM_MARGIN

        // 1. Subtle bottom accent / 1px animated Sculk shimmer along the chat input bar
        if (controller.surface == DictationSurface.CHAT_SCREEN) {
            when (controller.state) {
                AsrState.LISTENING -> {
                    guiGraphics.fill(chatBarLeft, chatBarBottom - 1, chatBarRight, chatBarBottom, 0xCCDF231B.toInt())
                }

                AsrState.PROCESSING -> {
                    PixelArtRenderer.drawProcessingShimmerBar(
                        guiGraphics = guiGraphics,
                        x = chatBarLeft,
                        y = chatBarBottom - 1,
                        width = chatBarRight - chatBarLeft,
                        nowMs = now,
                        alpha = 1f,
                    )
                }

                else -> Unit
            }
        }

        // 2. Inline grey INTERIM draft right after the caret, respecting displayPos & font.width
        renderChatInterimOverlay(controller, input, font, guiGraphics, chatBarLeft, chatBarRight)

        // 3. Pixel-exact 18x18 left-docked microphone & expanded-editor buttons (strict 1:1 16x16 icons)
        renderMicButton(minecraft, controller, font, guiGraphics, btnX, btnY, hovered, now, mouseX, mouseY)
        renderEditButton(minecraft, font, guiGraphics, editX, editY, editHovered, mouseX, mouseY)

        // 4. Floating 9-slice status pill (status_bg.png) anchored cleanly above the left mic button
        renderFloatingStatusPill(controller, font, guiGraphics, screen.width, btnX, btnY, now)
    }

    /**
     * Per-word ease-out pop-in rendering hook invoked by [EditBoxMixin] when newly confirmed
     * `FINAL` words are inside their 120-150 ms entrance window.
     */
    fun drawAnimatedEditBoxSegment(
        editBox: EditBox,
        guiGraphics: GuiGraphics,
        font: Font,
        seq: FormattedCharSequence,
        segmentStartIndex: Int,
        startX: Int,
        y: Int,
        color: Int,
        shadow: Boolean,
    ) {
        val controller = SqdAsrClientMod.controllerOrNull()
        if (controller == null || controller.attachedChatInput !== editBox) {
            guiGraphics.drawString(font, seq, startX, y, color, shadow)
            return
        }

        val now = controller.nowMs()
        val animator = controller.chatWordPopAnimator
        if (!animator.hasActive(now)) {
            guiGraphics.drawString(font, seq, startX, y, color, shadow)
            return
        }

        var curX = startX
        var charOffset = 0
        seq.accept { _, style, codePoint ->
            val glyph = FormattedCharSequence.codepoint(codePoint, style)
            val sample = animator.sampleChar(segmentStartIndex + charOffset, now)
            if (sample != null) {
                val rgb = style.color?.value ?: (color and 0x00FFFFFF)
                val drawColor = PixelArtRenderer.argbText(sample.alpha, rgb)
                guiGraphics.drawString(font, glyph, curX, y + sample.offsetY, drawColor, shadow)
            } else {
                guiGraphics.drawString(font, glyph, curX, y, color, shadow)
            }
            curX += font.width(glyph)
            charOffset += Character.charCount(codePoint)
            true
        }
    }

    private fun renderChatInterimOverlay(
        controller: SqdAsrController,
        input: EditBox,
        font: Font,
        guiGraphics: GuiGraphics,
        chatBarLeft: Int,
        chatBarRight: Int,
    ) {
        val interim = controller.chatInterimText
        if (interim.isEmpty()) return

        val accessor = input as EditBoxAccessor
        val value = input.value
        val displayPos = accessor.sqdasr_getDisplayPos().coerceIn(0, value.length)
        val cursorPos = accessor.sqdasr_getCursorPos().coerceIn(0, value.length)
        val textX = accessor.sqdasr_getTextX()
        val textY = accessor.sqdasr_getTextY()
        val innerWidth = input.innerWidth

        // Compute exact pixel X of the caret taking horizontal scroll (`displayPos`) into account
        val visibleFromDisplay = font.plainSubstrByWidth(value.substring(displayPos), innerWidth)
        val relCursor = (cursorPos - displayPos).coerceIn(0, visibleFromDisplay.length)
        val prefixWidth = font.width(visibleFromDisplay.substring(0, relCursor))
        val caretX = textX + prefixWidth

        val charBefore = if (cursorPos > 0) value[cursorPos - 1] else null
        val startsWithPunct = interim[0] in ",.!?:;)"
        val prefixSpace = if (charBefore != null && !charBefore.isWhitespace() && !startsWithPunct) " " else ""
        val displayInterim = prefixSpace + interim

        val cursorAtEnd = cursorPos >= value.length
        if (cursorAtEnd) {
            val clipLeft = input.x
            val clipRight = (chatBarRight - 2).coerceAtMost(input.x + input.width)
            val availableWidth = (clipRight - (caretX + 2)).coerceAtLeast(0)
            if (availableWidth <= 6) return

            val fitted = fitTailToWidth(font, displayInterim, availableWidth)
            guiGraphics.enableScissor(clipLeft, input.y - 2, clipRight, input.y + input.height + 2)
            guiGraphics.drawString(font, fitted, caretX + 2, textY, INTERIM_TEXT_COLOR, true)
            guiGraphics.disableScissor()
        } else {
            val chipText = "…$interim"
            val maxChipW = 220
            val fitted = fitTailToWidth(font, chipText, maxChipW - 10)
            val chipW = font.width(fitted) + 10
            val chipH = 14
            val chipX = (caretX - 2).coerceIn(chatBarLeft, (chatBarRight - chipW).coerceAtLeast(chatBarLeft))
            val chipY = input.y - chipH - 4
            guiGraphics.fill(chipX, chipY, chipX + chipW, chipY + chipH, 0xCC12141B.toInt())
            PixelArtRenderer.drawOutline(guiGraphics, chipX, chipY, chipW, chipH, 0xBB4E5466.toInt())
            guiGraphics.drawString(font, fitted, chipX + 5, chipY + 3, INTERIM_TEXT_COLOR, true)
        }
    }

    private fun renderMicButton(
        minecraft: Minecraft,
        controller: SqdAsrController,
        font: Font,
        guiGraphics: GuiGraphics,
        btnX: Int,
        btnY: Int,
        hovered: Boolean,
        now: Long,
        mouseX: Int,
        mouseY: Int,
    ) {
        val state = controller.state
        val vanillaChatBg = minecraft.options.getBackgroundColor(Integer.MIN_VALUE)
        val bgColor = when (state) {
            AsrState.LISTENING -> 0xBD300C0E.toInt()
            AsrState.PROCESSING -> 0xBA0C2226.toInt()
            AsrState.ERROR -> 0xBA201012.toInt()
            AsrState.IDLE -> if (hovered) 0xBD181A22.toInt() else vanillaChatBg
        }
        val borderColor = when (state) {
            AsrState.LISTENING -> 0xDDFF5846.toInt()
            AsrState.PROCESSING -> 0xCC54E8DA.toInt()
            AsrState.ERROR -> 0xCCB0362C.toInt()
            AsrState.IDLE -> if (hovered) 0xB8F5EED8.toInt() else 0x556E7280.toInt()
        }

        guiGraphics.fill(btnX, btnY, btnX + MIC_BTN_SIZE, btnY + MIC_BTN_SIZE, bgColor)
        PixelArtRenderer.drawOutline(guiGraphics, btnX, btnY, MIC_BTN_SIZE, MIC_BTN_SIZE, borderColor)

        val iconTex = when (state) {
            AsrState.LISTENING -> SqdAsrTextures.MIC_LISTENING
            AsrState.PROCESSING -> SqdAsrTextures.MIC_PROCESSING
            AsrState.ERROR -> SqdAsrTextures.MIC_ERROR
            AsrState.IDLE -> if (hovered) SqdAsrTextures.MIC_HOVER else SqdAsrTextures.MIC_IDLE
        }

        val shakeX = if (state == AsrState.ERROR) computeErrorShakePx(now - controller.errorSinceMs) else 0
        PixelArtRenderer.drawMicIcon(guiGraphics, iconTex, btnX + 1 + shakeX, btnY + 1, alpha = 1f)

        if (hovered) {
            val tooltip = buildMicTooltip(controller)
            guiGraphics.setComponentTooltipForNextFrame(font, tooltip, mouseX, mouseY)
        }
    }

    private fun renderEditButton(
        minecraft: Minecraft,
        font: Font,
        guiGraphics: GuiGraphics,
        btnX: Int,
        btnY: Int,
        hovered: Boolean,
        mouseX: Int,
        mouseY: Int,
    ) {
        val vanillaChatBg = minecraft.options.getBackgroundColor(Integer.MIN_VALUE)
        val bgColor = if (hovered) 0xBD181A22.toInt() else vanillaChatBg
        val borderColor = if (hovered) 0xB8F5EED8.toInt() else 0x556E7280.toInt()

        guiGraphics.fill(btnX, btnY, btnX + EDIT_BTN_SIZE, btnY + EDIT_BTN_SIZE, bgColor)
        PixelArtRenderer.drawOutline(guiGraphics, btnX, btnY, EDIT_BTN_SIZE, EDIT_BTN_SIZE, borderColor)

        val iconTex = if (hovered) SqdAsrTextures.EDIT_HOVER else SqdAsrTextures.EDIT_IDLE
        PixelArtRenderer.drawMicIcon(guiGraphics, iconTex, btnX + 1, btnY + 1, alpha = 1f)

        if (hovered) {
            val hotkeyLabel = Component.literal("Ctrl+E").setStyle(STYLE_KEY_ACCENT)
            val tooltip = listOf(
                Component.translatable("sqdasr.tooltip.edit.title").setStyle(STYLE_TITLE_IDLE),
                Component.translatable("sqdasr.tooltip.edit.desc").setStyle(STYLE_DESC),
                Component.empty(),
                Component.translatable("sqdasr.tooltip.edit.hotkey", hotkeyLabel).setStyle(STYLE_FOOTER_HINT),
            )
            guiGraphics.setComponentTooltipForNextFrame(font, tooltip, mouseX, mouseY)
        }
    }

    private fun renderFloatingStatusPill(
        controller: SqdAsrController,
        font: Font,
        guiGraphics: GuiGraphics,
        screenWidth: Int,
        micBtnX: Int,
        micBtnY: Int,
        now: Long,
    ) {
        val rawVis = controller.chatPillVisibility
        if (rawVis <= 0.01f) return
        val vis = PixelArtRenderer.easeOutCubic(rawVis)

        val state = controller.state
        val showEq = state == AsrState.LISTENING
        val iconTex = when (state) {
            AsrState.LISTENING -> SqdAsrTextures.MIC_LISTENING
            AsrState.PROCESSING -> SqdAsrTextures.MIC_PROCESSING
            AsrState.ERROR -> SqdAsrTextures.MIC_ERROR
            AsrState.IDLE -> SqdAsrTextures.MIC_IDLE
        }

        val labelText: String
        val labelRgb: Int
        when (state) {
            AsrState.LISTENING -> {
                labelText = Component.translatable("sqdasr.status.listening").string
                labelRgb = 0xFFDAD0
            }

            AsrState.PROCESSING -> {
                val dots = ((controller.processingElapsedMs / 320L) % 3L).toInt() + 1
                labelText = Component.translatable("sqdasr.status.processing").string + ".".repeat(dots)
                labelRgb = 0xC8FFF8
            }

            AsrState.ERROR -> {
                labelText = controller.errorReason ?: Component.translatable("sqdasr.status.error").string
                labelRgb = 0xF09A90
            }

            AsrState.IDLE -> {
                labelText = ""
                labelRgb = 0xF0F2F8
            }
        }

        val mockSuffix = if (controller.isUsingMockTransport && state != AsrState.ERROR) " [Mock]" else ""

        var contentW = 4 + SqdAsrTextures.MIC_SIZE
        if (showEq) {
            contentW += 4 + SqdAsrTextures.EQ_WIDTH
        }
        if (labelText.isNotEmpty()) {
            contentW += 5 + font.width(labelText)
        }
        if (mockSuffix.isNotEmpty()) {
            contentW += font.width(mockSuffix)
        }
        contentW += 6

        val pillW = contentW.coerceAtLeast(48)
        val pillH = PILL_HEIGHT
        val slideOffsetY = ((1f - vis) * 4f).roundToInt()
        val shakeX = if (state == AsrState.ERROR) computeErrorShakePx(now - controller.errorSinceMs) else 0

        val pillX = (micBtnX + shakeX).coerceIn(2, (screenWidth - pillW - 2).coerceAtLeast(2))
        val pillY = micBtnY - pillH - 4 + slideOffsetY

        PixelArtRenderer.drawStatusBg9Slice(guiGraphics, pillX, pillY, pillW, pillH, alpha = vis)

        var drawX = pillX + 4
        val iconBobY = if (state == AsrState.PROCESSING && ((now / 450L) % 2L == 1L)) -1 else 0
        PixelArtRenderer.drawMicIcon(guiGraphics, iconTex, drawX, pillY + 3 + iconBobY, alpha = vis)
        drawX += SqdAsrTextures.MIC_SIZE

        if (showEq) {
            drawX += 4
            PixelArtRenderer.drawEqualizer(guiGraphics, controller.equalizerModel.activePhase, drawX, pillY + 3, alpha = vis)
            drawX += SqdAsrTextures.EQ_WIDTH
        }

        val textY = pillY + (pillH - font.lineHeight) / 2 + 1
        if (labelText.isNotEmpty()) {
            drawX += 5
            guiGraphics.drawString(font, labelText, drawX, textY, PixelArtRenderer.argbText(vis, labelRgb), true)
            drawX += font.width(labelText)
        }
        if (mockSuffix.isNotEmpty()) {
            guiGraphics.drawString(font, mockSuffix, drawX, textY, PixelArtRenderer.argbText(vis * 0.85f, 0x8F9BB0), true)
        }
    }

    private fun buildMicTooltip(controller: SqdAsrController): List<Component> {
        val lines = ArrayList<Component>(5)
        when (controller.state) {
            AsrState.IDLE -> {
                lines.add(Component.translatable("sqdasr.tooltip.idle.title").setStyle(STYLE_TITLE_IDLE))
                lines.add(Component.translatable("sqdasr.tooltip.idle.desc").setStyle(STYLE_DESC))
            }

            AsrState.LISTENING -> {
                lines.add(Component.translatable("sqdasr.tooltip.listening.title").setStyle(STYLE_TITLE_LISTENING))
                lines.add(Component.translatable("sqdasr.tooltip.listening.desc").setStyle(STYLE_DESC))
            }

            AsrState.PROCESSING -> {
                lines.add(Component.translatable("sqdasr.tooltip.processing.title").setStyle(STYLE_TITLE_PROCESSING))
                lines.add(Component.translatable("sqdasr.tooltip.processing.desc").setStyle(STYLE_DESC))
            }

            AsrState.ERROR -> {
                lines.add(Component.translatable("sqdasr.tooltip.error.title").setStyle(STYLE_TITLE_ERROR))
                val reason = controller.errorReason ?: Component.translatable("sqdasr.status.error").string
                lines.add(Component.literal(reason).setStyle(STYLE_DESC_ERROR))
            }
        }

        // Classic Minecraft tooltip spacing (empty line before secondary footer block)
        val hasMock = controller.isUsingMockTransport
        val hasLocal = controller.isUsingLocalWorker
        val hasServer = controller.isUsingServerPlugin
        val keyLabel = SqdAsrClientMod.quickDictateKey.translatedKeyMessage.copy().setStyle(STYLE_KEY_ACCENT)
        if (hasMock || hasLocal || hasServer || controller.state == AsrState.IDLE) {
            lines.add(Component.empty())
            if (controller.state == AsrState.IDLE) {
                lines.add(Component.translatable("sqdasr.tooltip.hotkey_hint", keyLabel).setStyle(STYLE_FOOTER_HINT))
            }
            when {
                hasServer -> lines.add(Component.translatable("sqdasr.tooltip.server_badge").setStyle(STYLE_FOOTER_SERVER))
                hasLocal -> lines.add(Component.translatable("sqdasr.tooltip.local_worker_badge").setStyle(STYLE_FOOTER_LOCAL))
                hasMock -> lines.add(Component.translatable("sqdasr.tooltip.mock_badge").setStyle(STYLE_FOOTER_MOCK))
            }
        }

        return lines
    }

    private fun computeErrorShakePx(elapsedMs: Long): Int {
        if (elapsedMs < 0L || elapsedMs >= 220L) return 0
        return when ((elapsedMs / 44L).toInt()) {
            0 -> -2
            1 -> 2
            2 -> -1
            3 -> 1
            else -> 0
        }
    }

    internal fun fitTailToWidth(font: Font, text: String, maxWidth: Int): String {
        if (maxWidth <= 0 || text.isEmpty()) return ""
        if (font.width(text) <= maxWidth) return text
        val ellipsis = "…"
        val budget = (maxWidth - font.width(ellipsis)).coerceAtLeast(0)
        var start = text.length
        while (start > 0) {
            val candidate = text.substring(start - 1)
            if (font.width(candidate) > budget) break
            start--
        }
        return ellipsis + text.substring(start)
    }
}
