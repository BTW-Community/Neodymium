package makamys.neodymium.lod;

import net.minecraft.src.WorldChunkManager;

/** Lets a terrain generator use its own biome source instead of its world's (see the generator mixin). */
public interface LodBiomeSource {
    void nd$setBiomeSource(WorldChunkManager biomes);
}
