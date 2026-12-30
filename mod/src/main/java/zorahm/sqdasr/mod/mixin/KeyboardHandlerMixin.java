package zorahm.sqdasr.mod.mixin;

import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import zorahm.sqdasr.mod.SqdAsrClientMod;
import zorahm.sqdasr.mod.controller.SqdAsrController;

@Mixin(KeyboardHandler.class)
public abstract class KeyboardHandlerMixin {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
    private void sqdasr$onKeyPress(long window, int action, KeyEvent event, CallbackInfo ci) {
        if (action == GLFW.GLFW_PRESS &&
            event.key() == GLFW.GLFW_KEY_ESCAPE &&
            this.minecraft.screen == null) {
            SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
            if (controller != null && controller.handleIngameEscape()) {
                ci.cancel();
            }
        }
    }
}
