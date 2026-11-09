package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodBiomeSource;
import net.minecraft.src.ChunkProviderGenerate;
import net.minecraft.src.World;
import net.minecraft.src.WorldChunkManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The LOD generator threads give their terrain generators their own biome source: the world's isn't
 * thread-safe. Generators without one (the game's own) use the world's, as before.
 */
@Mixin(ChunkProviderGenerate.class)
public class ChunkProviderGenerateLodMixin implements LodBiomeSource {
    @Unique
    private WorldChunkManager nd$biomeSource;

    @Override
    public void nd$setBiomeSource(WorldChunkManager biomes) {
        nd$biomeSource = biomes;
    }

    @Redirect(method = "generateTerrain", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/src/World;getWorldChunkManager()Lnet/minecraft/src/WorldChunkManager;"))
    private WorldChunkManager nd$biomesForTerrain(World world) {
        return nd$biomeSource != null ? nd$biomeSource : world.getWorldChunkManager();
    }
}
