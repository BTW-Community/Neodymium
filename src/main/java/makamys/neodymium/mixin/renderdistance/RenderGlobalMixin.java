package makamys.neodymium.mixin.renderdistance;

import net.minecraft.src.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

@Mixin(RenderGlobal.class)
public class RenderGlobalMixin {
    @Shadow
    private IntBuffer occlusionResult;

    @Shadow
    private WorldRenderer[] worldRenderers;

    @Shadow
    private int frustumCheckOffset;

    @Shadow
    private List worldRenderersToUpdate;

    @Shadow
    private WorldClient theWorld;

    @ModifyConstant(method = "loadRenderers", constant = @Constant(intValue = 3))
    private int modifyRenderDistance(int original) {
        return GameSettings.RENDER_DISTANCES.length - 1;
    }

    @ModifyConstant(method = "loadRenderers", constant = @Constant(intValue = 400))
    private int modifyRenderDistance2(int original) {
        return original * 16;
    }

    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 34))
    private int modifyRenderDistance3(int original) {
        return original * 4;
    }

    @ModifyConstant(method = "<init>", constant = @Constant(intValue = 256))
    private int modifyRenderDistance4(int original) {
        return original * 4;
    }

    /**
     * @author
     * @reason
     */
    @Overwrite
    public boolean updateRenderers(EntityLivingBase par1EntityLivingBase, boolean par2) {
        int var3 = 2;
        RenderSorter var4 = new RenderSorter(par1EntityLivingBase);
        WorldRenderer[] var5 = new WorldRenderer[var3];
        ArrayList<WorldRenderer> var6 = null;
        int var7 = this.worldRenderersToUpdate.size();
        int var8 = 0;

        this.theWorld.theProfiler.startSection("nearChunksSearch");

        // Single-pass iteration with early termination
        int maxProcessed = Math.min(var7, par2 ? 2000 : 500); // Limit per-frame processing

        for (int var9 = 0; var9 < maxProcessed; ++var9) {
            WorldRenderer var10 = (WorldRenderer) this.worldRenderersToUpdate.get(var9);
            if (var10 == null) continue;

            if (!par2) {
                float distSq = var10.distanceToEntitySquared(par1EntityLivingBase);
                if (distSq > 4*256.0f) {
                    // Binary search insertion for top-2 tracking
                    if (var5[var3 - 1] == null || var4.doCompare(var5[var3 - 1], var10) > 0) {
                        int insertPos = 0;
                        while (insertPos < var3 && var5[insertPos] != null && var4.doCompare(var5[insertPos], var10) > 0) {
                            insertPos++;
                        }
                        if (insertPos < var3) {
                            System.arraycopy(var5, insertPos, var5, insertPos + 1, var3 - insertPos - 1);
                            var5[insertPos] = var10;
                        }
                    }
                    continue;
                }
            } else if (!var10.isInFrustum) {
                continue;
            }

            if (var6 == null) {
                var6 = new ArrayList<WorldRenderer>(Math.min(100, maxProcessed));
            }
            ++var8;
            var6.add(var10);
            this.worldRenderersToUpdate.set(var9, null);
        }

        this.theWorld.theProfiler.endSection();
        this.theWorld.theProfiler.startSection("sort");

        if (var6 != null && var6.size() > 1) {
            var6.sort(var4);
        }

        int var9 = 0;
        if (var6 != null) {
            for (int i = var6.size() - 1; i >= 0; --i) {
                WorldRenderer var10 = var6.get(i);
                var10.updateRenderer();
                var10.needsUpdate = false;
            }
            var9 = var6.size();
        }

        this.theWorld.theProfiler.endSection();
        this.theWorld.theProfiler.startSection("rebuild");

        for (int var16 = var3 - 1; var16 >= 0; --var16) {
            WorldRenderer var17 = var5[var16];
            if (var17 != null && (var17.isInFrustum || var16 == var3 - 1)) {
                var17.updateRenderer();
                var17.needsUpdate = false;
                ++var9;
            }
        }

        this.theWorld.theProfiler.endSection();
        this.theWorld.theProfiler.startSection("cleanup");

        // Compact array in-place
        int writePos = 0;
        for (int readPos = 0; readPos < maxProcessed; ++readPos) {
            WorldRenderer var13 = (WorldRenderer) this.worldRenderersToUpdate.get(readPos);
            if (var13 != null) {
                boolean isInTopTwo = var13 == var5[0] || var13 == var5[1];
                if (!isInTopTwo) {
                    if (writePos != readPos) {
                        this.worldRenderersToUpdate.set(writePos, var13);
                    }
                    ++writePos;
                }
            }
        }

        // Bulk remove processed entries
        if (maxProcessed > writePos) {
            this.worldRenderersToUpdate.subList(writePos, maxProcessed).clear();
        }

        this.theWorld.theProfiler.endSection();
        return var7 == var8 + var9;
    }

    /*@ModifyConstant(method = "updateRenderers", constant = @Constant(floatValue = 256.0F))
    private float modifyRenderDistance5(float original) {
        return original * 4;
    }*/

    @Inject(method = "<init>", at = @At("RETURN"))
    private void onConstructed(CallbackInfo ci) {
        occlusionResult = GLAllocation.createDirectIntBuffer(64 * 4);
    }


    /**
     * @author
     * @reason
     */
    @Overwrite
    public void clipRenderersByFrustum(ICamera par1ICamera, float par2) {
        for (int var3 = this.frustumCheckOffset % 16; var3 < this.worldRenderers.length; var3 += 16) {
            if (this.worldRenderers[var3].skipAllRenderPasses() || (this.worldRenderers[var3].isInFrustum)) continue;
            this.worldRenderers[var3].updateInFrustum(par1ICamera);
        }
        ++this.frustumCheckOffset;
    }

}
