package makamys.neodymium.mixin.lod;

import net.minecraft.src.WorldGenTrees;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Tree parameters for the LOD decorator's stand-in trees. */
@Mixin(WorldGenTrees.class)
public interface WorldGenTreesAccessor {
    @Accessor
    int getMinTreeHeight();

    @Accessor
    int getMetaLeaves();
}
