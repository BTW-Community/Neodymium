package makamys.neodymium.mixin.renderdistance;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;

import api.world.ChunkTracker;
import api.world.ChunkTrackerEntry;
import makamys.neodymium.util.ViewDistanceTracker;
import net.minecraft.src.ChunkProviderServer;
import net.minecraft.src.EntityPlayerMP;
import net.minecraft.src.MathHelper;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkTracker.class)
public abstract class ChunkTrackerMixin implements ViewDistanceTracker {
    @Mutable
    @Shadow
    @Final
    private int chunkViewDistance;

    @Shadow
    @Final
    private LinkedList<EntityPlayerMP> playersTracked;

    @Unique
    private final Set<Long> nd$pending = new LinkedHashSet<>();

    @Shadow
    private ChunkTrackerEntry getTrackerEntry(int x, int z) {
        throw new AssertionError();
    }

    @Shadow
    private ChunkTrackerEntry getOrCreateTrackerEntry(int x, int z) {
        throw new AssertionError();
    }

    // A deferred chunk may never have been loaded, and the unload queue expects loaded chunks only.
    @Redirect(method = "removeChunkFromTracker", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/ChunkProviderServer;unloadChunksIfNotNearSpawn(II)V"))
    private void nd$unloadIfLoaded(ChunkProviderServer provider, int x, int z) {
        if (provider.chunkExists(x, z))
            provider.unloadChunksIfNotNearSpawn(x, z);
    }

    // Sending a deferred chunk's block updates would load it in the middle of update(); the client gets it whole later.
    @Inject(method = "flagBlockForClientUpdate", at = @At("HEAD"), cancellable = true, remap = false)
    private void nd$skipUnloaded(int x, int y, int z, CallbackInfo ci) {
        if (!((ChunkTracker) (Object) this).worldServer.theChunkProviderServer.chunkExists(x >> 4, z >> 4))
            ci.cancel();
    }

    // Each player watches the square of this radius around its managed chunk: add or remove the difference.
    @Override
    public void nd$setViewDistance(int r) {
        int old = chunkViewDistance;
        for (EntityPlayerMP p : playersTracked) {
            int cx = MathHelper.floor_double(p.managedPosX / 16.0), cz = MathHelper.floor_double(p.managedPosZ / 16.0);
            if (r > old) {
                for (int[] o : nd$ringsBetween(old, r))
                    getOrCreateTrackerEntry(cx + o[0], cz + o[1]).addPlayerWatching(p);
            } else {
                for (int x = cx - old; x <= cx + old; x++)
                    for (int z = cz - old; z <= cz + old; z++) {
                        ChunkTrackerEntry entry = Math.abs(x - cx) > r || Math.abs(z - cz) > r ? getTrackerEntry(x, z) : null;
                        if (entry != null)
                            entry.removePlayerWatching(p);
                    }
            }
        }
        chunkViewDistance = r;
    }

    /** Offsets with Chebyshev distance in (from, to], nearest first (they are loaded and sent in this order). */
    @Unique
    private static List<int[]> nd$ringsBetween(int from, int to) {
        List<int[]> o = new ArrayList<>();
        for (int dx = -to; dx <= to; dx++)
            for (int dz = -to; dz <= to; dz++)
                if (Math.max(Math.abs(dx), Math.abs(dz)) > from)
                    o.add(new int[]{dx, dz});
        o.sort(Comparator.comparingInt(a -> a[0] * a[0] + a[1] * a[1]));
        return o;
    }

    @Override
    public int nd$getViewDistance() {
        return chunkViewDistance;
    }

    @Override
    public List<EntityPlayerMP> nd$getPlayers() {
        return playersTracked;
    }

    @Override
    public Set<Long> nd$getPending() {
        return nd$pending;
    }
}
