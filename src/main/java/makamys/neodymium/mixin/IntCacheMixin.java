package makamys.neodymium.mixin;

import makamys.neodymium.lod.LodIntCache;
import net.minecraft.src.IntCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Per-thread int array pools for the biome generator layers (see {@link LodIntCache}). */
@Mixin(IntCache.class)
public class IntCacheMixin {
    /**
     * @author Neodymium
     * @reason Thread safety: LOD terrain is generated on its own threads.
     */
    @Overwrite
    public static int[] getIntCache(int size) {
        return LodIntCache.get(size);
    }

    /**
     * @author Neodymium
     * @reason Thread safety: LOD terrain is generated on its own threads.
     */
    @Overwrite
    public static void resetIntCache() {
        LodIntCache.reset();
    }
}
