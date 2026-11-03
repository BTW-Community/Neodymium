package makamys.neodymium.mixin.lod;

import makamys.neodymium.lod.LodManager;
import net.minecraft.src.BlockBreakable;
import net.minecraft.src.BlockFluid;
import net.minecraft.src.IBlockAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * While LOD terrain is shown, don't render the sides of water, ice and glass towards chunks the client has
 * no block data for (missing, or created but not filled yet). Vanilla draws them as a light wall at the
 * edge of the loaded area, right in front of the LOD terrain.
 */
@Mixin({BlockFluid.class, BlockBreakable.class})
public class TranslucentEdgeLodMixin {

    @Inject(method = "shouldSideBeRendered", at = @At("HEAD"), cancellable = true)
    private void nd$hideSidesTowardsMissingChunks(IBlockAccess access, int x, int y, int z, int side, CallbackInfoReturnable<Boolean> cir) {
        if (side >= 2 && LodManager.isActive() && LodManager.isChunkWithoutData(access, x, z))
            cir.setReturnValue(false);
    }
}
