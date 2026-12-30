package zorahm.sqdasr.mod.ui

import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.renderer.RenderPipelines
import net.minecraft.resources.Identifier
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pixel-exact nearest-neighbor GUI rendering utilities for `sqdasr`.
 * All sprites render at strict 1:1 GUI coordinate scale (integer physical pixels per texel).
 */
object PixelArtRenderer {

    fun easeOutCubic(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return 1f - (1f - c).pow(3)
    }

    fun easeInOutSine(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return (-(cos(PI * c) - 1.0) / 2.0).toFloat()
    }

    fun argb(alpha: Float, rgb: Int): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (rgb and 0x00FFFFFF)
    }

    fun argbText(alpha: Float, rgb: Int): Int {
        // Minecraft's font pipeline treats alpha <= 3 specially; keep visible text >= 16.
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(16, 255)
        return (a shl 24) or (rgb and 0x00FFFFFF)
    }

    fun drawMicIcon(guiGraphics: GuiGraphics, texture: Identifier, x: Int, y: Int, alpha: Float = 1f) {
        if (alpha <= 0.01f) return
        guiGraphics.blit(
            RenderPipelines.GUI_TEXTURED,
            texture,
            x,
            y,
            0f,
            0f,
            SqdAsrTextures.MIC_SIZE,
            SqdAsrTextures.MIC_SIZE,
            SqdAsrTextures.MIC_SIZE,
            SqdAsrTextures.MIC_SIZE,
            argb(alpha, 0xFFFFFF),
        )
    }

    fun drawEqualizer(guiGraphics: GuiGraphics, phase: Int, x: Int, y: Int, alpha: Float = 1f) {
        if (alpha <= 0.01f) return
        val texture = SqdAsrTextures.EQ_FRAMES[phase.coerceIn(0, SqdAsrTextures.EQ_FRAMES.lastIndex)]
        guiGraphics.blit(
            RenderPipelines.GUI_TEXTURED,
            texture,
            x,
            y,
            0f,
            0f,
            SqdAsrTextures.EQ_WIDTH,
            SqdAsrTextures.EQ_HEIGHT,
            SqdAsrTextures.EQ_WIDTH,
            SqdAsrTextures.EQ_HEIGHT,
            argb(alpha, 0xFFFFFF),
        )
    }

    /**
     * Renders `status_bg.png` (48x22, 3px pixel-beveled border) as a crisp 9-slice panel
     * without distorting corners or edge thickness.
     */
    fun drawStatusBg9Slice(
        guiGraphics: GuiGraphics,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        alpha: Float = 1f,
    ) {
        if (alpha <= 0.01f || width < 6 || height < 6) return
        val tex = SqdAsrTextures.STATUS_BG
        val tw = SqdAsrTextures.STATUS_BG_TEX_WIDTH
        val th = SqdAsrTextures.STATUS_BG_TEX_HEIGHT
        val b = SqdAsrTextures.STATUS_BG_BORDER
        val innerDstW = width - b * 2
        val innerDstH = height - b * 2
        val innerSrcW = tw - b * 2
        val innerSrcH = th - b * 2
        val color = argb(alpha, 0xFFFFFF)

        // 4 unstretched corners (3x3 each)
        blitSlice(guiGraphics, tex, x, y, 0f, 0f, b, b, b, b, tw, th, color)
        blitSlice(guiGraphics, tex, x + width - b, y, (tw - b).toFloat(), 0f, b, b, b, b, tw, th, color)
        blitSlice(guiGraphics, tex, x, y + height - b, 0f, (th - b).toFloat(), b, b, b, b, tw, th, color)
        blitSlice(
            guiGraphics,
            tex,
            x + width - b,
            y + height - b,
            (tw - b).toFloat(),
            (th - b).toFloat(),
            b,
            b,
            b,
            b,
            tw,
            th,
            color,
        )

        // Top & bottom straight edges
        if (innerDstW > 0) {
            blitSlice(guiGraphics, tex, x + b, y, b.toFloat(), 0f, innerDstW, b, innerSrcW, b, tw, th, color)
            blitSlice(
                guiGraphics,
                tex,
                x + b,
                y + height - b,
                b.toFloat(),
                (th - b).toFloat(),
                innerDstW,
                b,
                innerSrcW,
                b,
                tw,
                th,
                color,
            )
        }

        // Left & right straight edges
        if (innerDstH > 0) {
            blitSlice(guiGraphics, tex, x, y + b, 0f, b.toFloat(), b, innerDstH, b, innerSrcH, tw, th, color)
            blitSlice(
                guiGraphics,
                tex,
                x + width - b,
                y + b,
                (tw - b).toFloat(),
                b.toFloat(),
                b,
                innerDstH,
                b,
                innerSrcH,
                tw,
                th,
                color,
            )
        }

        // Interior translucent slate fill
        if (innerDstW > 0 && innerDstH > 0) {
            blitSlice(guiGraphics, tex, x + b, y + b, b.toFloat(), b.toFloat(), innerDstW, innerDstH, innerSrcW, innerSrcH, tw, th, color)
        }
    }

    /**
     * Draws a crisp 1px Sculk-turquoise animated shimmer bar along the bottom edge of an input or HUD pill.
     */
    fun drawProcessingShimmerBar(
        guiGraphics: GuiGraphics,
        x: Int,
        y: Int,
        width: Int,
        nowMs: Long,
        alpha: Float = 1f,
    ) {
        if (width <= 2 || alpha <= 0.01f) return
        // Subtle Sculk base track
        guiGraphics.fill(x, y, x + width, y + 1, argb(0.55f * alpha, 0x16666E))

        val cycleMs = 1350.0
        val phase = ((nowMs % cycleMs.toLong()).toDouble() / cycleMs).toFloat()
        val pulseW = (width * 0.28f).roundToInt().coerceIn(22, 76)
        val travel = width + pulseW
        val headX = x - pulseW + (easeInOutSine(phase) * travel).roundToInt()

        val outerLeft = headX.coerceIn(x, x + width)
        val outerRight = (headX + pulseW).coerceIn(x, x + width)
        if (outerRight > outerLeft) {
            guiGraphics.fill(outerLeft, y, outerRight, y + 1, argb(0.82f * alpha, 0x22B8B4))
        }

        val midInset = (pulseW * 0.22f).roundToInt()
        val midLeft = (headX + midInset).coerceIn(x, x + width)
        val midRight = (headX + pulseW - midInset).coerceIn(x, x + width)
        if (midRight > midLeft) {
            guiGraphics.fill(midLeft, y, midRight, y + 1, argb(0.96f * alpha, 0x54E8DA))
        }

        val coreInset = (pulseW * 0.38f).roundToInt()
        val coreLeft = (headX + coreInset).coerceIn(x, x + width)
        val coreRight = (headX + pulseW - coreInset).coerceIn(x, x + width)
        if (coreRight > coreLeft) {
            guiGraphics.fill(coreLeft, y, coreRight, y + 1, argb(alpha, 0xD8FFF8))
        }
    }

    /**
     * Draws a crisp 1px rectangular outline around `[x, y, x+w, y+h)`.
     */
    fun drawOutline(guiGraphics: GuiGraphics, x: Int, y: Int, width: Int, height: Int, color: Int) {
        if (width < 2 || height < 2) return
        guiGraphics.fill(x, y, x + width, y + 1, color)
        guiGraphics.fill(x, y + height - 1, x + width, y + height, color)
        guiGraphics.fill(x, y + 1, x + 1, y + height - 1, color)
        guiGraphics.fill(x + width - 1, y + 1, x + width, y + height - 1, color)
    }

    private fun blitSlice(
        guiGraphics: GuiGraphics,
        texture: Identifier,
        x: Int,
        y: Int,
        u: Float,
        v: Float,
        width: Int,
        height: Int,
        regionW: Int,
        regionH: Int,
        texW: Int,
        texH: Int,
        color: Int,
    ) {
        guiGraphics.blit(
            RenderPipelines.GUI_TEXTURED,
            texture,
            x,
            y,
            u,
            v,
            width,
            height,
            regionW,
            regionH,
            texW,
            texH,
            color,
        )
    }
}
