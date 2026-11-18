package makamys.neodymium.renderer;

import makamys.neodymium.Compat;
import makamys.neodymium.Neodymium;
import makamys.neodymium.config.Config;
import makamys.neodymium.ducks.NeodymiumWorldRenderer;
import makamys.neodymium.lod.LodManager;
import makamys.neodymium.lod.LodProf;
import makamys.neodymium.renderer.Mesh.GPUStatus;
import makamys.neodymium.renderer.attribs.AttributeSet;
import makamys.neodymium.util.*;
import makamys.neodymium.util.Util;
import makamys.neodymium.util.FrustumHelper;
import net.minecraft.src.*;
import org.lwjgl.BufferUtils;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.*;
import org.lwjgl.util.vector.Matrix4f;
import org.lwjgl.util.vector.Vector4f;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.atomic.AtomicInteger;

import static makamys.neodymium.Constants.VERSION;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.glMultiDrawArrays;
import static org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.glBindVertexArray;

/**
 * The main renderer class.
 */
public class NeoRenderer {

    public boolean hasInited = false;
    public boolean isFirstPass = true;
    public boolean destroyPending;
    public boolean reloadPending;
    public int rendererSpeedup;

    private static boolean[] wasDown = new boolean[256];

    public boolean renderWorld;
    public boolean rendererActive;
    private boolean showMemoryDebugger;

    public boolean forceRenderFog;
    public boolean hasIncompatibilities;

    private boolean fogEnabled;
    /** GL_FOG as the game set it (fogEnabled also respects OptiFine's fog setting). */
    private boolean fogEnabledGL;
    private final IndirectCommands indirect = new IndirectCommands();

    private int[] shaderProgramsFog = {0, 0};
    private int[] shaderProgramsNoFog = {0, 0};
    private final Map<Integer, Map<String, Integer>> uniformLocations = new HashMap<>();
    private int fogMode;
    private float fogDensity;
    private List<GPUMemoryManager> mems = new ArrayList<>();
    private Map<Integer, List<GPUMemoryManager>> memMap = new HashMap<>();
    private AttributeSet attributes;
    
    private FrustumHelper frustumHelper = new FrustumHelper();

    private Map<ChunkCoordIntPair, NeoRegion> loadedRegionsMap = new HashMap<>();
    private List<NeoRegion> loadedRegionsList = new ArrayList<>();

    public World world;

    // Eye position in world space
    private double eyePosX;
    private double eyePosY;
    private double eyePosZ;

    // Eye position in world space, transformed by model-view matrix (takes third person camera offset into account)
    private double eyePosXT;
    private double eyePosYT;
    private double eyePosZT;

    // eyePos?T divided by 16 
    int eyePosXTDiv;
    int eyePosYTDiv;
    int eyePosZTDiv;

    private int renderedMeshesRender, renderedPolygonsRender;
    private int renderedMeshesShadow, renderedPolygonsShadow;

    public NeoRenderer(World world) {
        this.world = world;
        if (shouldRenderInWorld(world)) {
            hasInited = init();
        }

        renderWorld = true;
        rendererActive = true;
    }

    Vector4f transformedOrigin = new Vector4f();


    private int gcCounter = 0;
    public int preRenderSortedRenderers(int renderPass, double alpha, WorldRenderer[] sortedWorldRenderers) {
        if (!hasInited)
            return 0;

        var mc = Minecraft.getMinecraft();
        var opaquePass = renderPass == 0;
        var isShadowPass = Compat.isShadersShadowPass();
        var shouldRender = rendererActive && renderWorld;

        if (isFirstPass) {
            renderedMeshesRender = 0;
            renderedPolygonsRender = 0;
            renderedMeshesShadow = 0;
            renderedPolygonsShadow = 0;

            mainLoop();
            if (mc.currentScreen == null)
                handleKeyboard();
        }

        var rendered = 0;
        // BTW also renders passes that never have chunk geometry (4, 5): no need to read the GL state for those.
        if (shouldRender && (opaquePass || memMap.containsKey(renderPass))) {
            updateGLValues();
            if (opaquePass) {
                updateEyePos(alpha);

                if (!isShadowPass)
                    sortMeshes(frameCounter % 100 == 0, frameCounter % Config.sortFrequency == 0);

                initIndexBuffers(isShadowPass);
            }

            if (isFirstPass && !Compat.keepRenderListLogic() && !Compat.isFalseTweaksModPresent())
                updateRenderGlobalStats();

            if (opaquePass && !isShadowPass && !Compat.isOptiFineShadersEnabled()) {
                LodProf.gpuMark(LodProf.M_LOD_START);
                LodManager.render(modelView, projBuf, eyePosX, eyePosY, eyePosZ, fogColorBuf, fogStartEnd.get(0),
                        fogStartEnd.get(1), fogMode, fogDensity, fogEnabledGL);
                LodProf.gpuMark(LodProf.M_LOD_END);
            }

            rendered = render(renderPass, alpha);
            if (!isShadowPass)
                LodProf.gpuMark(opaquePass ? LodProf.M_REAL0_END : LodProf.M_REAL1_END);
        }

        isFirstPass = false;
        return rendered;
    }

    private void updateEyePos(double alpha) {
        transformedOrigin.set(0, 0, 0, 1);
        Matrix4f.transform(modelViewMatrixInv, transformedOrigin, transformedOrigin);

        var rve = Minecraft.getMinecraft().renderViewEntity;

        eyePosX = rve.lastTickPosX + (rve.posX - rve.lastTickPosX) * alpha;
        eyePosY = rve.lastTickPosY + (rve.posY - rve.lastTickPosY) * alpha + rve.getEyeHeight();
        eyePosZ = rve.lastTickPosZ + (rve.posZ - rve.lastTickPosZ) * alpha;

        eyePosXT = eyePosX + transformedOrigin.x;
        eyePosYT = eyePosY + transformedOrigin.y;
        eyePosZT = eyePosZ + transformedOrigin.z;

        eyePosXTDiv = Math.floorDiv((int) Math.floor(eyePosXT), 16);
        eyePosYTDiv = Math.floorDiv((int) Math.floor(eyePosYT), 16);
        eyePosZTDiv = Math.floorDiv((int) Math.floor(eyePosZT), 16);
    }

    public void onRenderTickEnd() {
        StagingUpload.flush();
        if (Neodymium.isActive()) {
            if (reloadPending) {
                Minecraft.getMinecraft().renderGlobal.loadRenderers();
                return;
            }

            if (gcCounter % 4 == 0) {
                for (var mem : mems)
                    mem.runGC(false);
            }
            gcCounter++;

            if (showMemoryDebugger) {
                int yOff = 20;
                boolean drawing = false;
                for (var mem : mems) {
                    if (mem != null) {
                        if (!drawing) {
                            drawing = true;
                            GuiHelper.begin();
                        }
                        yOff = mem.drawDebugInfo(yOff) + 10;
                    }
                }
                if (drawing)
                    GuiHelper.end();
            }

            isFirstPass = true;
        } else if (destroyPending) {
            destroy();
            destroyPending = false;
            Neodymium.renderer = null;
            Minecraft.getMinecraft().renderGlobal.loadRenderers();
        }
    }

    private void sortMeshes(boolean pass0, boolean pass1) {
        sortMeshesIncremental(pass0, pass1);
    }
    
    private static final int REGIONS_TO_SORT_PER_FRAME = 16; // Sort 4 regions per frame
    
    private void sortMeshesIncremental(boolean pass0, boolean pass1) {
        // Without this, regions would be flagged as sorted without being sorted.
        if (!pass0 && !pass1)
            return;

        // Collect regions that need sorting, prioritizing by:
        // 1. Regions that have never been sorted (needsSort = true)
        // 2. Regions sorted longest ago
        // 3. Visible regions over invisible ones
        
        for (var mem: mems) {
            List<NeoRegion> regionsToSort = new ArrayList<>();
            List<NeoRegion> regionsSortedLongAgo = new ArrayList<>();
            
            for (NeoRegion r : loadedRegionsMap.values()) {
                NeoRegion.RenderData renderData = r.getRenderData(mem);
                
                if (renderData.needsSort()) {
                    // Priority: regions that have never been sorted
                    regionsToSort.add(r);
                } else {
                    // Collect regions for potential re-sorting
                    regionsSortedLongAgo.add(r);
                }
            }
            
            // Sort the "sorted long ago" list by last sort frame (oldest first)
            regionsSortedLongAgo.sort((a, b) -> {
                int frameA = a.getRenderData(mem).getLastSortFrame();
                int frameB = b.getRenderData(mem).getLastSortFrame();
                return Integer.compare(frameA, frameB);
            });
            
            // Fill up to REGIONS_TO_SORT_PER_FRAME with oldest sorted regions
            int slotsRemaining = REGIONS_TO_SORT_PER_FRAME - regionsToSort.size();
            for (int i = 0; i < Math.min(slotsRemaining, regionsSortedLongAgo.size()); i++) {
                regionsToSort.add(regionsSortedLongAgo.get(i));
            }
            
            // Sort the selected regions
            for (NeoRegion r : regionsToSort) {
                r.getRenderData(mem).sort(eyePosX, eyePosY, eyePosZ, pass0, pass1, frameCounter);
            }
        }
    }

    private boolean isRendererVisible(WorldRenderer wr, boolean shadowPass) {
        return shadowPass || wr.isVisible;
    }

    public int frameCount() {
        return frameCounter;
    }

    private void initIndexBuffers(boolean shadowPass) {
        boolean lodActive = LodManager.isActive() && !shadowPass;
        loadedRegionsList.clear();
        loadedRegionsList.addAll(loadedRegionsMap.values());
        loadedRegionsList.sort(Comparators.REGION_DISTANCE_COMPARATOR.setOrigin(eyePosX, eyePosY, eyePosZ));

        if (lodActive)
            LodManager.beginFrameMask();
        long frameMillis = System.currentTimeMillis();
        for (var mem: mems) {
            mem.piFirst.clear();
            mem.piCount.clear();
            int order = mem.pass == 0 ? 1 : -1;
            for (int regionI = order == 1 ? 0 : loadedRegionsList.size() - 1; regionI >= 0 && regionI < loadedRegionsList.size(); regionI += order) {
                NeoRegion neoRegion = loadedRegionsList.get(regionI);
                NeoRegion.RenderData region = neoRegion.getRenderData(mem);
                
                // Perform region-level frustum culling (skip if outside frustum)
                if (!shadowPass && !neoRegion.testFrustumVisibility(frustumHelper, frameCounter, eyePosX, eyePosY, eyePosZ)) {
                    // Set empty batch range for culled regions
                    region.batchFirst = mem.piFirst.position();
                    region.batchLimit = mem.piFirst.position();
                    continue;
                }
                
                region.batchFirst = mem.piFirst.position();
                for (Mesh mesh : region.getSentMeshes()) {
                    WorldRenderer wr = ((ChunkMesh) mesh).wr;
                    NeoChunk neoChunk = lodActive ? neoRegion.getChunkAbsolute(mesh.chunkX(), mesh.chunkZ()) : null;
                    if (lodActive && !neoChunk.interior)
                        continue; // edge chunk: the LOD terrain covers it
                    if (lodActive && mem.pass == 0)
                        LodManager.noteRealChunk(mesh.chunkX(), mesh.chunkZ());
                    if ((shadowPass || wr.isInFrustum) && mesh.visible && isRendererVisible(wr, shadowPass) && shouldRenderMesh(mesh)) {
                        if (mem.piFirst.position() >= mem.piFirst.limit() - 16) {
                            mem.growIndexBuffers();
                        }
                        int meshes = mesh.writeToIndexBuffer(mem.piFirst, mem.piCount, eyePosXTDiv, eyePosYTDiv, eyePosZTDiv, mem.pass);
                        if (lodActive && meshes > 0)
                            LodManager.markRealChunkDrawn(mesh.chunkX(), mesh.chunkZ(), neoChunk.isSettled(frameMillis), mem.pass == 1);
                        if (shadowPass) {
                            renderedMeshesShadow += meshes;
                        } else {
                            renderedMeshesRender += meshes;
                        }
                        for (int j = mem.piCount.position() - meshes; j < mem.piCount.position(); j++) {
                            var count = mem.piCount.get(j) / mem.verticesPerPolygon;
                            if (shadowPass) {
                                renderedPolygonsShadow += count;
                            } else {
                                renderedPolygonsRender += count;
                            }
                        }
                    }
                    if(Compat.isSpeedupAnimationsEnabled() && !Compat.keepRenderListLogic()) {
                        // Hodgepodge hooks this method to decide what animations to play, make sure it runs
                        wr.getGLCallListForPass(mem.pass);
                    }
                }
                region.batchLimit = mem.piFirst.position();
            }
            mem.piFirst.flip();
            mem.piCount.flip();
        }
        if (lodActive)
            LodManager.endFrameMask();
        if (GLCaps.indirectDraw) {
            indirect.begin();
            for (var mem : mems)
                mem.indirectBase = indirect.append(mem.piFirst, mem.piCount);
            indirect.upload();
        }
    }

    private boolean shouldRenderMesh(Mesh mesh) {
        if (Compat.isShadersShadowPass())
            return true;
        if ((Config.maxMeshesPerFrame == -1 || renderedMeshesRender < Config.maxMeshesPerFrame)) {
            if ((!isFogEnabled() && !Config.fogOcclusionWithoutFog)
                || Config.fogOcclusion == !Config.fogOcclusion
                || mesh.distSq(
                    eyePosX / 16.0,
                    mesh.y + 0.5,
                    eyePosZ / 16.0)
                   < Math.pow((fogStartEnd.get(1)) / 16.0 + 1.0, 2)) {
                return true;
            }
        }
        return false;
    }



    private static class DelayedTask implements Comparable<DelayedTask> {
        public final int timestamp;
        public final Runnable task;
        private final int idx;
        private static final AtomicInteger IIDX = new AtomicInteger();
        public DelayedTask(int timestamp, Runnable task) {
            this.timestamp = timestamp;
            this.task = task;
            idx = IIDX.getAndIncrement();
        }
        @Override
        public int compareTo(DelayedTask o) {
            if (timestamp == o.timestamp) {
                return Integer.compare(idx, o.idx);
            }
            return Integer.compare(timestamp, o.timestamp);
        }
    }
    private static int frameCounter = 0;
    private static final TreeSet<DelayedTask> tasks = new TreeSet<>();

    public static void submitTask(Runnable task, int delayFrames) {
        tasks.add(new DelayedTask(frameCounter + delayFrames, task));
    }

    private static void updateRenderGlobalStats() {
        // Normally renderSortedRenderers does this, but we cancelled it
        if (true) return;

        RenderGlobal rg = Minecraft.getMinecraft().renderGlobal;

        for(WorldRenderer wr : rg.sortedWorldRenderers) {
            if(wr != null) {
                ++rg.renderersLoaded;
                if (wr.skipRenderPass[0] && wr.skipRenderPass[1] && wr.skipRenderPass[2] && wr.skipRenderPass[3]) {
                    ++rg.renderersSkippingRenderPass;
                } else if (!wr.isInFrustum) {
                    ++rg.renderersBeingClipped;
                } else if (rg.occlusionEnabled && !wr.isVisible) {
                    ++rg.renderersBeingOccluded;
                } else {
                    ++rg.renderersBeingRendered;
                }
            }
        }
    }

    private void mainLoop() {
        if (!tasks.isEmpty()) {
            var task = tasks.first();
            if (task.timestamp - frameCounter < 0) {
                tasks.pollFirst();
                task.task.run();
            }
        }
        frameCounter++;
        if (Minecraft.getMinecraft().playerController.netClientHandler.doneLoadingTerrain) {
            for (Iterator<Entry<ChunkCoordIntPair, NeoRegion>> it = loadedRegionsMap.entrySet().iterator(); it.hasNext(); ) {
                Entry<ChunkCoordIntPair, NeoRegion> kv = it.next();
                NeoRegion v = kv.getValue();

                if (v.shouldDelete()) {
                    v.destroy();
                    it.remove();
                } else {
                    v.tick();
                }
            }
        }
    }

    private void handleKeyboard() {
        if (Config.debugPrefix == 0 || (Config.debugPrefix != -1 && Keyboard.isKeyDown(Config.debugPrefix))) {
            if (CheatHelper.canCheat()) {
                if (Keyboard.isKeyDown(Keyboard.KEY_F) && !wasDown[Keyboard.KEY_F]) {
                    rendererActive = !rendererActive;
                }
                if (Keyboard.isKeyDown(Keyboard.KEY_V) && !wasDown[Keyboard.KEY_V]) {
                    renderWorld = !renderWorld;
                }
            }
            if (Keyboard.isKeyDown(Keyboard.KEY_R) && !wasDown[Keyboard.KEY_R]) {
                reloadShader();
            }
            if (Keyboard.isKeyDown(Keyboard.KEY_M) && !wasDown[Keyboard.KEY_M]) {
                showMemoryDebugger = !showMemoryDebugger;
            }
            if (Keyboard.isKeyDown(Keyboard.KEY_P) && !wasDown[Keyboard.KEY_P]) {
                Util.dumpTexture();
            }
            if (Keyboard.isKeyDown(Keyboard.KEY_LEFT) && !wasDown[Keyboard.KEY_LEFT]) {
                reloadPending = true;
            }
            if (Keyboard.isKeyDown(Keyboard.KEY_RIGHT) && !wasDown[Keyboard.KEY_RIGHT]) {
                if (rendererSpeedup == 0) {
                    rendererSpeedup = 300;
                } else {
                    rendererSpeedup = 0;
                }
            }
        }
        for (int i = 0; i < 256; i++) {
            wasDown[i] = Keyboard.isKeyDown(i);
        }
    }

    FloatBuffer modelView = BufferUtils.createFloatBuffer(16);
    FloatBuffer projBuf = BufferUtils.createFloatBuffer(16);
    IntBuffer viewportBuf = BufferUtils.createIntBuffer(16);
    //FloatBuffer projInvBuf = BufferUtils.createFloatBuffer(16);
    FloatBuffer fogColorBuf = BufferUtils.createFloatBuffer(16);
    FloatBuffer fogStartEnd = BufferUtils.createFloatBuffer(2);
    Matrix4f modelViewMatrix = new Matrix4f();
    Matrix4f modelViewMatrixInv = new Matrix4f();
    Matrix4f projMatrix = new Matrix4f();
    Matrix4f mvpMatrix = new Matrix4f();

    private static final boolean DEBUG_NO_REAL = Boolean.getBoolean("neodymium.debugNoRealTerrain");

    private int render(int pass, double alpha) {
        StagingUpload.flush();
        if (DEBUG_NO_REAL)
            return 0;
        var mems = memMap.get(pass);
        if (mems == null)
            return 0;

        if (!Compat.isOptiFineShadersEnabled()) {
            int shader = getShaderProgram(pass);

            if (shader == 0) return 0;
            glUseProgram(shader);
            updateUniforms(alpha, pass);
        }

        if (isWireframeEnabled()) {
            GL11.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_LINE);
        }

        int u_renderOffset = -1;
        double camBlockX = Math.floor(eyePosX), camBlockY = Math.floor(eyePosY), camBlockZ = Math.floor(eyePosZ);
        if (!Compat.isOptiFineShadersEnabled()) {
            u_renderOffset = uniformLocation(getShaderProgram(pass), "renderOffset");
            int u_cameraFrac = uniformLocation(getShaderProgram(pass), "cameraFrac");
            glUniform3f(u_cameraFrac, (float) (eyePosX - camBlockX), (float) (eyePosY - camBlockY), (float) (eyePosZ - camBlockZ));
        }

        var er = Minecraft.getMinecraft().entityRenderer;
        er.enableLightmap(alpha);

        var rendered = 0;
        boolean useIndirect = GLCaps.indirectDraw && indirect.bind();
        for (var mem: mems) {
            glBindVertexArray(mem.VAO);
            int oldLimit = mem.piFirst.limit();

            int order = pass == 0 ? 1 : -1;
            for (int regionI = order == 1 ? 0 : loadedRegionsList.size() - 1; regionI >= 0 && regionI < loadedRegionsList.size(); regionI += order) {
                NeoRegion.RenderData region = loadedRegionsList.get(regionI).getRenderData(mem);
                int draws = region.batchLimit - region.batchFirst;
                if (draws <= 0)
                    continue;
                rendered += draws;
                Util.setPositionAndLimit(mem.piFirst, region.batchFirst, region.batchLimit);
                Util.setPositionAndLimit(mem.piCount, region.batchFirst, region.batchLimit);

                if (Compat.isOptiFineShadersEnabled()) {
                    GL11.glMatrixMode(GL_MODELVIEW);

                    var offsetX = (float) (region.originX - eyePosX);
                    var offsetY = (float) ((region.originY - eyePosY) + 0.12);
                    var offsetZ = (float) (region.originZ - eyePosZ);

                    GL11.glPushMatrix();
                    GL11.glTranslatef(offsetX, offsetY, offsetZ);
                } else {
                    glUniform3f(u_renderOffset, (float) (region.originX - camBlockX), (float) (region.originY - camBlockY), (float) (region.originZ - camBlockZ));
                }

                if (useIndirect)
                    indirect.draw(mem.drawMode, mem.indirectBase + region.batchFirst, draws);
                else
                    glMultiDrawArrays(mem.drawMode, mem.piFirst, mem.piCount);

                if (Compat.isOptiFineShadersEnabled())
                    GL11.glPopMatrix();
            }
            Util.setPositionAndLimit(mem.piFirst, 0, oldLimit);
            Util.setPositionAndLimit(mem.piCount, 0, oldLimit);
        }

        if (useIndirect)
            indirect.unbind();

        if (isWireframeEnabled()) {
            GL11.glPolygonMode(GL11.GL_FRONT_AND_BACK, GL11.GL_FILL);
        }

        if (!Compat.isOptiFineShadersEnabled()) {
            glUseProgram(0);
        }

        glBindVertexArray(0);

        er.disableLightmap(alpha);
        return rendered;
    }

    // Asking the driver every frame makes it wait for everything queued so far.
    private int uniformLocation(int program, String name) {
        Map<String, Integer> locations = uniformLocations.computeIfAbsent(program, k -> new HashMap<>());
        Integer location = locations.get(name);
        if (location == null) {
            location = org.lwjgl.opengl.GL20.glGetUniformLocation(program, name);
            locations.put(name, location);
        }
        return location;
    }

    private void updateGLValues() {
        glGetFloat(GL_MODELVIEW_MATRIX, modelView);

        glGetFloat(GL_PROJECTION_MATRIX, projBuf);

        glGetInteger(GL_VIEWPORT, viewportBuf);

        // Calculate combined model-view-projection matrix for frustum culling BEFORE inverting
        modelViewMatrix.load(modelView);
        modelView.flip();
        
        Matrix4f projMatrixForFrustum = new Matrix4f();
        projMatrixForFrustum.load(projBuf);
        projBuf.flip();
        Matrix4f.mul(projMatrixForFrustum, modelViewMatrix, mvpMatrix);
        frustumHelper.extractPlanes(mvpMatrix);
        
        // Now do the normal inversion for existing code
        projBuf.position(0);
        projMatrix.load(projBuf);
        projBuf.flip();
        projMatrix.invert();
        //projMatrix.store(projInvBuf);
        //projInvBuf.flip();

        modelViewMatrixInv.load(modelViewMatrix).invert();

        fogColorBuf.clear();
        fogColorBuf.limit(16);
        glGetFloat(GL_FOG_COLOR, fogColorBuf);
        fogColorBuf.limit(4);

        fogStartEnd.clear();
        fogStartEnd.put(glGetFloat(GL_FOG_START));
        fogStartEnd.put(glGetFloat(GL_FOG_END));

        fogStartEnd.flip();

        fogEnabledGL = GL11.glIsEnabled(GL11.GL_FOG);
        fogEnabled = fogEnabledGL && !OFUtil.isFogOff();
        fogMode = glGetInteger(GL_FOG_MODE);
        fogDensity = glGetFloat(GL_FOG_DENSITY);
    }

    private void updateUniforms(double alpha, int pass) {
        int shaderProgram = getShaderProgram(pass);

        int u_modelView = uniformLocation(shaderProgram, "modelView");
        int u_proj = uniformLocation(shaderProgram, "proj");
        int u_playerPos = uniformLocation(shaderProgram, "playerPos");
        int u_viewport = uniformLocation(shaderProgram, "viewport");
        //int u_projInv = uniformLocation(shaderProgram, "projInv");
        int u_fogColor = uniformLocation(shaderProgram, "fogColor");
        int u_fogStartEnd = uniformLocation(shaderProgram, "fogStartEnd");
        int u_fogMode = uniformLocation(shaderProgram, "fogMode");
        int u_fogDensity = uniformLocation(shaderProgram, "fogDensity");

        glUniformMatrix4(u_modelView, false, modelView);
        glUniformMatrix4(u_proj, false, projBuf);
        //glUniformMatrix4(u_projInv, false, projInvBuf);
        glUniform4f(u_viewport, viewportBuf.get(0), viewportBuf.get(1), viewportBuf.get(2), viewportBuf.get(3));
        glUniform4(u_fogColor, fogColorBuf);
        glUniform2(u_fogStartEnd, fogStartEnd);
        glUniform1i(u_fogMode, fogMode);
        glUniform1f(u_fogDensity, fogDensity);
        glUniform3f(u_playerPos, (float) eyePosX, (float) eyePosY, (float) eyePosZ);

        if (Compat.ft$isDynamicLights()) {
            int u_playerHandLight = uniformLocation(shaderProgram, "playerHandLight");
            if (Compat.isRPLEModPresent()) {
                short light = Compat.RPLECompat.getLightLevel(Minecraft.getMinecraft().renderViewEntity);
                /*float r = ServerColorHelper.red(light) / 16.0f;
                float g = ServerColorHelper.green(light) / 16.0f;
                float b = ServerColorHelper.blue(light) / 16.0f;
                glUniform3f(u_playerHandLight, r, g, b);*/
            } else {
                int playerLight = Compat.FalseTweaksCompat.getLightLevel(Minecraft.getMinecraft().renderViewEntity);
                glUniform1f(u_playerHandLight, playerLight / 16.0f);
            }
        }

        if (Compat.isRPLEModPresent()) {
            //TODO connect to RPLE gl api (once that exists)
            // For now we just use the RPLE default texture indices
            int u_light_r = uniformLocation(shaderProgram, "lightTexR");
            int u_light_g = uniformLocation(shaderProgram, "lightTexG");
            int u_light_b = uniformLocation(shaderProgram, "lightTexB");
            glUniform1i(u_light_r, 1);
            glUniform1i(u_light_g, 2);
            glUniform1i(u_light_b, 3);
        } else {
            int u_light = uniformLocation(shaderProgram, "lightTex");
            glUniform1i(u_light, 1);
        }

        modelView.position(0);
        projBuf.position(0);
        viewportBuf.position(0);
        //projInvBuf.position(0);
        fogColorBuf.position(0);
        fogStartEnd.position(0);
    }

    /**
     * @implSpec The attributes here need to be kept in sync with {@link makamys.neodymium.renderer.compat.RenderUtil#writeMeshPolygonToBuffer(int[], int, BufferWriter, int, int)}
     */
    public boolean init() {
        Compat.updateOptiFineShadersState();
        GLCaps.init();

        attributes = new AttributeSet();

        Neodymium.util.initVertexAttributes(attributes);

        reloadShader();
        return true;
    }

    private GPUMemoryManager initMemoryManager(int pass, int drawMode, int verticesPerPolygon) throws Exception {
        var mem = new GPUMemoryManager(mems.size(), pass, drawMode, verticesPerPolygon);
        mems.add(mem);
        memMap.computeIfAbsent(pass, p -> new ArrayList<>()).add(mem);

        glBindVertexArray(mem.VAO);

        glBindBuffer(GL_ARRAY_BUFFER, mem.VBO);

        Neodymium.util.applyVertexAttributes(attributes);

        glBindBuffer(GL_ARRAY_BUFFER, 0);
        glBindVertexArray(0);
        return mem;
    }

    public int getStride() {
        return attributes.stride();
    }

    public void reloadShader(int pass, AttributeSet attributeSet) {
        uniformLocations.clear();
        for (int hasFog = 0; hasFog <= 1; hasFog++) {
            Map<String, String> defines = new HashMap<>();
            if (hasFog == 1) {
                defines.put("RENDER_FOG", "");
            }
            if (Config.shortUV) {
                defines.put("SHORT_UV", "");
            }
            if (Compat.isRPLEModPresent()) {
                defines.put("RPLE", "");
            }
            if (pass == 0) {
                defines.put("PASS_0", "");
            }
            if (Compat.ft$isDynamicLights()) {
                defines.put("DYN_LIGHTS", "");
                if (Compat.ft$isDynamicLightsCircular()) {
                    defines.put("DYN_LIGHTS_CIRCULAR", "");
                }
                if (Compat.isRPLEModPresent()) {
                    defines.put("DYN_LIGHTS_DATATYPE", "vec3");
                } else {
                    defines.put("DYN_LIGHTS_DATATYPE", "float");
                }
            }

            attributeSet.addDefines(defines);

            boolean errors = false;

            int vertexShader;
            vertexShader = glCreateShader(GL_VERTEX_SHADER);

            glShaderSource(vertexShader, Preprocessor.preprocess(Util.readFile("shaders/chunk.vert"), defines));
            glCompileShader(vertexShader);

            if (glGetShaderi(vertexShader, GL_COMPILE_STATUS) == 0) {
                System.out.println("Error compiling vertex shader: " + glGetShaderInfoLog(vertexShader, 256));
                errors = true;
            }

            int fragmentShader;
            fragmentShader = glCreateShader(GL_FRAGMENT_SHADER);

            glShaderSource(fragmentShader, Preprocessor.preprocess(Util.readFile("shaders/chunk.frag"), defines));
            glCompileShader(fragmentShader);

            if (glGetShaderi(fragmentShader, GL_COMPILE_STATUS) == 0) {
                System.out.println("Error compiling fragment shader: " + glGetShaderInfoLog(fragmentShader, 256));
                errors = true;
            }

            int newShaderProgram = glCreateProgram();
            glAttachShader(newShaderProgram, vertexShader);
            glAttachShader(newShaderProgram, fragmentShader);
            glLinkProgram(newShaderProgram);

            if (glGetProgrami(newShaderProgram, GL_LINK_STATUS) == 0) {
                System.out.println("Error linking shader: " + glGetShaderInfoLog(newShaderProgram, 256));
                errors = true;
            }

            if (!errors) {
                ((hasFog == 1) ? shaderProgramsFog : shaderProgramsNoFog)[pass] = newShaderProgram;
            }

            glDeleteShader(vertexShader);
            glDeleteShader(fragmentShader);
        }
    }

    public void reloadShader() {
        reloadShader(0, attributes);
        reloadShader(1, attributes);
    }

    public void destroy() {
        if (!hasInited) return;

        indirect.destroy();
        StagingUpload.destroy();
        glDeleteProgram(shaderProgramsFog[0]);
        glDeleteProgram(shaderProgramsFog[1]);
        glDeleteProgram(shaderProgramsNoFog[0]);
        glDeleteProgram(shaderProgramsNoFog[1]);
        for (var mem: mems) {
            mem.destroy();
        }

        for (var region: loadedRegionsList) {
            region.destroy();
        }
        LodManager.clearMask();
    }

    public void onWorldRendererChanged(WorldRenderer wr, WorldRendererChange change) {
        int x = Math.floorDiv(wr.posX, 16);
        int y = Math.floorDiv(wr.posY, 16);
        int z = Math.floorDiv(wr.posZ, 16);
        NeoChunk neoChunk = getNeoChunk(x, z);

        neoChunk.isSectionVisible[y] = change == WorldRendererChange.VISIBLE;
        if (change == WorldRendererChange.DELETED) {
            neoChunk.builtSections &= ~(1 << y);
            neoChunk.dirtySections &= ~(1 << y);
            neoChunk.sectionsChanged();
            // Only happens when the renderer moves away: the chunk leaves the real area.
            neoChunk.unsettle();
            removeMesh(neoChunk.chunkMeshes[y]);
            if (neoChunk.chunkMeshes[y] != null) {
                neoChunk.chunkMeshes[y].destroy();
                neoChunk.chunkMeshes[y] = null;
                neoChunk.region.meshes--;
            }
        }
        neoChunkChanged(neoChunk);
    }

    /** Which of the chunk's sections (bits) are in the view frustum. */
    int sectionsInView(int cx, int cz, int sections) {
        int out = 0;
        double x0 = cx * 16.0 - eyePosX, z0 = cz * 16.0 - eyePosZ;
        for (int y = 0; y < 16; y++)
            if ((sections >> y & 1) != 0 && frustumHelper.testAABB(x0, y * 16.0 - eyePosY, z0, x0 + 16, y * 16.0 + 16 - eyePosY, z0 + 16))
                out |= 1 << y;
        return out;
    }

    // A chunk that nothing has used yet has no built sections either: no need to create it for this.
    public void onWorldRendererDirty(WorldRenderer wr) {
        int y = Math.floorDiv(wr.posY, 16);
        if (y < 0 || y >= 16)
            return;
        int x = Math.floorDiv(wr.posX, 16), z = Math.floorDiv(wr.posZ, 16);
        NeoRegion region = loadedRegionsMap.get(new ChunkCoordIntPair(Math.floorDiv(x, NeoRegion.SIZE), Math.floorDiv(z, NeoRegion.SIZE)));
        NeoChunk neoChunk = region == null ? null : region.getChunkIfPresent(x, z);
        if (neoChunk != null)
            neoChunk.dirtySections |= 1 << y;
    }

    public void onWorldRendererPost(WorldRenderer wr, boolean sort) {
        int x = Math.floorDiv(wr.posX, 16);
        int y = Math.floorDiv(wr.posY, 16);
        int z = Math.floorDiv(wr.posZ, 16);

        if (Minecraft.getMinecraft().theWorld.getChunkFromChunkCoords(x, z).isChunkLoaded) {
            NeoChunk neoChunk = getNeoChunk(x, z);
            neoChunk.isSectionVisible[y] = ((NeodymiumWorldRenderer) wr).nd$isDrawn();
            neoChunk.putChunkMeshes(y, ((NeodymiumWorldRenderer) wr).nd$getChunkMeshes(), sort);
            neoChunk.builtSections |= 1 << y;
            neoChunk.dirtySections &= ~(1 << y);
            neoChunk.sectionsChanged();
            LodManager.markClientChunkDirty(x, z);
        }
    }

    public void onRenderFog() {
        forceRenderFog = false;
    }

    private NeoChunk getNeoChunk(int chunkX, int chunkZ) {
        return getRegionContaining(chunkX, chunkZ).getChunkAbsolute(chunkX, chunkZ);
    }

    private NeoRegion getRegionContaining(int chunkX, int chunkZ) {
        int regionX = Math.floorDiv(chunkX, NeoRegion.SIZE);
        int regionZ = Math.floorDiv(chunkZ, NeoRegion.SIZE);
        ChunkCoordIntPair key = new ChunkCoordIntPair(regionX, regionZ);

        NeoRegion region = loadedRegionsMap.get(key);
        if (region == null) {
            region = NeoRegion.load(regionX, regionZ);
            loadedRegionsMap.put(key, region);
        }
        return region;
    }

    public void setVisible(NeoChunk chunk, boolean visible) {
        setVisible(chunk, visible, false);
    }

    public void setVisible(NeoChunk neoChunk, boolean visible, boolean forceCheck) {
        if (!forceCheck && visible == neoChunk.visible) return;

        neoChunk.visible = visible;
        neoChunkChanged(neoChunk);
    }

    public void neoChunkChanged(NeoChunk neoChunk) {
        int newLOD = neoChunk.hasChunkMeshes() ? 2 : 0;
        for (int y = 0; y < 16; y++) {
            for (int pass = 0; pass < 2; pass++) {
                ChunkMesh cm = neoChunk.chunkMeshes[y * 2 + pass];
                if (cm != null) {
                    if (neoChunk.isSectionVisible[y] && newLOD == 2) {
                        if (!cm.visible) {
                            setMeshVisible(cm, true);
                        }
                    } else {
                        if (cm.visible) {
                            setMeshVisible(cm, false);
                        }
                    }
                    uploadMeshToGPU(cm);
                }
            }
        }
    }


    protected void uploadMeshToGPU(Mesh mesh) {
        if (mesh.gpuStatus != GPUStatus.UNSENT || mesh.buffer == null || mesh.verticesPerPolygon == -1) {
            return;
        }
        boolean sent = false;
        GPUMemoryManager mem = null;
        var memArr = memMap.get(mesh.pass);
        if (memArr != null)
            for (int i = 0; i < memArr.size(); i++) {
                mem = memArr.get(i);
                sent = mem.uploadMesh(mesh);
                if (sent)
                    break;
            }
        if (!sent) {
            try {
                mem = initMemoryManager(mesh.pass, mesh.drawMode, mesh.verticesPerPolygon);
            } catch (Exception e) {
                ChatUtil.showNeoChatMessage("Could not allocate memory buffer: " + e.getMessage(), ChatUtil.MessageVerbosity.ERROR);
                e.printStackTrace();
                Neodymium.renderer.destroyPending = true;
                return;
            }
            mem.uploadMesh(mesh);
        }
        NeoRegion region = getRegionContaining(mesh.x, mesh.z);
        NeoRegion.RenderData renderData = region.getRenderData(mem);
        renderData.getSentMeshes().add(mesh);
        renderData.markDirty(); // Mark region for re-sorting when mesh is added
        mesh.containingRegion = region;
    }

    protected void setMeshVisible(Mesh mesh, boolean visible) {
        if (mesh == null) return;

        if (mesh.visible != visible) {
            mesh.visible = visible;
        }
    }

    public void removeMesh(Mesh mesh) {
        if (mesh == null) return;

        var mem = mesh.attachedManager;
        if (mem != null) {
            mesh.attachedManager.deleteMesh(mesh);
            if (mesh.containingRegion != null) {
                mesh.containingRegion.getRenderData(mem).getSentMeshes().remove(mesh);
            }
        }
        setMeshVisible(mesh, false);
    }

    public List<String> getDebugText(boolean statusCommand) {
        List<String> text = new ArrayList<>();
        text.add(
                (!rendererActive ? EnumChatFormatting.RED + "(OFF) " : "")
                        + (statusCommand ? EnumChatFormatting.LIGHT_PURPLE : "")
                        + "Neodymium " + VERSION
        );
        text.add("GPU: " + GLCaps.renderer);
        text.add("GL " + GLCaps.version + " (" + GLCaps.describe() + ")");
        text.addAll(Arrays.asList(
                "Meshes: " + ChunkMesh.instances.get() + " (" + ChunkMesh.usedRAM.get() / 1024 / 1024 + "MB)",
                "Rendered: " + renderedMeshesRender + " (" + renderedPolygonsRender / 1000 + "KQ)"
        ));
        if (Compat.isOptiFineShadersEnabled()) {
            text.add("Shadow Rendered: " + renderedMeshesShadow + " (" + renderedPolygonsShadow / 1000 + "KQ)");
        }
        text.add("VRAM buffers:");
        for (int i = 0; i < mems.size(); i++) {
            var mem = mems.get(i);
            text.addAll(mem.debugText());
        }
        text.addAll(LodManager.debugText());
        if (rendererSpeedup > 0) {
            text.add(EnumChatFormatting.YELLOW + "(!) Renderer speedup active (LOD turbo)");
        }
        if (hasIncompatibilities) {
            text.add(EnumChatFormatting.YELLOW + "(!) Incompatibilities");
            if (!statusCommand) {
                text.add(EnumChatFormatting.YELLOW + "Type '/neodymium status'");
            }
        }
        return text;
    }

    private int getShaderProgram(int pass) {
        return ((forceRenderFog || isFogEnabled()) ? shaderProgramsFog : shaderProgramsNoFog)[pass];
    }

    private boolean isFogEnabled() {
        switch (Config.renderFog) {
            case TRUE:
                return true;
            case FALSE:
                return false;
            default:
                return fogEnabled;
        }
    }

    private boolean shouldRenderInWorld(World world) {
        return world != null;
    }

    private static boolean isWireframeEnabled() {
        return Config.wireframe && CheatHelper.canCheat();
    }

    public static enum WorldRendererChange {
        VISIBLE, INVISIBLE, DELETED
    }
}
