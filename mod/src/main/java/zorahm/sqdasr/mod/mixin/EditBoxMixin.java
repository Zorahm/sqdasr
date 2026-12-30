package zorahm.sqdasr.mod.mixin;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import zorahm.sqdasr.mod.ui.ChatOverlayRenderer;

@Mixin(EditBox.class)
public abstract class EditBoxMixin {

    @Shadow
    private int displayPos;

    @Shadow
    private int cursorPos;

    @Redirect(
        method = "renderWidget",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;IIIZ)V",
            ordinal = 0
        )
    )
    private void sqdasr$drawBeforeCursorAnimated(
        GuiGraphics guiGraphics,
        Font font,
        FormattedCharSequence text,
        int x,
        int y,
        int color,
        boolean dropShadow
    ) {
        ChatOverlayRenderer.INSTANCE.drawAnimatedEditBoxSegment(
            (EditBox) (Object) this,
            guiGraphics,
            font,
            text,
            this.displayPos,
            x,
            y,
            color,
            dropShadow
        );
    }

    @Redirect(
        method = "renderWidget",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;drawString(Lnet/minecraft/client/gui/Font;Lnet/minecraft/util/FormattedCharSequence;IIIZ)V",
            ordinal = 1
        )
    )
    private void sqdasr$drawAfterCursorAnimated(
        GuiGraphics guiGraphics,
        Font font,
        FormattedCharSequence text,
        int x,
        int y,
        int color,
        boolean dropShadow
    ) {
        ChatOverlayRenderer.INSTANCE.drawAnimatedEditBoxSegment(
            (EditBox) (Object) this,
            guiGraphics,
            font,
            text,
            this.cursorPos,
            x,
            y,
            color,
            dropShadow
        );
    }
}
