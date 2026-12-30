package zorahm.sqdasr.mod.editor

import com.mojang.blaze3d.platform.cursor.CursorTypes
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.Font
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.input.CharacterEvent
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.Style
import net.minecraft.sounds.SoundEvents
import org.lwjgl.glfw.GLFW
import zorahm.sqdasr.mod.SqdAsrClientMod
import zorahm.sqdasr.mod.controller.DictationSurface
import zorahm.sqdasr.mod.controller.EditorDictationHost
import zorahm.sqdasr.mod.controller.SqdAsrController
import zorahm.sqdasr.mod.ui.PixelArtRenderer
import zorahm.sqdasr.mod.ui.SqdAsrTextures
import zorahm.sqdasr.protocol.AsrState
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/**
 * Floating vanilla pixel-art multiline chat message editor (`status_bg` 9-slice),
 * keeping the live Minecraft world and incoming chat visible behind it (no screen dim or blur).
 *
 * Features full mouse selection (click, drag, double-click word, triple-click all),
 * Cyrillic/Latin word navigation, clipboard sanitization, grouped typing + atomic ASR Undo/Redo,
 * inline `#9A9A9A` interim preview, `#FFFFFF` word pop-in, and targeted selection redictation.
 */
class ExpandedChatEditorScreen(
    initialText: String,
    initialCursor: Int = initialText.length,
    initialAnchor: Int = initialCursor,
) : Screen(Component.translatable("sqdasr.editor.title")), EditorDictationHost {

    override val textModel: MultilineTextModel = MultilineTextModel(
        initialText = initialText,
        initialCursor = initialCursor,
        initialAnchor = initialAnchor,
    )

    // Window animation state (monotonic deltaTimeMs)
    private var visibility: Float = 0f
    private var closing: Boolean = false
    private var pendingCloseAction: (() -> Unit)? = null
    private var lastFrameNano: Long = 0L

    // Caret & mouse interaction state
    private var caretResetTimeMs: Long = System.nanoTime() / 1_000_000L
    private var isDraggingSelection: Boolean = false
    private var lastClickTimeMs: Long = 0L
    private var lastClickX: Double = 0.0
    private var lastClickY: Double = 0.0
    private var clickStreak: Int = 0
    private var scrollOffsetPx: Int = 0

    // Cached responsive layout geometry updated on init/resize/render
    private var layout: Layout = Layout.EMPTY

    override fun isPauseScreen(): Boolean = false

    override fun isAllowedInPortal(): Boolean = true

    override fun init() {
        super.init()
        layout = computeLayout(width, height, font)
        SqdAsrClientMod.controllerOrNull()?.onEditorAttached(this)
        resetCaretBlink()
        ensureCaretVisible()
    }

    override fun removed() {
        SqdAsrClientMod.controllerOrNull()?.onEditorClosed(this)
        super.removed()
    }

    override fun renderBackground(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        // Intentionally no dim and no blur so the live world and incoming chat remain fully visible.
    }

    override fun onEditorAsrFinalApplied(result: AsrApplyResult) {
        resetCaretBlink()
        ensureCaretVisible()
    }

    override fun render(guiGraphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        val controller = SqdAsrClientMod.controllerOrNull()
        val nowNano = System.nanoTime()
        val dtMs = if (lastFrameNano == 0L) 16.0 else ((nowNano - lastFrameNano) / 1_000_000.0).coerceIn(0.0, 100.0)
        lastFrameNano = nowNano

        val targetVis = if (closing) 0f else 1f
        val tau = if (closing) 28.0 else 44.0
        val stepAlpha = (1.0 - exp(-dtMs / tau)).toFloat()
        visibility += (targetVis - visibility) * stepAlpha
        if (abs(targetVis - visibility) < 0.008f) visibility = targetVis

        if (closing && visibility <= 0.04f) {
            val action = pendingCloseAction
            pendingCloseAction = null
            action?.invoke()
            return
        }

        controller?.updateAnimations(chatButtonHovered = false)
        val vis = PixelArtRenderer.easeOutCubic(visibility)
        if (vis <= 0.01f) return

        val now = controller?.nowMs() ?: (nowNano / 1_000_000L)
        val slideY = ((1f - vis) * 6f).roundToInt()
        layout = computeLayout(width, height, font, slideY)

        // 1. Main floating slate 9-slice panel (status_bg.png)
        PixelArtRenderer.drawStatusBg9Slice(guiGraphics, layout.winX, layout.winY, layout.winW, layout.winH, alpha = vis)

        // 2. Compact header strip (title + subtle shortcut hint)
        val headerTextY = layout.winY + 6
        guiGraphics.drawString(
            font,
            Component.translatable("sqdasr.editor.title"),
            layout.winX + PAD_X,
            headerTextY,
            PixelArtRenderer.argbText(vis, 0xE6EAF2),
            true,
        )
        val hintComp = Component.translatable("sqdasr.editor.hint")
        val hintW = font.width(hintComp)
        if (layout.winW - PAD_X * 2 - font.width(title) > hintW + 12) {
            guiGraphics.drawString(
                font,
                hintComp,
                layout.winX + layout.winW - PAD_X - hintW,
                headerTextY,
                PixelArtRenderer.argbText(vis * 0.85f, 0x7E8698),
                true,
            )
        }
        guiGraphics.fill(
            layout.winX + 3,
            layout.winY + HEADER_H - 1,
            layout.winX + layout.winW - 3,
            layout.winY + HEADER_H,
            PixelArtRenderer.argb(0.55f * vis, 0x3A3F4F),
        )

        // 3. Recessed multiline text viewport
        renderTextViewport(guiGraphics, controller, mouseX, mouseY, vis, now)

        // 4. Bottom control bar (Mic + Equalizer/Status on left; Counter + Clear + Send on right)
        renderBottomBar(guiGraphics, controller, mouseX, mouseY, vis, now)
    }

    private fun renderTextViewport(
        guiGraphics: GuiGraphics,
        controller: SqdAsrController?,
        mouseX: Int,
        mouseY: Int,
        vis: Float,
        now: Long,
    ) {
        val vx = layout.viewX
        val vy = layout.viewY
        val vw = layout.viewW
        val vh = layout.viewH

        val isEditorAsr = controller?.surface == DictationSurface.EDITOR_SCREEN
        val asrState = if (isEditorAsr) controller.state else AsrState.IDLE

        // Dark recessed slate fill + state-aware 1px border
        guiGraphics.fill(vx, vy, vx + vw, vy + vh, PixelArtRenderer.argb(0.76f * vis, 0x0B0C11))
        val borderColor = when (asrState) {
            AsrState.LISTENING -> PixelArtRenderer.argb(0.82f * vis, 0xD9382E)
            AsrState.PROCESSING -> PixelArtRenderer.argb(0.78f * vis, 0x3CC8BE)
            else -> PixelArtRenderer.argb(0.75f * vis, 0x343948)
        }
        PixelArtRenderer.drawOutline(guiGraphics, vx, vy, vw, vh, borderColor)

        if (isInside(mouseX.toDouble(), mouseY.toDouble(), vx, vy, vw, vh)) {
            guiGraphics.requestCursor(CursorTypes.IBEAM)
        }

        // 1px animated Sculk shimmer bar along the bottom edge of the text viewport during Processing
        if (asrState == AsrState.PROCESSING) {
            PixelArtRenderer.drawProcessingShimmerBar(guiGraphics, vx + 1, vy + vh - 2, vw - 2, now, alpha = vis)
        }

        val textAreaX = vx + TEXT_PAD_X
        val textAreaY = vy + TEXT_PAD_Y
        val textAreaW = (vw - TEXT_PAD_X * 2).coerceAtLeast(24)
        val textAreaH = (vh - TEXT_PAD_Y * 2).coerceAtLeast(LINE_HEIGHT)

        val measurer = TextMeasurer { font.width(it) }
        val interim = if (isEditorAsr) controller.editorInterimText else ""

        guiGraphics.enableScissor(vx + 2, vy + 2, vx + vw - 2, vy + vh - 2)

        if (interim.isNotEmpty() && controller != null) {
            renderTextWithInlineInterim(
                guiGraphics = guiGraphics,
                controller = controller,
                measurer = measurer,
                textAreaX = textAreaX,
                textAreaY = textAreaY,
                textAreaW = textAreaW,
                textAreaH = textAreaH,
                interim = interim,
                vis = vis,
                now = now,
            )
        } else {
            renderStandardText(
                guiGraphics = guiGraphics,
                controller = controller,
                measurer = measurer,
                textAreaX = textAreaX,
                textAreaY = textAreaY,
                textAreaW = textAreaW,
                textAreaH = textAreaH,
                asrState = asrState,
                vis = vis,
                now = now,
            )
        }

        guiGraphics.disableScissor()
    }

    private fun renderStandardText(
        guiGraphics: GuiGraphics,
        controller: SqdAsrController?,
        measurer: TextMeasurer,
        textAreaX: Int,
        textAreaY: Int,
        textAreaW: Int,
        textAreaH: Int,
        asrState: AsrState,
        vis: Float,
        now: Long,
    ) {
        val text = textModel.text
        val lines = textModel.wrapLines(textAreaW, measurer)
        clampScroll(lines.size, textAreaH)

        if (text.isEmpty()) {
            guiGraphics.drawString(
                font,
                Component.translatable("sqdasr.editor.placeholder"),
                textAreaX,
                textAreaY,
                PixelArtRenderer.argbText(vis * 0.65f, 0x7A8194),
                false,
            )
        }

        val hasSelection = textModel.hasSelection
        val selStart = textModel.selectionStart
        val selEnd = textModel.selectionEnd

        val targetActive = controller != null &&
            controller.surface == DictationSurface.EDITOR_SCREEN &&
            (asrState == AsrState.LISTENING || asrState == AsrState.PROCESSING) &&
            controller.editorTargetEnd > controller.editorTargetStart

        val highlightStart = if (targetActive) controller.editorTargetStart else selStart
        val highlightEnd = if (targetActive) controller.editorTargetEnd else selEnd
        val showHighlight = targetActive || hasSelection
        val highlightColor = when {
            targetActive && asrState == AsrState.LISTENING -> PixelArtRenderer.argb(0.42f * vis, 0xDF231B)
            targetActive && asrState == AsrState.PROCESSING -> PixelArtRenderer.argb(0.40f * vis, 0x22B8B4)
            else -> PixelArtRenderer.argb(0.58f * vis, 0x3D63A8)
        }

        val animator = controller?.editorWordPopAnimator
        val hasPop = animator != null && animator.hasActive(now)

        for (lineIdx in lines.indices) {
            val line = lines[lineIdx]
            val rowY = textAreaY + lineIdx * LINE_HEIGHT - scrollOffsetPx
            if (rowY + LINE_HEIGHT < layout.viewY || rowY > layout.viewY + layout.viewH) continue

            // Selection / targeted redictation highlight rectangle on this visual line
            if (showHighlight && highlightEnd > line.startIndex && highlightStart < line.endIndex) {
                val ls = highlightStart.coerceIn(line.startIndex, line.displayEndIndex)
                val le = highlightEnd.coerceIn(line.startIndex, line.displayEndIndex)
                val sx = textAreaX + font.width(text.substring(line.startIndex, ls))
                var ex = textAreaX + font.width(text.substring(line.startIndex, le))
                // Show a small 3px trailing highlight stub if selection wraps onto next line
                if (highlightEnd >= line.endIndex && line.endIndex > line.displayEndIndex) {
                    ex += 3
                }
                if (ex > sx) {
                    guiGraphics.fill(sx, rowY - 1, ex, rowY + font.lineHeight + 1, highlightColor)
                }
            }

            // Text glyphs (with crisp 140 ms ease-out pop-in for newly confirmed FINAL words)
            val lineStr = line.displayText(text)
            if (lineStr.isNotEmpty()) {
                if (!hasPop) {
                    guiGraphics.drawString(font, lineStr, textAreaX, rowY, PixelArtRenderer.argbText(vis, 0xFFFFFF), true)
                } else {
                    drawPopAnimatedLine(guiGraphics, text, line.startIndex, line.displayEndIndex, textAreaX, rowY, vis, now, animator)
                }
            }
        }

        // Blinking 1px vertical caret
        val blinkVisible = ((now - caretResetTimeMs) / 520L) % 2L == 0L
        if (blinkVisible && !closing) {
            val caretPos = textModel.cursorToVisual(lines, textModel.cursor, measurer)
            val cx = textAreaX + caretPos.xPx
            val cy = textAreaY + caretPos.lineIndex * LINE_HEIGHT - scrollOffsetPx
            guiGraphics.fill(cx, cy - 1, cx + 1, cy + font.lineHeight + 1, PixelArtRenderer.argb(vis, 0xF5F5F5))
        }
    }

    /**
     * Splices live `#9A9A9A` `INTERIM` draft right into the wrapped text flow at the caret or
     * targeted selection range so following words reflow smoothly without any overlap.
     */
    private fun renderTextWithInlineInterim(
        guiGraphics: GuiGraphics,
        controller: SqdAsrController,
        measurer: TextMeasurer,
        textAreaX: Int,
        textAreaY: Int,
        textAreaW: Int,
        textAreaH: Int,
        interim: String,
        vis: Float,
        now: Long,
    ) {
        val base = textModel.text
        val targetStart = controller.editorTargetStart.coerceIn(0, base.length)
        val targetEnd = controller.editorTargetEnd.coerceIn(targetStart, base.length)
        val before = base.substring(0, targetStart)
        val after = base.substring(targetEnd)
        val interimPiece = MultilineTextModel.buildSmartSpacedInsertion(before, interim, after)
        val combined = before + interimPiece + after

        val interimStart = before.length
        val interimEnd = before.length + interimPiece.length

        val lines = MultilineTextModel.wrapString(combined, textAreaW, measurer)
        clampScroll(lines.size, textAreaH)

        // Keep the end of the live interim draft scrolled into view
        val endVis = MultilineTextModel.indexToVisual(combined, lines, interimEnd, measurer)
        val endY = endVis.lineIndex * LINE_HEIGHT
        if (endY + LINE_HEIGHT > scrollOffsetPx + textAreaH) {
            scrollOffsetPx = (endY + LINE_HEIGHT - textAreaH).coerceAtLeast(0)
        }

        val animator = controller.editorWordPopAnimator
        val hasPop = animator.hasActive(now)
        val interimColor = PixelArtRenderer.argbText(vis, 0x9A9A9A)
        val finalColor = PixelArtRenderer.argbText(vis, 0xFFFFFF)

        for (lineIdx in lines.indices) {
            val line = lines[lineIdx]
            val rowY = textAreaY + lineIdx * LINE_HEIGHT - scrollOffsetPx
            if (rowY + LINE_HEIGHT < layout.viewY || rowY > layout.viewY + layout.viewH) continue

            var curX = textAreaX
            var i = line.startIndex
            while (i < line.displayEndIndex) {
                val cp = combined.codePointAt(i)
                val step = Character.charCount(cp)
                val ch = combined.substring(i, i + step)

                when {
                    i in interimStart until interimEnd -> {
                        guiGraphics.drawString(font, ch, curX, rowY, interimColor, true)
                    }

                    hasPop && i < interimStart -> {
                        val sample = animator.sampleChar(i, now)
                        if (sample != null) {
                            guiGraphics.drawString(
                                font,
                                ch,
                                curX,
                                rowY + sample.offsetY,
                                PixelArtRenderer.argbText(vis * sample.alpha, 0xFFFFFF),
                                true,
                            )
                        } else {
                            guiGraphics.drawString(font, ch, curX, rowY, finalColor, true)
                        }
                    }

                    else -> {
                        guiGraphics.drawString(font, ch, curX, rowY, finalColor, true)
                    }
                }
                curX += font.width(ch)
                i += step
            }
        }

        // Subtle live caret right after the grey INTERIM block
        val cx = textAreaX + endVis.xPx
        val cy = textAreaY + endVis.lineIndex * LINE_HEIGHT - scrollOffsetPx
        guiGraphics.fill(cx, cy - 1, cx + 1, cy + font.lineHeight + 1, PixelArtRenderer.argb(0.75f * vis, 0xB8C0D0))
    }

    private fun drawPopAnimatedLine(
        guiGraphics: GuiGraphics,
        source: String,
        start: Int,
        end: Int,
        startX: Int,
        rowY: Int,
        vis: Float,
        now: Long,
        animator: zorahm.sqdasr.mod.ui.WordPopAnimator,
    ) {
        var curX = startX
        var i = start
        val solidColor = PixelArtRenderer.argbText(vis, 0xFFFFFF)
        while (i < end) {
            val cp = source.codePointAt(i)
            val step = Character.charCount(cp)
            val ch = source.substring(i, i + step)
            val sample = animator.sampleChar(i, now)
            if (sample != null) {
                guiGraphics.drawString(
                    font,
                    ch,
                    curX,
                    rowY + sample.offsetY,
                    PixelArtRenderer.argbText(vis * sample.alpha, 0xFFFFFF),
                    true,
                )
            } else {
                guiGraphics.drawString(font, ch, curX, rowY, solidColor, true)
            }
            curX += font.width(ch)
            i += step
        }
    }

    private fun renderBottomBar(
        guiGraphics: GuiGraphics,
        controller: SqdAsrController?,
        mouseX: Int,
        mouseY: Int,
        vis: Float,
        now: Long,
    ) {
        val state = controller?.state ?: AsrState.IDLE
        val micHovered = isInside(mouseX.toDouble(), mouseY.toDouble(), layout.micX, layout.micY, MIC_BTN_SIZE, MIC_BTN_SIZE)

        // 1. Left: 18x18 Mic button (strict 1:1 16x16 icon)
        val micBg = when (state) {
            AsrState.LISTENING -> PixelArtRenderer.argb(0.78f * vis, 0x300C0E)
            AsrState.PROCESSING -> PixelArtRenderer.argb(0.76f * vis, 0x0C2226)
            AsrState.ERROR -> PixelArtRenderer.argb(0.76f * vis, 0x201012)
            AsrState.IDLE -> if (micHovered) PixelArtRenderer.argb(0.78f * vis, 0x1E212C) else PixelArtRenderer.argb(0.68f * vis, 0x14161F)
        }
        val micBorder = when (state) {
            AsrState.LISTENING -> PixelArtRenderer.argb(0.88f * vis, 0xFF5846)
            AsrState.PROCESSING -> PixelArtRenderer.argb(0.84f * vis, 0x54E8DA)
            AsrState.ERROR -> PixelArtRenderer.argb(0.82f * vis, 0xB0362C)
            AsrState.IDLE -> if (micHovered) PixelArtRenderer.argb(0.80f * vis, 0xF5EED8) else PixelArtRenderer.argb(0.55f * vis, 0x5D6375)
        }
        guiGraphics.fill(layout.micX, layout.micY, layout.micX + MIC_BTN_SIZE, layout.micY + MIC_BTN_SIZE, micBg)
        PixelArtRenderer.drawOutline(guiGraphics, layout.micX, layout.micY, MIC_BTN_SIZE, MIC_BTN_SIZE, micBorder)

        val micTex = when (state) {
            AsrState.LISTENING -> SqdAsrTextures.MIC_LISTENING
            AsrState.PROCESSING -> SqdAsrTextures.MIC_PROCESSING
            AsrState.ERROR -> SqdAsrTextures.MIC_ERROR
            AsrState.IDLE -> if (micHovered) SqdAsrTextures.MIC_HOVER else SqdAsrTextures.MIC_IDLE
        }
        val shakeX = if (state == AsrState.ERROR && controller != null) computeErrorShakePx(now - controller.errorSinceMs) else 0
        val bobY = if (state == AsrState.PROCESSING && ((now / 450L) % 2L == 1L)) -1 else 0
        PixelArtRenderer.drawMicIcon(guiGraphics, micTex, layout.micX + 1 + shakeX, layout.micY + 1 + bobY, alpha = vis)

        // 2. Left-adjacent live RMS equalizer / status text
        val statusX = layout.micX + MIC_BTN_SIZE + 5
        val statusMaxX = layout.counterX - 6
        val textMidY = layout.micY + (MIC_BTN_SIZE - font.lineHeight) / 2 + 1
        if (controller != null && statusMaxX > statusX + 12) {
            when (state) {
                AsrState.LISTENING -> {
                    PixelArtRenderer.drawEqualizer(guiGraphics, controller.equalizerModel.activePhase, statusX, layout.micY + 1, alpha = vis)
                    val labelX = statusX + SqdAsrTextures.EQ_WIDTH + 5
                    val lbl = Component.translatable("sqdasr.status.listening").string
                    if (labelX + font.width(lbl) <= statusMaxX) {
                        guiGraphics.drawString(font, lbl, labelX, textMidY, PixelArtRenderer.argbText(vis, 0xFFDAD0), true)
                    }
                }

                AsrState.PROCESSING -> {
                    val dots = ((controller.processingElapsedMs / 320L) % 3L).toInt() + 1
                    val lbl = Component.translatable("sqdasr.status.processing").string + ".".repeat(dots)
                    val clipped = font.plainSubstrByWidth(lbl, statusMaxX - statusX)
                    guiGraphics.drawString(font, clipped, statusX, textMidY, PixelArtRenderer.argbText(vis, 0xC8FFF8), true)
                }

                AsrState.ERROR -> {
                    val reason = controller.errorReason ?: Component.translatable("sqdasr.status.error").string
                    val clipped = font.plainSubstrByWidth(reason, statusMaxX - statusX)
                    guiGraphics.drawString(font, clipped, statusX, textMidY, PixelArtRenderer.argbText(vis, 0xF09A90), true)
                }

                AsrState.IDLE -> {
                    if (textModel.hasSelection) {
                        val hint = Component.translatable("sqdasr.tooltip.editor_mic.replace_hint").string
                        if (statusX + font.width(hint) <= statusMaxX) {
                            guiGraphics.drawString(font, hint, statusX, textMidY, PixelArtRenderer.argbText(vis * 0.85f, 0x8BA5C9), true)
                        }
                    }
                }
            }
        }

        // 3. Right: Character counter N/256 (right-aligned against Clear button so width never jitters)
        val count = textModel.text.length
        val counterText = "$count/${textModel.maxLength}"
        val counterRgb = when {
            count >= textModel.maxLength -> 0xFF5E54
            count >= 220 -> 0xF2B84B
            else -> 0x9AA2B4
        }
        val counterDrawX = layout.clearX - 8 - font.width(counterText)
        guiGraphics.drawString(font, counterText, counterDrawX, textMidY, PixelArtRenderer.argbText(vis, counterRgb), true)

        // 4. Compact vanilla-slate "Clear" button
        val canClear = textModel.text.isNotEmpty()
        val clearHovered = canClear && isInside(mouseX.toDouble(), mouseY.toDouble(), layout.clearX, layout.btnY, layout.clearW, ACTION_BTN_H)
        renderSlateButton(
            guiGraphics = guiGraphics,
            x = layout.clearX,
            y = layout.btnY,
            w = layout.clearW,
            h = ACTION_BTN_H,
            label = Component.translatable("sqdasr.editor.clear").string,
            enabled = canClear,
            hovered = clearHovered,
            accent = false,
            vis = vis,
        )

        // 5. Compact accented vanilla-slate "Send" button
        val canSend = textModel.text.isNotBlank()
        val sendHovered = canSend && isInside(mouseX.toDouble(), mouseY.toDouble(), layout.sendX, layout.btnY, layout.sendW, ACTION_BTN_H)
        renderSlateButton(
            guiGraphics = guiGraphics,
            x = layout.sendX,
            y = layout.btnY,
            w = layout.sendW,
            h = ACTION_BTN_H,
            label = Component.translatable("sqdasr.editor.send").string,
            enabled = canSend,
            hovered = sendHovered,
            accent = true,
            vis = vis,
        )

        if (micHovered && controller != null) {
            guiGraphics.setComponentTooltipForNextFrame(font, buildEditorMicTooltip(controller), mouseX, mouseY)
        }
    }

    private fun renderSlateButton(
        guiGraphics: GuiGraphics,
        x: Int,
        y: Int,
        w: Int,
        h: Int,
        label: String,
        enabled: Boolean,
        hovered: Boolean,
        accent: Boolean,
        vis: Float,
    ) {
        val bgRgb = when {
            !enabled -> 0x12141B
            accent && hovered -> 0x1A3E42
            accent -> 0x142D32
            hovered -> 0x242836
            else -> 0x181B25
        }
        val borderRgb = when {
            !enabled -> 0x2E3240
            accent && hovered -> 0x54E8DA
            accent -> 0x2F8E8B
            hovered -> 0xE6DFC8
            else -> 0x4E5466
        }
        val textRgb = when {
            !enabled -> 0x5F6575
            accent && hovered -> 0xE4FFF9
            accent -> 0xB8F0EA
            hovered -> 0xFFFBF0
            else -> 0xD0D5E0
        }

        guiGraphics.fill(x, y, x + w, y + h, PixelArtRenderer.argb(0.84f * vis, bgRgb))
        PixelArtRenderer.drawOutline(guiGraphics, x, y, w, h, PixelArtRenderer.argb(0.86f * vis, borderRgb))
        val tx = x + (w - font.width(label)) / 2
        val ty = y + (h - font.lineHeight) / 2 + 1
        guiGraphics.drawString(font, label, tx, ty, PixelArtRenderer.argbText(vis, textRgb), true)
    }

    private fun buildEditorMicTooltip(controller: SqdAsrController): List<Component> {
        val lines = ArrayList<Component>(5)
        when (controller.state) {
            AsrState.IDLE -> {
                lines.add(Component.translatable("sqdasr.tooltip.idle.title").setStyle(STYLE_TITLE_IDLE))
                if (textModel.hasSelection) {
                    lines.add(Component.translatable("sqdasr.tooltip.editor_mic.replace_hint").setStyle(STYLE_REPLACE_HINT))
                } else {
                    lines.add(Component.translatable("sqdasr.tooltip.idle.desc").setStyle(STYLE_DESC))
                }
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

        if (controller.isUsingServerPlugin || controller.isUsingLocalWorker || controller.isUsingMockTransport) {
            lines.add(Component.empty())
            when {
                controller.isUsingServerPlugin -> lines.add(Component.translatable("sqdasr.tooltip.server_badge").setStyle(STYLE_FOOTER_SERVER))
                controller.isUsingLocalWorker -> lines.add(Component.translatable("sqdasr.tooltip.local_worker_badge").setStyle(STYLE_FOOTER_LOCAL))
                else -> lines.add(Component.translatable("sqdasr.tooltip.mock_badge").setStyle(STYLE_FOOTER_MOCK))
            }
        }
        return lines
    }

    // --- Mouse handling ---

    override fun mouseClicked(event: MouseButtonEvent, isDoubleClick: Boolean): Boolean {
        if (closing) return true
        if (event.button() != 0) return super.mouseClicked(event, isDoubleClick)

        val mx = event.x()
        val my = event.y()
        val controller = SqdAsrClientMod.controllerOrNull()
        val now = controller?.nowMs() ?: (System.nanoTime() / 1_000_000L)

        // 1. Mic button click (never loses editor focus!)
        if (isInside(mx, my, layout.micX, layout.micY, MIC_BTN_SIZE, MIC_BTN_SIZE)) {
            playClickSound()
            controller?.onEditorMicButtonClicked()
            resetCaretBlink()
            return true
        }

        // 2. Clear button click (atomic Undo step, never loses focus!)
        if (isInside(mx, my, layout.clearX, layout.btnY, layout.clearW, ACTION_BTN_H)) {
            if (textModel.text.isNotEmpty()) {
                playClickSound()
                controller?.onUserManualEditorEdit()
                textModel.clearAll(now)
                scrollOffsetPx = 0
                resetCaretBlink()
            }
            return true
        }

        // 3. Send button click
        if (isInside(mx, my, layout.sendX, layout.btnY, layout.sendW, ACTION_BTN_H)) {
            if (textModel.text.isNotBlank()) {
                playClickSound()
                sendAndClose()
            }
            return true
        }

        // 4. Text viewport click (single click, shift-select, double-click word, triple-click all)
        if (isInside(mx, my, layout.viewX, layout.viewY, layout.viewW, layout.viewH)) {
            controller?.onUserManualEditorEdit()
            val hitIndex = hitTestMouse(mx, my)

            val isSameSpot = (now - lastClickTimeMs) <= MULTI_CLICK_MS &&
                abs(mx - lastClickX) <= 4.0 &&
                abs(my - lastClickY) <= 4.0
            clickStreak = if (isSameSpot) ((clickStreak % 3) + 1) else 1
            lastClickTimeMs = now
            lastClickX = mx
            lastClickY = my

            when (clickStreak) {
                2 -> {
                    textModel.selectWordAt(hitIndex)
                    isDraggingSelection = false
                }

                3 -> {
                    textModel.selectAll()
                    isDraggingSelection = false
                }

                else -> {
                    val shift = Minecraft.getInstance().hasShiftDown()
                    textModel.setCursorFromClick(hitIndex, extendSelection = shift)
                    isDraggingSelection = true
                }
            }
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }

        // 5. Clicking outside the floating window returns cleanly to ChatScreen with current text
        if (!isInside(mx, my, layout.winX, layout.winY, layout.winW, layout.winH)) {
            beginReturnToChat()
            return true
        }

        return true
    }

    override fun mouseDragged(event: MouseButtonEvent, dragX: Double, dragY: Double): Boolean {
        if (isDraggingSelection && event.button() == 0 && !closing) {
            val hitIndex = hitTestMouse(event.x(), event.y())
            textModel.dragSelectionTo(hitIndex)
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }
        return super.mouseDragged(event, dragX, dragY)
    }

    override fun mouseReleased(event: MouseButtonEvent): Boolean {
        if (event.button() == 0) {
            isDraggingSelection = false
        }
        return super.mouseReleased(event)
    }

    override fun mouseScrolled(mouseX: Double, mouseY: Double, scrollX: Double, scrollY: Double): Boolean {
        if (isInside(mouseX, mouseY, layout.viewX, layout.viewY, layout.viewW, layout.viewH)) {
            val lines = currentWrappedLines()
            val textAreaH = (layout.viewH - TEXT_PAD_Y * 2).coerceAtLeast(LINE_HEIGHT)
            val maxScroll = (lines.size * LINE_HEIGHT - textAreaH).coerceAtLeast(0)
            scrollOffsetPx = (scrollOffsetPx - (scrollY * LINE_HEIGHT).roundToInt()).coerceIn(0, maxScroll)
            return true
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)
    }

    // --- Keyboard handling ---

    override fun keyPressed(event: KeyEvent): Boolean {
        val key = event.key()
        val ctrl = event.hasControlDown()
        val shift = event.hasShiftDown()
        val controller = SqdAsrClientMod.controllerOrNull()
        val now = controller?.nowMs() ?: (System.nanoTime() / 1_000_000L)

        // Esc or Ctrl+E -> return edited text cleanly to ChatScreen
        if (key == GLFW.GLFW_KEY_ESCAPE || (ctrl && key == GLFW.GLFW_KEY_E)) {
            if (closing) {
                val action = pendingCloseAction
                pendingCloseAction = null
                action?.invoke()
            } else {
                beginReturnToChat()
            }
            return true
        }

        if (closing) return true

        // Enter / Numpad Enter -> send immediately to Minecraft chat and close
        if (event.isConfirmation) {
            sendAndClose()
            return true
        }

        // Undo / Redo (Ctrl+Z, Ctrl+Shift+Z, Ctrl+Y)
        if (ctrl && key == GLFW.GLFW_KEY_Z) {
            controller?.onUserManualEditorEdit()
            if (shift) textModel.redo() else textModel.undo()
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }
        if (ctrl && key == GLFW.GLFW_KEY_Y) {
            controller?.onUserManualEditorEdit()
            textModel.redo()
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }

        // Select All / Copy / Cut / Paste
        if (event.isSelectAll) {
            controller?.onUserManualEditorEdit()
            textModel.selectAll()
            resetCaretBlink()
            return true
        }
        if (event.isCopy) {
            val selected = textModel.selectedText
            if (selected.isNotEmpty()) {
                minecraft.keyboardHandler.clipboard = selected
            }
            return true
        }
        if (event.isCut) {
            controller?.onUserManualEditorEdit()
            val cut = textModel.cutSelected(now)
            if (cut.isNotEmpty()) {
                minecraft.keyboardHandler.clipboard = cut
            }
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }
        if (event.isPaste) {
            controller?.onUserManualEditorEdit()
            val raw = minecraft.keyboardHandler.clipboard
            textModel.paste(raw, now)
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }

        // Deletion
        if (key == GLFW.GLFW_KEY_BACKSPACE) {
            controller?.onUserManualEditorEdit()
            textModel.deleteBackward(byWord = ctrl, nowMs = now)
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }
        if (key == GLFW.GLFW_KEY_DELETE) {
            controller?.onUserManualEditorEdit()
            textModel.deleteForward(byWord = ctrl, nowMs = now)
            resetCaretBlink()
            ensureCaretVisible()
            return true
        }

        // Cursor navigation (horizontal, vertical, word, visual line Home/End)
        val measurer = TextMeasurer { font.width(it) }
        val lines = currentWrappedLines()
        when (key) {
            GLFW.GLFW_KEY_LEFT -> {
                controller?.onUserManualEditorEdit()
                textModel.moveLeft(extendSelection = shift, byWord = ctrl)
                resetCaretBlink()
                ensureCaretVisible()
                return true
            }

            GLFW.GLFW_KEY_RIGHT -> {
                controller?.onUserManualEditorEdit()
                textModel.moveRight(extendSelection = shift, byWord = ctrl)
                resetCaretBlink()
                ensureCaretVisible()
                return true
            }

            GLFW.GLFW_KEY_UP -> {
                controller?.onUserManualEditorEdit()
                textModel.moveVertical(-1, extendSelection = shift, lines = lines, measurer = measurer)
                resetCaretBlink()
                ensureCaretVisible()
                return true
            }

            GLFW.GLFW_KEY_DOWN -> {
                controller?.onUserManualEditorEdit()
                textModel.moveVertical(1, extendSelection = shift, lines = lines, measurer = measurer)
                resetCaretBlink()
                ensureCaretVisible()
                return true
            }

            GLFW.GLFW_KEY_HOME -> {
                controller?.onUserManualEditorEdit()
                textModel.moveLineHome(extendSelection = shift, lines = lines, toDocumentStart = ctrl)
                resetCaretBlink()
                ensureCaretVisible()
                return true
            }

            GLFW.GLFW_KEY_END -> {
                controller?.onUserManualEditorEdit()
                textModel.moveLineEnd(extendSelection = shift, lines = lines, toDocumentEnd = ctrl)
                resetCaretBlink()
                ensureCaretVisible()
                return true
            }
        }

        return super.keyPressed(event)
    }

    override fun charTyped(event: CharacterEvent): Boolean {
        if (closing) return true
        if (!event.isAllowedChatCharacter) return false
        val controller = SqdAsrClientMod.controllerOrNull()
        val now = controller?.nowMs() ?: (System.nanoTime() / 1_000_000L)
        controller?.onUserManualEditorEdit()
        textModel.insertTypedChar(event.codepointAsString(), now)
        resetCaretBlink()
        ensureCaretVisible()
        return true
    }

    // --- Helpers ---

    private fun beginReturnToChat() {
        if (closing) return
        closing = true
        val text = textModel.text
        val cur = textModel.cursor
        val anc = textModel.selectionAnchor
        pendingCloseAction = {
            val controller = SqdAsrClientMod.controllerOrNull()
            if (controller != null) {
                controller.returnFromEditorToChat(text, cur, anc)
            } else {
                Minecraft.getInstance().setScreen(net.minecraft.client.gui.screens.ChatScreen(text, false))
            }
        }
    }

    private fun sendAndClose() {
        closing = true
        pendingCloseAction = null
        val controller = SqdAsrClientMod.controllerOrNull()
        if (controller != null) {
            controller.sendChatMessageFromEditor(minecraft, textModel.text)
        } else {
            minecraft.setScreen(null)
        }
    }

    private fun currentWrappedLines(): List<VisualLine> {
        val textAreaW = (layout.viewW - TEXT_PAD_X * 2).coerceAtLeast(24)
        return textModel.wrapLines(textAreaW, TextMeasurer { font.width(it) })
    }

    private fun hitTestMouse(mouseX: Double, mouseY: Double): Int {
        val textAreaX = layout.viewX + TEXT_PAD_X
        val textAreaY = layout.viewY + TEXT_PAD_Y
        val lines = currentWrappedLines()
        val relY = (mouseY - textAreaY + scrollOffsetPx).toInt()
        val lineIdx = if (relY < 0) 0 else (relY / LINE_HEIGHT).coerceIn(0, lines.lastIndex)
        val relX = (mouseX - textAreaX).roundToInt()
        return textModel.visualToCursor(lines, lineIdx, relX, TextMeasurer { font.width(it) })
    }

    private fun ensureCaretVisible() {
        val textAreaH = (layout.viewH - TEXT_PAD_Y * 2).coerceAtLeast(LINE_HEIGHT)
        val lines = currentWrappedLines()
        val pos = textModel.cursorToVisual(lines, textModel.cursor, TextMeasurer { font.width(it) })
        val caretTop = pos.lineIndex * LINE_HEIGHT
        val caretBot = caretTop + LINE_HEIGHT
        if (caretTop < scrollOffsetPx) {
            scrollOffsetPx = caretTop
        } else if (caretBot > scrollOffsetPx + textAreaH) {
            scrollOffsetPx = caretBot - textAreaH
        }
        clampScroll(lines.size, textAreaH)
    }

    private fun clampScroll(lineCount: Int, textAreaH: Int) {
        val maxScroll = (lineCount * LINE_HEIGHT - textAreaH).coerceAtLeast(0)
        scrollOffsetPx = scrollOffsetPx.coerceIn(0, maxScroll)
    }

    private fun resetCaretBlink() {
        caretResetTimeMs = System.nanoTime() / 1_000_000L
    }

    private fun playClickSound() {
        minecraft.soundManager.play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F))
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

    private fun isInside(px: Double, py: Double, x: Int, y: Int, w: Int, h: Int): Boolean =
        px >= x && px < (x + w) && py >= y && py < (y + h)

    private data class Layout(
        val winX: Int,
        val winY: Int,
        val winW: Int,
        val winH: Int,
        val viewX: Int,
        val viewY: Int,
        val viewW: Int,
        val viewH: Int,
        val micX: Int,
        val micY: Int,
        val btnY: Int,
        val sendX: Int,
        val sendW: Int,
        val clearX: Int,
        val clearW: Int,
        val counterX: Int,
    ) {
        companion object {
            val EMPTY = Layout(0, 0, 260, 128, 8, 22, 244, 72, 8, 100, 100, 190, 62, 130, 56, 90)
        }
    }

    private fun computeLayout(screenW: Int, screenH: Int, font: Font, slideOffsetY: Int = 0): Layout {
        val maxAvailW = (screenW - 12).coerceAtLeast(200)
        val winW = (screenW * 0.62f).roundToInt().coerceIn(252, 376).coerceAtMost(maxAvailW)

        val desiredViewH = if (screenH < 180) 56 else 78
        val winH = (HEADER_H + 5 + desiredViewH + 6 + BOTTOM_BAR_H + 4).coerceAtMost((screenH - 16).coerceAtLeast(108))
        val viewH = (winH - HEADER_H - BOTTOM_BAR_H - 15).coerceAtLeast(36)

        val winX = (screenW - winW) / 2
        val baseWinY = ((screenH - winH) * 0.72f).roundToInt()
            .coerceIn(8, (screenH - winH - 18).coerceAtLeast(8))
        val winY = baseWinY + slideOffsetY

        val viewX = winX + PAD_X
        val viewY = winY + HEADER_H + 5
        val viewW = winW - PAD_X * 2

        val barY = viewY + viewH + 6
        val micX = winX + PAD_X
        val micY = barY + (BOTTOM_BAR_H - MIC_BTN_SIZE) / 2
        val btnY = barY + (BOTTOM_BAR_H - ACTION_BTN_H) / 2

        val sendLabel = Component.translatable("sqdasr.editor.send").string
        val clearLabel = Component.translatable("sqdasr.editor.clear").string
        val sendW = (font.width(sendLabel) + 14).coerceAtLeast(48)
        val clearW = (font.width(clearLabel) + 12).coerceAtLeast(44)

        val sendX = winX + winW - PAD_X - sendW
        val clearX = sendX - 4 - clearW
        val counterW = font.width("256/256")
        val counterX = clearX - 8 - counterW

        return Layout(
            winX = winX,
            winY = winY,
            winW = winW,
            winH = winH,
            viewX = viewX,
            viewY = viewY,
            viewW = viewW,
            viewH = viewH,
            micX = micX,
            micY = micY,
            btnY = btnY,
            sendX = sendX,
            sendW = sendW,
            clearX = clearX,
            clearW = clearW,
            counterX = counterX,
        )
    }

    companion object {
        private const val PAD_X = 7
        private const val HEADER_H = 19
        private const val BOTTOM_BAR_H = 22
        private const val MIC_BTN_SIZE = 18
        private const val ACTION_BTN_H = 18
        private const val TEXT_PAD_X = 5
        private const val TEXT_PAD_Y = 5
        private const val LINE_HEIGHT = 11
        private const val MULTI_CLICK_MS = 420L

        private val STYLE_TITLE_IDLE: Style = Style.EMPTY.withColor(0xF5F2E8)
        private val STYLE_TITLE_LISTENING: Style = Style.EMPTY.withColor(0xFF6E62)
        private val STYLE_TITLE_PROCESSING: Style = Style.EMPTY.withColor(0x54E8DA)
        private val STYLE_TITLE_ERROR: Style = Style.EMPTY.withColor(0xF07068)
        private val STYLE_DESC: Style = Style.EMPTY.withColor(0xB0B5C0)
        private val STYLE_DESC_ERROR: Style = Style.EMPTY.withColor(0xD8B4B0)
        private val STYLE_REPLACE_HINT: Style = Style.EMPTY.withColor(0x8FB4E8)
        private val STYLE_FOOTER_MOCK: Style = Style.EMPTY.withColor(0x62BDB8)
        private val STYLE_FOOTER_LOCAL: Style = Style.EMPTY.withColor(0x6FE0A8)
        private val STYLE_FOOTER_SERVER: Style = Style.EMPTY.withColor(0xF5B041)
    }
}
