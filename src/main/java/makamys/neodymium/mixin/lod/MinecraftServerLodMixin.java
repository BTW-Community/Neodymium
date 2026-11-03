package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodGenerator;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Runs the LOD terrain generator at the end of each (integrated) server tick. */
@Mixin(MinecraftServer.class)
public class MinecraftServerLodMixin {
    private long nd$tickStart;

    @Inject(method = "tick", at = @At("HEAD"))
    private void nd$onTickStart(CallbackInfo ci) {
        nd$tickStart = System.nanoTime();
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void nd$onTick(CallbackInfo ci) {
        LodGenerator.onServerTick((MinecraftServer) (Object) this, nd$tickStart);
    }
}
