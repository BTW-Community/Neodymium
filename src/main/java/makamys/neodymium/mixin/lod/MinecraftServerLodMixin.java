package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodGenerator;
import makamys.neodymium.util.AutoTest;
import makamys.neodymium.util.IntegratedViewDistance;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public class MinecraftServerLodMixin {
    private long nd$tickStart;

    @Inject(method = "tick", at = @At("HEAD"))
    private void nd$onTickStart(CallbackInfo ci) {
        nd$tickStart = System.nanoTime();
    }

    @Inject(method = "tick", at = @At("RETURN"))
    private void nd$onTick(CallbackInfo ci) {
        IntegratedViewDistance.onServerTick((MinecraftServer) (Object) this, nd$tickStart);
        LodGenerator.onServerTick((MinecraftServer) (Object) this, nd$tickStart);
        if (AutoTest.ENABLED)
            AutoTest.onServerTick((MinecraftServer) (Object) this);
    }
}
