package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodManager;
import net.minecraft.src.Chunk;
import net.minecraft.src.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tells the LOD system when the client receives chunk data. */
@Mixin(Chunk.class)
public class ChunkLodMixin {
    @Shadow public World worldObj;
    @Shadow @Final public int xPosition;
    @Shadow @Final public int zPosition;

    @Inject(method = "fillChunk", at = @At("RETURN"))
    private void nd$onFillChunk(byte[] data, int primaryMask, int addMask, boolean fullChunk, CallbackInfo ci) {
        if (worldObj != null && worldObj.isRemote)
            LodManager.markClientChunkDirty(xPosition, zPosition);
    }
}
