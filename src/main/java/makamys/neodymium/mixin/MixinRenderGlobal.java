package makamys.neodymium.mixin;

import net.minecraft.src.AxisAlignedBB;
import net.minecraft.src.EntityLiving;
import net.minecraft.src.EntityLivingBase;
import net.minecraft.src.Frustrum;
import net.minecraft.src.ICamera;
import net.minecraft.src.RenderGlobal;

import org.spongepowered.asm.mixin.Mixin;
import net.minecraft.src.WorldRenderer;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import makamys.neodymium.Compat;
import makamys.neodymium.Neodymium;

import java.util.List;

/** Blocks vanilla chunk rendering while NeoRenderer is active. */
@Mixin(RenderGlobal.class)
public abstract class MixinRenderGlobal {
    @Unique
    private boolean nd$isInsideUpdateRenderers;

    @Shadow
    public WorldRenderer[] sortedWorldRenderers;

    @Shadow
    private WorldRenderer[] worldRenderers;
    @Shadow
    private int renderChunksWide, renderChunksTall, renderChunksDeep;
    @Shadow
    int frustumCheckOffset;
    @Shadow
    private List worldRenderersToUpdate;

    /** Per column of renderers (grid x, z): the bounds of all of them, 6 values each */
    @Unique
    private double[] nd$columnBoxes;
    @Unique
    private WorldRenderer[] nd$boxesFor;
    @Unique
    private boolean nd$boxesDirty = true;

    @Inject(method = "renderAllRenderLists",
            at = @At(value = "HEAD"),
            cancellable = true,
            require = 1)
    private void blockVanillaChunkRendering(int p1, double p2, CallbackInfo ci) {
        if(!Neodymium.shouldRenderVanillaWorld()) {
            ci.cancel();
        }
    }
    
    @Inject(method = "renderSortedRenderers",
            at = @At(value = "HEAD"),
            cancellable = true,
            require = 1)
    public void preRenderSortedRenderers(int startRenderer, int numRenderers, int renderPass, double partialTickTime, CallbackInfoReturnable<Integer> cir) {
        if(Neodymium.isActive()) {
            int updated = Neodymium.renderer.preRenderSortedRenderers(renderPass, partialTickTime, sortedWorldRenderers);
            if(!Compat.keepRenderListLogic()) {
                cir.setReturnValue(updated);
            }
        }
    }

    /*@Inject(method = "sortAndRender", at = @At(value = "INVOKE", target = "Ljava/util/Arrays;sort([Ljava/lang/Object;Ljava/util/Comparator;)V", shift = At.Shift.AFTER))
    public void preRenderSortedRenderers2(EntityLiving par1EntityLiving, int par2, double par3, CallbackInfoReturnable<Integer> cir) {
        for (int var23 = 0; var23 < 27; ++var23)
        {
            ((IWorldRenderer)this.sortedWorldRenderers[var23]).updateRendererSort();
        }
    }*/

    
    // Vanilla visits every renderer each frame (some 10000 at Far), which is mostly waiting for memory. Whole columns
    // outside the frustum only need the renderers vanilla would re-check anyway (every 16th frame); the results are
    // the same: the corner furthest along a plane's normal decides, with vanilla's arithmetic.
    @Inject(method = "clipRenderersByFrustum", at = @At("HEAD"), cancellable = true, require = 0)
    private void nd$clipByColumn(ICamera camera, float partialTicks, CallbackInfo ci) {
        WorldRenderer[] wrs = worldRenderers;
        int wide = renderChunksWide, tall = renderChunksTall, deep = renderChunksDeep;
        if (!(camera instanceof Frustrum) || wrs == null || wrs.length == 0 || wide * tall * deep != wrs.length)
            return;
        int columns = wide * deep;
        int check = Math.floorMod(frustumCheckOffset, columns);
        if (nd$boxesDirty || nd$boxesFor != wrs || !nd$columnBox(wrs, check % wide, check / wide, wide, tall, null)) {
            if (nd$columnBoxes == null || nd$columnBoxes.length != columns * 6)
                nd$columnBoxes = new double[columns * 6];
            for (int c = 0; c < columns; c++)
                nd$columnBox(wrs, c % wide, c / wide, wide, tall, nd$columnBoxes);
            nd$boxesFor = wrs;
            nd$boxesDirty = false;
        }
        FrustrumAccessor f = (FrustrumAccessor) camera;
        float[][] planes = f.nd$getClippingHelper().frustum;
        double cx = f.nd$getX(), cy = f.nd$getY(), cz = f.nd$getZ();
        double[] boxes = nd$columnBoxes;
        int offset = frustumCheckOffset;
        for (int c = 0; c < columns; c++) {
            int b = c * 6;
            int column = nd$classify(planes, boxes[b] - cx, boxes[b + 1] - cy, boxes[b + 2] - cz, boxes[b + 3] - cx,
                    boxes[b + 4] - cy, boxes[b + 5] - cz);
            for (int y = 0, i = c / wide * tall * wide + c % wide; y < tall; y++, i += wide) {
                boolean recheck = (i + offset & 15) == 0;
                if (column < 0 && !recheck)
                    continue; // outside, and stays so if it is
                WorldRenderer wr = wrs[i];
                boolean was = wr.isInFrustum;
                if (was && !recheck || wr.skipAllRenderPasses())
                    continue;
                boolean in = column > 0;
                if (column == 0) {
                    AxisAlignedBB box = wr.rendererBoundingBox;
                    in = nd$classify(planes, box.minX - cx, box.minY - cy, box.minZ - cz, box.maxX - cx, box.maxY - cy, box.maxZ - cz) >= 0;
                }
                if (in != was)
                    wr.updateInFrustum(camera);
            }
        }
        frustumCheckOffset = offset + 1;
        ci.cancel();
    }

    /** -1: outside the frustum, 1: all of it inside, 0: partly (exactly vanilla's "in frustum" for >= 0). */
    @Unique
    private static int nd$classify(float[][] planes, double x0, double y0, double z0, double x1, double y1, double z1) {
        boolean inside = true;
        for (int i = 0; i < 6; i++) {
            float[] p = planes[i];
            boolean px = p[0] > 0, py = p[1] > 0, pz = p[2] > 0;
            if (!((double) p[0] * (px ? x1 : x0) + (double) p[1] * (py ? y1 : y0) + (double) p[2] * (pz ? z1 : z0) + (double) p[3] > 0.0))
                return -1;
            inside &= (double) p[0] * (px ? x0 : x1) + (double) p[1] * (py ? y0 : y1) + (double) p[2] * (pz ? z0 : z1) + (double) p[3] > 0.0;
        }
        return inside ? 1 : 0;
    }

    /** Bounds of the renderers above each other at grid position (x, z): written to `out`, or compared with the stored ones. */
    @Unique
    private boolean nd$columnBox(WorldRenderer[] wrs, int x, int z, int wide, int tall, double[] out) {
        double x0 = Double.POSITIVE_INFINITY, y0 = x0, z0 = x0, x1 = Double.NEGATIVE_INFINITY, y1 = x1, z1 = x1;
        for (int y = 0; y < tall; y++) {
            AxisAlignedBB box = wrs[(z * tall + y) * wide + x].rendererBoundingBox;
            x0 = Math.min(x0, box.minX);
            y0 = Math.min(y0, box.minY);
            z0 = Math.min(z0, box.minZ);
            x1 = Math.max(x1, box.maxX);
            y1 = Math.max(y1, box.maxY);
            z1 = Math.max(z1, box.maxZ);
        }
        int b = (z * wide + x) * 6;
        double[] stored = out != null ? out : nd$columnBoxes;
        if (out == null)
            return stored != null && b + 5 < stored.length && stored[b] == x0 && stored[b + 1] == y0 && stored[b + 2] == z0
                    && stored[b + 3] == x1 && stored[b + 4] == y1 && stored[b + 5] == z1;
        out[b] = x0;
        out[b + 1] = y0;
        out[b + 2] = z0;
        out[b + 3] = x1;
        out[b + 4] = y1;
        out[b + 5] = z1;
        return true;
    }

    @Inject(method = "markRenderersForNewPosition", at = @At("RETURN"), require = 0)
    private void nd$renderersMoved(int x, int y, int z, CallbackInfo ci) {
        nd$boxesDirty = true;
    }

    @Inject(method = "loadRenderers",
            at = @At(value = "HEAD"),
            require = 1)
    public void preLoadRenderers(CallbackInfo ci) {
        Neodymium.destroyRenderer();
    }
    
    @Inject(method = "updateRenderers",
            at = @At(value = "RETURN"),
            require = 1)
    public void speedUpChunkUpdatesForDebug(EntityLivingBase entity, boolean flag, CallbackInfoReturnable<Boolean> cir) {
        if(Neodymium.isActive() && !nd$isInsideUpdateRenderers) {
            nd$isInsideUpdateRenderers = true;
            // At most ~20 ms of the frame: unbounded, frames took so long that the LOD terrain hardly progressed.
            long deadline = System.nanoTime() + 20_000_000L;
            for(int i = 0; i < Neodymium.renderer.rendererSpeedup && !worldRenderersToUpdate.isEmpty()
                    && (i == 0 || System.nanoTime() < deadline); i++) {
                ((RenderGlobal)(Object)this).updateRenderers(entity, flag);
            }
            nd$isInsideUpdateRenderers = false;
        }
    }
}
