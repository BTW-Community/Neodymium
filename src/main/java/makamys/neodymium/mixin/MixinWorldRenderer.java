package makamys.neodymium.mixin;
import java.util.HashSet;
import org.spongepowered.asm.mixin.injection.Group;

import net.minecraft.src.*;

import com.google.common.collect.Lists;
import makamys.neodymium.Compat;
import makamys.neodymium.Neodymium;
import makamys.neodymium.ducks.NeodymiumTessellator;
import makamys.neodymium.ducks.NeodymiumWorldRenderer;
import makamys.neodymium.renderer.ChunkMesh;
import makamys.neodymium.renderer.NeoRenderer;

import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.At.Shift;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;
import java.util.List;

/** Inserts hooks in WorldRenderer to listen for changes, and to grab the tessellator data right before rendering. */
@Mixin(WorldRenderer.class)
abstract class MixinWorldRenderer implements NeodymiumWorldRenderer {
    @Unique
    private boolean nd$renderPassSuppressed;

    @Shadow private static Tessellator tessellator;

    @Override
    public void nd$suppressRenderPasses(boolean suppressed) {
        this.nd$renderPassSuppressed = suppressed;
    }

    @Override
    public List<ChunkMesh> nd$getChunkMeshes() {
        return nd$chunkMeshes;
    }

    @Override
    public ChunkMesh nd$beginRenderPass(int pass) {
        if(Neodymium.isActive() && !nd$renderPassSuppressed) {
            ChunkMesh cm = new ChunkMesh((WorldRenderer)(Object)this, pass);
            ((NeodymiumTessellator)Compat.tessellator()).nd$setCaptureTarget(cm);
            return cm;
        }
        return null;
    }

    @Override
    public void nd$endRenderPass(ChunkMesh chunkMesh) {
        if(Neodymium.isActive() && !nd$renderPassSuppressed) {
            if (chunkMesh != null) {
                chunkMesh.finishConstruction();
            }
            ((NeodymiumTessellator)Compat.tessellator()).nd$setCaptureTarget(null);
        }
    }

    @Override
    public boolean nd$isDrawn() {
        return !(skipRenderPass[0] && skipRenderPass[1]);
    }

    /*@Inject(method = {"updateRendererSort"}, at = @At(value = "RETURN"))
    private void postUpdateRendererSort(CallbackInfo ci) {
        postUpdateRenderer(true);
    }*/

    @Unique
    private void nd$postUpdateRenderer(boolean sort) {
        nd$notifyIfDrawnStatusChanged();

        if(Neodymium.isActive()) {
            if(nd$chunkMeshes != null) {
                Neodymium.renderer.onWorldRendererPost((WorldRenderer) (Object) this, sort);
                Collections.fill(nd$chunkMeshes, null);
            }
        }
    }

    @Unique
    private void nd$saveDrawnStatus() {
        nd$savedDrawnStatus = nd$isDrawn();
    }

    @Unique
    private void nd$notifyIfDrawnStatusChanged() {
        boolean drawn = nd$isDrawn();
        if(Neodymium.isActive() && drawn != nd$savedDrawnStatus) {
            Neodymium.renderer.onWorldRendererChanged((WorldRenderer) (Object) this, drawn ? NeoRenderer.WorldRendererChange.VISIBLE : NeoRenderer.WorldRendererChange.INVISIBLE);
        }
    }

    // ---mixins---

    @Shadow
    public boolean isInFrustum;
    @Shadow private int bytesDrawn;
    @Shadow
    public boolean[] skipRenderPass;
    @Shadow private int glRenderList;
    
    /*@Inject(method = {"updateRendererSort"},
            at = @At(value = "RETURN"),
            require = 1)
    private void postUpdateRendererSort(CallbackInfo ci) {
        postUpdateRenderer(true);
    }*/

    @Shadow public int posX;
    @Shadow public int posY;
    
    /*@Inject(method = "postRenderBlocks",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/Tessellator;draw()I"),
            require = 1)
    private void prePostRenderBlocks(int pass, EntityLivingBase entity, CallbackInfo ci) {*/
        /*if(Neodymium.isActive()) {
            if(nd$chunkMeshes != null) {
                if(nd$chunkMeshes.get(pass) == null) {
                    nd$chunkMeshes.set(pass, ChunkMesh.fromTessellator(pass, WorldRenderer.class.cast(this)));
                }
                nd$chunkMeshes.get(pass).addTessellatorData(Tessellator.instance);
            }
        }*/
    /*}*/
    @Shadow public int posZ;

    /*@Inject(method = {"updateRendererSort"},
            at = @At(value = "HEAD"),
            require = 1)
    private void setupGLTranslation(CallbackInfo ci) {
        nd$reset(true);
    }*/

    @Shadow protected abstract void setupGLTranslation();

    @Group(min = 1, max = 1, name = "prePreRenderBlocks")
    @Inject(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glNewList(II)V", ordinal = 0, remap = false), locals = LocalCapture.CAPTURE_FAILSOFT, require = 0)
    private void prePreRenderBlocks1(CallbackInfo ci, int var1, int var2, int var3, int var4, int var5, int var6, HashSet var21, int var8, ChunkCache var9, RenderBlocks var10, int pass) {
        if(Neodymium.isActive()) {
            ((ITessellator) Tessellator.instance).enableMeshCapturing(true);
            ChunkMesh cm = new ChunkMesh((WorldRenderer)(Object)this, pass);
            nd$chunkMeshes.set(pass, cm);
            ChunkMesh.setCaptureTarget(cm);
        }
    }
    
    // Inject after last instruction inside if(needsUpdate) block
    @Inject(method = {"updateRenderer"},
            at = @At(value = "FIELD", target = "Lnet/minecraft/src/WorldRenderer;isInitialized:Z", ordinal = 0, shift = Shift.AFTER),
            require = 1)
    private void postUpdateRenderer(CallbackInfo ci) {
        nd$postUpdateRenderer(false);
    }
    // ---additions---

    @Unique
    private boolean nd$savedDrawnStatus;
    @Unique
    private List<ChunkMesh> nd$chunkMeshes;

    @Group(min = 1, max = 1, name = "postPostRenderBlocks")
    @Inject(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Tessellator;setTranslation(DDD)V", shift = At.Shift.AFTER, ordinal = 1), locals = LocalCapture.CAPTURE_FAILSOFT)
    private void postPostRenderBlocks1(CallbackInfo ci, int var1, int var2, int var3, int var4, int var5, int var6, HashSet var21, int var8, ChunkCache var9, RenderBlocks var10, int pass) {
        if(Neodymium.isActive()) {
            nd$chunkMeshes.get(pass).finishConstruction();
            ((ITessellator)Tessellator.instance).enableMeshCapturing(false);
            ChunkMesh.setCaptureTarget(null);
        }
    }

    // Inject before first instruction inside if(needsUpdate) block
    @Inject(method = {"updateRenderer"},
            at = @At(value = "FIELD", target = "Lnet/minecraft/src/WorldRenderer;needsUpdate:Z", ordinal = 0),
            require = 1)
    private void preUpdateRenderer(CallbackInfo ci) {
        nd$reset(false);
    }
    
    /*@Inject(method = "postRenderBlocks", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/Tessellator;draw()I"))
    private void prePostRenderBlocks(int pass, EntityLivingBase entity, CallbackInfo ci) {
        /*if(Neodymium.isActive()) {
            if(nd$chunkMeshes != null) {
                if(nd$chunkMeshes.get(pass) == null) {
                    nd$chunkMeshes.set(pass, ChunkMesh.fromTessellator(pass, WorldRenderer.class.cast(this)));
                }
                nd$chunkMeshes.get(pass).addTessellatorData(Tessellator.instance);
            }
        }*/ /*
    }*/

    /*@Inject(method = "postRenderBlocks",
            at = @At("RETURN"),
            require = 1)
    private void postPostRenderBlocks(int pass, EntityLivingBase entity, CallbackInfo ci) {
        }
    }*/

    @Group(min = 1, max = 1, name = "postPostRenderBlocks")
    @Inject(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Tessellator;setTranslation(DDD)V", shift = At.Shift.AFTER, ordinal = 1), locals = LocalCapture.CAPTURE_FAILSOFT)
    private void postPostRenderBlocks(CallbackInfo ci, int var1, int var2, int var3, int var4, int var5, int var6, HashSet var21, byte var8, ChunkCache var9, RenderBlocks var10, int pass) {
    	nd$endRenderPass(nd$chunkMeshes.get(pass));
    }
    
    /*@Inject(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Tessellator;setTranslation(DDD)V", shift = At.Shift.BY, ordinal = 1, by = 3), locals = LocalCapture.CAPTURE_FAILHARD)
    private void postPostRenderBlocks22(CallbackInfo ci, int var1, int var2, int var3, int var4, int var5, int var6, HashSet var21, byte var8, ChunkCache var9, RenderBlocks var10, int pass) {
        if(Neodymium.isActive()) {
            nd$chunkMeshes.get(pass).finishConstruction();
            ((ITessellator)Tessellator.instance).enableMeshCapturing(false);
            ChunkMesh.setCaptureTarget(null);
        }
    }*/

    @Inject(method = "setDontDraw",
            at = @At(value = "HEAD"),
            require = 1)
    private void preSetDontDraw(CallbackInfo ci) {
        if(Neodymium.isActive()) {
            Neodymium.renderer.onWorldRendererChanged((WorldRenderer) (Object) this, NeoRenderer.WorldRendererChange.DELETED);
        }
    }


    @Redirect(method = "updateRenderer",
              at = @At(value = "INVOKE",
                       target = "Lorg/lwjgl/opengl/GL11;glNewList(II)V"),
              require = 1)
    private void noNewList(int list, int mode) {
        if (!Neodymium.isActive() || Compat.keepRenderListLogic()) {
            GL11.glNewList(list, mode);
        }
    }

    @Redirect(method = "updateRenderer",
              at = @At(value = "INVOKE",
                       target = "Lorg/lwjgl/opengl/GL11;glEndList()V"),
              require = 1)
    private void noEndList() {
        if (!Neodymium.isActive() || Compat.keepRenderListLogic())
            GL11.glEndList();
    }


    /* Roughly 1.7 code, not used here */

    @Unique
    private void preRenderBlocks(int pass)
    {
        if(Neodymium.isActive()) {
            ((ITessellator) Tessellator.instance).enableMeshCapturing(true);
            ChunkMesh cm = new ChunkMesh((WorldRenderer)(Object)this, pass);
            nd$chunkMeshes.set(pass, cm);
            ChunkMesh.setCaptureTarget(cm);
        }
        /*GL11.glNewList(this.glRenderList + pass, GL11.GL_COMPILE);
        GL11.glPushMatrix();
        this.setupGLTranslation();
        float var2 = 1.000001F;
        GL11.glTranslatef(-8.0F, -8.0F, -8.0F);
        GL11.glScalef(var2, var2, var2);
        GL11.glTranslatef(8.0F, 8.0F, 8.0F);
        tessellator.startDrawingQuads();
        tessellator.setTranslation((double)(-this.posX), (double)(-this.posY), (double)(-this.posZ));*/
    }

    @Unique
    private void postRenderBlocks(int pass)
    {
        /*this.bytesDrawn += tessellator.draw();
        GL11.glPopMatrix();
        GL11.glEndList();
        tessellator.setTranslation(0.0D, 0.0D, 0.0D);*/
        if(Neodymium.isActive()) {
            nd$chunkMeshes.get(pass).finishConstruction();
            ((ITessellator)Tessellator.instance).enableMeshCapturing(false);
            ChunkMesh.setCaptureTarget(null);
        }
    }

    @Override
    @Unique
    public void updateRendererSort()
    {
        preUpdateRenderer(true);
        if (!this.skipRenderPass[1])
        {
            this.preRenderBlocks(1);
            this.postRenderBlocks(1);
        }
        postUpdateRenderer(true);
    }

    @Inject(method = "updateInFrustum",
            at = @At(value = "HEAD"),
            require = 1)
    private void preUpdateInFrustum(CallbackInfo ci) {
        nd$saveDrawnStatus();
    }

    @Inject(method = "updateInFrustum",
            at = @At(value = "RETURN"),
            require = 1)
    private void postUpdateInFrustum(CallbackInfo ci) {
        nd$notifyIfDrawnStatusChanged();
    }

    /*@Inject(method = {"updateRendererSort"}, at = @At(value = "HEAD"))
    private void preUpdateRendererSort(CallbackInfo ci) {
        preUpdateRenderer(true);
    }*/

    @Unique
    private void nd$reset(boolean sort) {
        nd$saveDrawnStatus();

        if(Neodymium.isActive()) {
            if(nd$chunkMeshes != null) {
                Collections.fill(nd$chunkMeshes, null);
            } else {
                nd$chunkMeshes = Lists.newArrayList(null, null);
            }
        }
    }
    
    /*@Inject(method = "preRenderBlocks",
            at = @At("HEAD"),
            require = 1)
    private void prePreRenderBlocks(int pass, CallbackInfo ci) {
        if(Neodymium.isActive()) {
            ((ITessellator) Tessellator.instance).enableMeshCapturing(true);
            ChunkMesh cm = new ChunkMesh((WorldRenderer)(Object)this, pass);
            nd$chunkMeshes.set(pass, cm);
            ChunkMesh.setCaptureTarget(cm);
        }
    }*/

    @Group(min = 1, max = 1, name = "prePreRenderBlocks")
    @Inject(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL11;glNewList(II)V", ordinal = 0, remap = false), locals = LocalCapture.CAPTURE_FAILSOFT, require = 0)
    private void prePreRenderBlocks(CallbackInfo ci, int var1, int var2, int var3, int var4, int var5, int var6, HashSet var21, byte var8, ChunkCache var9, RenderBlocks var10, int pass) {
        nd$chunkMeshes.set(pass, nd$beginRenderPass(pass));
    }
}
