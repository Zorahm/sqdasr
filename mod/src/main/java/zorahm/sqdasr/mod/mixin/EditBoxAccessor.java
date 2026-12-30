package zorahm.sqdasr.mod.mixin;

import net.minecraft.client.gui.components.EditBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EditBox.class)
public interface EditBoxAccessor {
    @Accessor("displayPos")
    int sqdasr_getDisplayPos();

    @Accessor("cursorPos")
    int sqdasr_getCursorPos();

    @Accessor("highlightPos")
    int sqdasr_getHighlightPos();

    @Accessor("textX")
    int sqdasr_getTextX();

    @Accessor("textY")
    int sqdasr_getTextY();
}
