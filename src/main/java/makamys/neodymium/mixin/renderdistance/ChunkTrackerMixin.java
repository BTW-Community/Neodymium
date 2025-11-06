package makamys.neodymium.mixin.renderdistance;


import btw.world.chunk.ChunkTracker;
import net.minecraft.src.WorldServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkTracker.class)
public class ChunkTrackerMixin {
    @Mutable
    @Shadow
    @Final
    private int chunkViewDistance;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void onInit(WorldServer world, int iChunkViewDistance, CallbackInfo ci) {
        this.chunkViewDistance = 64;
    }
}
