package makamys.neodymium.mixin.renderdistance;

import makamys.neodymium.Neodymium;
import net.minecraft.src.Minecraft;
import net.minecraft.src.WorldRenderer;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

@Mixin(WorldRenderer.class)
public class WorldRendererMixin {
    @Shadow
    public int posX;
    @Shadow
    public int posZ;
    @Unique
    private boolean nd$farAway = false;
    @Unique
    private Minecraft nd$mc = Minecraft.getMinecraft();
    @Unique
    private int nd$oldVar11 = -1;

    @Inject(method = "updateRenderer", at = @At("HEAD"))
    private void onUpdateRendererStart(CallbackInfo ci) {
        nd$farAway = Math.abs(this.nd$mc.renderViewEntity.posX - posX) > 128D || Math.abs(this.nd$mc.renderViewEntity.posZ - posZ) > 128D;
    }

    @ModifyVariable(method = "updateRenderer", at = @At(value = "FIELD", target = "Lnet/minecraft/src/Block;blocksList:[Lnet/minecraft/src/Block;", ordinal = 0), name = "var11")
    private int onUpdateRenderer(int value) {
        nd$oldVar11 = value;
        return nd$farAway ? -1 : value;
    }

    @ModifyVariable(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Block;getRenderBlockPass()I"), name = "var11")
    private int onUpdateRenderer2(int value) {
        return nd$oldVar11;
    }

    /*@Redirect(method = "setPosition", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glNewList(II)V"))
    private void onSetPositionGlNewList(int list, int mode) {
        if(!Neodymium.isActive() || Neodymium.shouldRenderVanillaWorld()) {
            GL11.glNewList(list, mode);
        }
    }

    @Redirect(method = "setPosition", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glEndList()V"))
    private void onSetPositionGlEndList(int list, int mode) {
        if(!Neodymium.isActive() || Neodymium.shouldRenderVanillaWorld()) {
            GL11.glEndList();
        }
    }*/

}
