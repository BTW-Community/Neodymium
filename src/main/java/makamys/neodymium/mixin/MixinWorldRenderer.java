package makamys.neodymium.mixin;
import java.util.HashSet;
import org.spongepowered.asm.mixin.injection.Group;

import net.minecraft.src.*;

import com.google.common.collect.Lists;
import makamys.neodymium.Compat;
import makamys.neodymium.Constants;
import makamys.neodymium.Neodymium;
import makamys.neodymium.ducks.ITessellator;
import makamys.neodymium.ducks.IWorldRenderer;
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
import java.util.List;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

/** Inserts hooks in WorldRenderer to listen for changes, and to grab the tessellator data right before rendering. */
@Mixin(WorldRenderer.class)
public abstract class MixinWorldRenderer implements IWorldRenderer {

    @Shadow
    public boolean isInFrustum;
    @Shadow
    public boolean[] skipRenderPass;
    
    @Shadow
    public boolean needsUpdate;

    @Shadow private static Tessellator tessellator;
    @Shadow private int bytesDrawn;
    @Shadow private int glRenderList;
    
    /*@Inject(method = {"updateRendererSort"},
            at = @At(value = "HEAD"),
            require = 1)
    private void preUpdateRendererSort(CallbackInfo ci) {
        preUpdateRenderer(true);
    }*/

    @Shadow protected abstract void setupGLTranslation();
    
    /*@Inject(method = {"updateRendererSort"},
            at = @At(value = "RETURN"),
            require = 1)
    private void postUpdateRendererSort(CallbackInfo ci) {
        postUpdateRenderer(true);
    }*/

    @Shadow public int posX;
    
    // Inject after last instruction inside if(needsUpdate) block
    @Inject(method = {"updateRenderer"},
            at = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/WorldRenderer;isInitialized:Z", ordinal = 0, shift = Shift.AFTER),
            require = 1)
    private void postUpdateRenderer(CallbackInfo ci) {
        postUpdateRenderer(false);
    }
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

    /*@Inject(method = {"updateRendererSort"}, at = @At(value = "RETURN"))
    private void postUpdateRendererSort(CallbackInfo ci) {
        postUpdateRenderer(true);
    }*/

    @Unique
    private void postUpdateRenderer(boolean sort) {
        notifyIfDrawnStatusChanged();

        if(Neodymium.isActive()) {
            if(nd$chunkMeshes != null) {
                Neodymium.renderer.onWorldRendererPost(WorldRenderer.class.cast(this), sort);
                Collections.fill(nd$chunkMeshes, null);
            }
        }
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
        if(Neodymium.isActive()) {
            nd$chunkMeshes.get(pass).finishConstruction();
            ((ITessellator)Tessellator.instance).enableMeshCapturing(false);
            ChunkMesh.setCaptureTarget(null);
        }
    }*/

    @Group(min = 1, max = 1, name = "postPostRenderBlocks")
    @Inject(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Tessellator;setTranslation(DDD)V", shift = At.Shift.AFTER, ordinal = 1), locals = LocalCapture.CAPTURE_FAILSOFT)
    private void postPostRenderBlocks(CallbackInfo ci, int var1, int var2, int var3, int var4, int var5, int var6, HashSet var21, byte var8, ChunkCache var9, RenderBlocks var10, int pass) {
        if(Neodymium.isActive()) {
            nd$chunkMeshes.get(pass).finishConstruction();
            ((ITessellator)Tessellator.instance).enableMeshCapturing(false);
            ChunkMesh.setCaptureTarget(null);
    }
    }
    
    private boolean nd$savedDrawnStatus;
    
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
            Neodymium.renderer.onWorldRendererChanged(WorldRenderer.class.cast(this), NeoRenderer.WorldRendererChange.DELETED);
        }
    }
    
    private List<ChunkMesh> nd$chunkMeshes;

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

    /*@Inject(method = {"updateRendererSort"}, at = @At(value = "HEAD"))
    private void preUpdateRendererSort(CallbackInfo ci) {
        preUpdateRenderer(true);
    }*/

    @Unique
    private void preUpdateRenderer(boolean sort) {
        saveDrawnStatus();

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
        if(Neodymium.isActive()) {
            ((ITessellator) Tessellator.instance).enableMeshCapturing(true);
            ChunkMesh cm = new ChunkMesh((WorldRenderer)(Object)this, pass);
            nd$chunkMeshes.set(pass, cm);
            ChunkMesh.setCaptureTarget(cm);
        }
    }
    
    // Inject before first instruction inside if(needsUpdate) block
    @Inject(method = {"updateRenderer"},
            at = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/WorldRenderer;needsUpdate:Z", ordinal = 0),
            require = 1)
    private void preUpdateRenderer(CallbackInfo ci) {
        preUpdateRenderer(false);
    }
    
    @Override
    public List<ChunkMesh> getChunkMeshes() {
        return nd$chunkMeshes;
    }
    
    @Inject(method = "updateInFrustum",
            at = @At(value = "HEAD"),
            require = 1)
    private void preUpdateInFrustum(CallbackInfo ci) {
        saveDrawnStatus();
    }

    @Group(min = 1, max = 1, name = "postPostRenderBlocks")
    @Inject(method = "updateRenderer", at = @At(value = "INVOKE", target = "Lnet/minecraft/src/Tessellator;setTranslation(DDD)V", shift = At.Shift.AFTER, ordinal = 1), locals = LocalCapture.CAPTURE_FAILSOFT)
    private void postPostRenderBlocks1(CallbackInfo ci, int var1, int var2, int var3, int var4, int var5, int var6, HashSet var21, int var8, ChunkCache var9, RenderBlocks var10, int pass) {
        if(Neodymium.isActive()) {
            nd$chunkMeshes.get(pass).finishConstruction();
            ((ITessellator)Tessellator.instance).enableMeshCapturing(false);
            ChunkMesh.setCaptureTarget(null);
        }
    }
    
    @Inject(method = "updateInFrustum",
            at = @At(value = "RETURN"),
            require = 1)
    private void postUpdateInFrustum(CallbackInfo ci) {
        notifyIfDrawnStatusChanged();
    }
    
    @Unique
    private void saveDrawnStatus() {
        nd$savedDrawnStatus = isDrawn();
    }


    @Redirect(method = "updateRenderer",
              at = @At(value = "INVOKE",
                       target = "Lorg/lwjgl/opengl/GL11;glNewList(II)V"),
              require = 1)
    private void noNewList(int list, int mode) {
        if (!Neodymium.isActive() || Constants.KEEP_RENDER_LIST_LOGIC) {
            GL11.glNewList(list, mode);
        }
    }

    @Redirect(method = "updateRenderer",
              at = @At(value = "INVOKE",
                       target = "Lorg/lwjgl/opengl/GL11;glEndList()V"),
              require = 1)
    private void noEndList() {
        if (!Neodymium.isActive() || Constants.KEEP_RENDER_LIST_LOGIC)
            GL11.glEndList();
    }
    
    @Unique
    private void notifyIfDrawnStatusChanged() {
        boolean drawn = isDrawn();
        if(Neodymium.isActive() && drawn != nd$savedDrawnStatus) {
            Neodymium.renderer.onWorldRendererChanged(WorldRenderer.class.cast(this), drawn ? NeoRenderer.WorldRendererChange.VISIBLE : NeoRenderer.WorldRendererChange.INVISIBLE);
        }
    }
    
    @Override
    public boolean isDrawn() {
        return (isInFrustum || Compat.isOptiFineShadersEnabled()) && !(skipRenderPass[0] && skipRenderPass[1]);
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
}
