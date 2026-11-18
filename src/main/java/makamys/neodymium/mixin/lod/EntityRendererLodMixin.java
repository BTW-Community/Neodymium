package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodManager;
import net.minecraft.src.EntityRenderer;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EntityRenderer.class)
public class EntityRendererLodMixin {
    @Shadow private float farPlaneDistance;

    @Inject(method = "setupFog", at = @At("HEAD"))
    private void nd$beforeSetupFog(int fogType, float partialTicks, CallbackInfo ci) {
        LodManager.beginFogSetup();
    }

    // Reading fog state back from GL would make threaded drivers wait.
    @Redirect(method = "setupFog", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glFogi(II)V", remap = false), require = 0)
    private void nd$fogi(int pname, int value) {
        GL11.glFogi(pname, value);
        LodManager.noteFogi(pname, value);
    }

    @Redirect(method = "setupFog", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glFogf(IF)V", remap = false), require = 0)
    private void nd$fogf(int pname, float value) {
        GL11.glFogf(pname, value);
        LodManager.noteFogf(pname, value);
    }

    @Inject(method = "setupFog", at = @At("RETURN"))
    private void nd$afterSetupFog(int fogType, float partialTicks, CallbackInfo ci) {
        LodManager.adjustFog(fogType, farPlaneDistance);
    }
}
