package makamys.neodymium.mixin.lod;

import net.minecraft.src.WorldGenHugeTrees;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(WorldGenHugeTrees.class)
public interface WorldGenHugeTreesAccessor {
    @Accessor
    int getBaseHeight();

    @Accessor
    int getLeavesMetadata();
}
