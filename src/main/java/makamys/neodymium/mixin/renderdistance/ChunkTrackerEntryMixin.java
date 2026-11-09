package makamys.neodymium.mixin.renderdistance;

import api.world.ChunkTracker;
import makamys.neodymium.util.IntegratedViewDistance;
import net.minecraft.src.Chunk;
import net.minecraft.src.ChunkProviderServer;
import net.minecraft.src.EmptyChunk;
import net.minecraft.src.WorldServer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(targets = "api.world.ChunkTrackerEntry")
public abstract class ChunkTrackerEntryMixin {
    @Shadow
    @Final
    private ChunkTracker chunkTracker;

    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/ChunkProviderServer;loadChunk(II)Lnet/minecraft/src/Chunk;"))
    private Chunk nd$deferExtensionLoad(ChunkProviderServer provider, int x, int z) {
        return IntegratedViewDistance.deferLoad(chunkTracker, provider, x, z) ? null : provider.loadChunk(x, z);
    }

    // A deferred chunk may never have been loaded (nor sent): don't load it just to tell the client to drop it.
    @Redirect(method = "removePlayerWatching", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/WorldServer;getChunkFromChunkCoords(II)Lnet/minecraft/src/Chunk;"))
    private Chunk nd$noLoadForUnload(WorldServer world, int x, int z) {
        return world.theChunkProviderServer.chunkExists(x, z) ? world.getChunkFromChunkCoords(x, z) : new EmptyChunk(world, x, z);
    }
}
