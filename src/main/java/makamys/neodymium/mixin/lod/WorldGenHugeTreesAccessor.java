package makamys.neodymium.mixin.lod;

import net.minecraft.src.WorldGenHugeTrees;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Tree parameters for the LOD decorator's stand-in trees. */
@Mixin(WorldGenHugeTrees.class)
public interface WorldGenHugeTreesAccessor {
    @Accessor
    int getBaseHeight();

    @Accessor
    int getLeavesMetadata();
}
