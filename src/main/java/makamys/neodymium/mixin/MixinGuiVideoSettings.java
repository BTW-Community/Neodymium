package makamys.neodymium.mixin;

import makamys.neodymium.gui.GuiNeodymiumSettings;
import makamys.neodymium.gui.SettingsButton;
import net.minecraft.src.GuiButton;
import net.minecraft.src.GuiScreen;
import net.minecraft.src.GuiVideoSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Adds the "Neodymium..." button to Video Settings. */
@Mixin(GuiVideoSettings.class)
public abstract class MixinGuiVideoSettings extends GuiScreen {
    @Inject(method = "initGui", at = @At("TAIL"))
    private void nd$addSettingsButton(CallbackInfo ci) {
        SettingsButton.add(buttonList, width, height);
    }

    @Inject(method = "actionPerformed", at = @At("HEAD"), cancellable = true)
    private void nd$openSettings(GuiButton button, CallbackInfo ci) {
        if (button.id == SettingsButton.ID && button.enabled) {
            mc.gameSettings.saveOptions();
            mc.displayGuiScreen(new GuiNeodymiumSettings(this));
            ci.cancel();
        }
    }
}
