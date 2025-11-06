package makamys.neodymium.mixin.renderdistance;

import net.minecraft.src.EntityRenderer;
import net.minecraft.src.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(EntityRenderer.class)
public class EntityRendererMixin {
    @Shadow
    private Minecraft mc;

    @ModifyConstant(method = "setupCameraTransform", constant = @Constant(intValue = 256))
    private int modifyRenderDistance(int original) {
        return original * 4;
    }

    @ModifyVariable(method = "updateRenderer", at = @At(value = "STORE", ordinal = 1),
            slice = @Slice(from = @At(value = "INVOKE", target = "Lnet/minecraft/src/World;getLightBrightness(III)F")), name = "var2")
    private float modifyUpdateRendererRenderDistance(float original) {
        return (float)(5 - this.mc.gameSettings.renderDistance) / 5.0f;
    }
}
