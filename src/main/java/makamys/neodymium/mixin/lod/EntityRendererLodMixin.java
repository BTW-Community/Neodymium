package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodManager;
import net.minecraft.src.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Pushes the distance fog out so LOD terrain is visible. */
@Mixin(EntityRenderer.class)
public class EntityRendererLodMixin {
    @Shadow private float farPlaneDistance;

    @Inject(method = "setupFog", at = @At("RETURN"))
    private void nd$afterSetupFog(int fogType, float partialTicks, CallbackInfo ci) {
        LodManager.adjustFog(fogType, farPlaneDistance);
    }
}
