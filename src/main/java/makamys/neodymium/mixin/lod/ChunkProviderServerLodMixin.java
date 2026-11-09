package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodPopulation;
import net.minecraft.src.Chunk;
import net.minecraft.src.ChunkProviderServer;
import net.minecraft.src.IChunkProvider;
import net.minecraft.src.WorldServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Records which chunks the server has populated, for {@link LodPopulation}. */
@Mixin(ChunkProviderServer.class)
public class ChunkProviderServerLodMixin {
    @Shadow
    private WorldServer worldObj;

    @Inject(method = "loadChunk", at = @At("RETURN"))
    private void nd$onLoadChunk(int x, int z, CallbackInfoReturnable<Chunk> cir) {
        Chunk c = cir.getReturnValue();
        if (c != null && c.isTerrainPopulated && worldObj != null && worldObj.provider != null)
            LodPopulation.onPopulated(worldObj.provider.dimensionId, x, z, false);
    }

    @Inject(method = "populate", at = @At("RETURN"))
    private void nd$onPopulate(IChunkProvider provider, int x, int z, CallbackInfo ci) {
        if (worldObj != null && worldObj.provider != null)
            LodPopulation.onPopulated(worldObj.provider.dimensionId, x, z, true);
    }
}
