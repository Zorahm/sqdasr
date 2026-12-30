package zorahm.sqdasr.mod.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import zorahm.sqdasr.mod.SqdAsrClientMod;
import zorahm.sqdasr.mod.controller.SqdAsrController;
import zorahm.sqdasr.mod.ui.ChatOverlayRenderer;

@Mixin(ChatScreen.class)
public abstract class ChatScreenMixin extends Screen {

    @Shadow
    protected EditBox input;

    protected ChatScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void sqdasr$onInit(CallbackInfo ci) {
        if (this.input != null) {
            this.input.setX(ChatOverlayRenderer.INSTANCE.computeInputX());
            this.input.setWidth(ChatOverlayRenderer.INSTANCE.computeInputWidth(this.width));
            SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
            if (controller != null) {
                controller.onChatScreenAttached((ChatScreen) (Object) this, this.input);
            }
        }
    }

    @ModifyArg(
        method = "render",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphics;fill(IIIII)V",
            ordinal = 0
        ),
        index = 0
    )
    private int sqdasr$shiftChatBarLeftEdge(int originalMinX) {
        return ChatOverlayRenderer.INSTANCE.computeChatBarLeft();
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void sqdasr$onRender(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick, CallbackInfo ci) {
        if (this.input != null) {
            ChatOverlayRenderer.INSTANCE.renderChatOverlay(
                (ChatScreen) (Object) this,
                this.input,
                guiGraphics,
                mouseX,
                mouseY
            );
        }
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void sqdasr$onMouseClicked(MouseButtonEvent event, boolean isDoubleClick, CallbackInfoReturnable<Boolean> cir) {
        if (event.button() == 0 &&
            ChatOverlayRenderer.INSTANCE.isMouseOverMicButton(this.width, this.height, event.x(), event.y())) {
            SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
            if (controller != null) {
                Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
                controller.onChatMicButtonClicked();
                if (this.input != null) {
                    this.setFocused(this.input);
                }
                cir.setReturnValue(true);
            }
            return;
        }
        if (event.button() == 0 &&
            ChatOverlayRenderer.INSTANCE.isMouseOverEditButton(this.height, event.x(), event.y())) {
            SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
            if (controller != null && this.input != null) {
                Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
                controller.openExpandedEditorFromChat(this.input);
                cir.setReturnValue(true);
            }
        }
    }

    @Inject(method = "onEdited", at = @At("HEAD"))
    private void sqdasr$onEdited(String value, CallbackInfo ci) {
        SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
        if (controller != null) {
            controller.onUserManualChatEdit();
        }
    }

    @Inject(method = "keyPressed", at = @At("HEAD"), cancellable = true)
    private void sqdasr$onKeyPressed(KeyEvent event, CallbackInfoReturnable<Boolean> cir) {
        int key = event.key();
        if (event.hasControlDown() && key == GLFW.GLFW_KEY_E) {
            SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
            if (controller != null && this.input != null) {
                controller.openExpandedEditorFromChat(this.input);
                cir.setReturnValue(true);
                return;
            }
        }
        if (key == GLFW.GLFW_KEY_BACKSPACE ||
            key == GLFW.GLFW_KEY_DELETE ||
            key == GLFW.GLFW_KEY_LEFT ||
            key == GLFW.GLFW_KEY_RIGHT ||
            key == GLFW.GLFW_KEY_HOME ||
            key == GLFW.GLFW_KEY_END) {
            SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
            if (controller != null) {
                controller.onUserManualChatEdit();
            }
        }
    }

    @Inject(method = "removed", at = @At("HEAD"))
    private void sqdasr$onRemoved(CallbackInfo ci) {
        SqdAsrController controller = SqdAsrClientMod.INSTANCE.controllerOrNull();
        if (controller != null) {
            controller.onChatScreenClosed((ChatScreen) (Object) this);
        }
    }
}
