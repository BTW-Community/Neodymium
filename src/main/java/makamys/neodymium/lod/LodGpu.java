package makamys.neodymium.lod;

import makamys.neodymium.config.Config;
import makamys.neodymium.util.GLCaps;
import makamys.neodymium.util.IndirectCommands;
import makamys.neodymium.util.StagingUpload;
import makamys.neodymium.util.Util;
import net.minecraft.src.Minecraft;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.GL_TEXTURE0;
import static org.lwjgl.opengl.GL13.glActiveTexture;
import static org.lwjgl.opengl.GL14.glMultiDrawArrays;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL33.GL_TIME_ELAPSED;

public final class LodGpu {
    public static final int MASK_SIZE = 256;
    /** Fixed-size pages: a single growing buffer stalls the driver for hundreds of ms when it reallocates. */
    private static final int PAGE_VERTICES = 2 << 20;           // 48 MB
    private int maxPages = 4;
    private boolean outOfMemory;

    /** Reusing a range the GPU may still draw from makes the driver wait. */
    private static final int REUSE_DELAY_FRAMES = 3;
    private final ArrayDeque<long[]> pendingFree = new ArrayDeque<>(); // {frame, page, start, n}
    private long frame;

    private int program;
    private int uModelView, uProj, uRenderOffset, uFogColor, uFogStartEnd, uFogMode, uFogDensity, uSkyLight,
            uMask, uAnchorChunk, uCamChunk, uFogEnabled, uAtlas, uIcons, uRealFar;

    private int iconTex;
    private int iconTexVersion = -1;

    private static final class Page {
        int vao, vbo;
        int used;   // in vertices
        final TreeMap<Integer, Integer> free = new TreeMap<>();
        /** No free range is longer than this (so a page without room is skipped without a search). */
        int maxFree = PAGE_VERTICES;
    }

    private final List<Page> pages = new ArrayList<>();

    /** Written in turn: a changed mask never goes into a texture that queued frames still sample. */
    private final int[] maskTexs = new int[3];
    private int maskCurrent;
    final byte[] mask = new byte[MASK_SIZE * MASK_SIZE];
    boolean maskDirty = true;
    private final ByteBuffer maskBuf = BufferUtils.createByteBuffer(MASK_SIZE * MASK_SIZE);

    private ByteBuffer staging = BufferUtils.createByteBuffer(256 * 1024);
    private IntBuffer firsts = BufferUtils.createIntBuffer(4096);
    private IntBuffer counts = BufferUtils.createIntBuffer(4096);
    private final IndirectCommands indirect = new IndirectCommands();
    private int[] pageStart = new int[0], pagePos = new int[0];
    private final FloatBuffer projBuf = BufferUtils.createFloatBuffer(16);
    private final FloatBuffer lightBuf = BufferUtils.createFloatBuffer(48);
    private int uWaterK, uIceWater;
    private final float[] iceWater = new float[3];

    // Read a frame late, so they never stall.
    private final int[] queries = new int[2];
    private final boolean[] queryIssued = new boolean[2];
    private int queryIndex;
    private boolean timerSupported;
    public double gpuMicros;

    public boolean init() {
        program = compile();
        if (program == 0)
            return false;
        uModelView = glGetUniformLocation(program, "modelView");
        uProj = glGetUniformLocation(program, "proj");
        uRenderOffset = glGetUniformLocation(program, "renderOffset");
        uFogColor = glGetUniformLocation(program, "fogColor");
        uFogStartEnd = glGetUniformLocation(program, "fogStartEnd");
        uFogMode = glGetUniformLocation(program, "fogMode");
        uFogDensity = glGetUniformLocation(program, "fogDensity");
        uFogEnabled = glGetUniformLocation(program, "fogEnabled");
        uSkyLight = glGetUniformLocation(program, "skyLight");
        uWaterK = glGetUniformLocation(program, "waterTransmission");
        uIceWater = glGetUniformLocation(program, "iceWater");
        uMask = glGetUniformLocation(program, "mask");
        uAnchorChunk = glGetUniformLocation(program, "anchorChunk");
        uCamChunk = glGetUniformLocation(program, "camChunk");
        uRealFar = glGetUniformLocation(program, "realFar");
        uAtlas = glGetUniformLocation(program, "atlas");
        uIcons = glGetUniformLocation(program, "icons");
        iconTex = glGenTextures();

        long pageBytes = (long) PAGE_VERTICES * LodMesher.VERTEX_BYTES;
        long limit = memoryLimitBytes();
        maxPages = (int) Math.max(1, limit / pageBytes);
        outOfMemory = false;
        System.out.println("[Neodymium LOD] GPU memory for LOD terrain: up to " + (long) maxPages * pageBytes / (1 << 20) + " MB ("
                + (Config.lodGpuMemoryMb > 0 ? "configured" : detectedMemoryInfo) + ")");
        if (addPage() == null)
            return false;

        timerSupported = GLContext.getCapabilities().OpenGL33
                || GLContext.getCapabilities().GL_ARB_timer_query;
        if (timerSupported) {
            queries[0] = glGenQueries();
            queries[1] = glGenQueries();
        }

        int prev = glGetInteger(GL_TEXTURE_BINDING_2D);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        for (int i = 0; i < maskTexs.length; i++) {
            maskTexs[i] = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, maskTexs[i]);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, MASK_SIZE, MASK_SIZE, 0, GL_RED, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        }
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glBindTexture(GL_TEXTURE_2D, prev);
        maskCurrent = 0;
        maskDirty = true;
        return true;
    }

    private static final long AUTO_MIN_BYTES = 192L << 20, AUTO_MAX_BYTES = 3L << 30, FALLBACK_BYTES = 512L << 20;
    private static final double AUTO_SHARE = 0.3;
    private static String detectedMemoryInfo = "";

    private static long memoryLimitBytes() {
        if (Config.lodGpuMemoryMb > 0)
            return (long) Config.lodGpuMemoryMb << 20;
        long kb = 0;
        try {
            if (GLContext.getCapabilities().GL_NVX_gpu_memory_info) {
                kb = glGetInteger(0x9048); // GPU_MEMORY_INFO_TOTAL_AVAILABLE_MEMORY_NVX
                detectedMemoryInfo = "30% of " + kb / 1024 + " MB";
            } else if (GLContext.getCapabilities().GL_ATI_meminfo) {
                IntBuffer info = BufferUtils.createIntBuffer(16);
                glGetInteger(0x87FB, info); // VBO_FREE_MEMORY_ATI: total free, largest block, ... (KB)
                kb = info.get(0);
                detectedMemoryInfo = "30% of " + kb / 1024 + " MB free";
            }
        } catch (Throwable ignored) {
        }
        while (glGetError() != GL_NO_ERROR) ; // an unsupported query must not show up as someone else's error
        if (kb <= 0) {
            detectedMemoryInfo = "GPU memory unknown";
            return FALLBACK_BYTES;
        }
        return Math.max(AUTO_MIN_BYTES, Math.min(AUTO_MAX_BYTES, (long) (kb * 1024L * AUTO_SHARE)));
    }

    private Page addPage() {
        if (outOfMemory)
            return null;
        LodProf.count(LodProf.C_LOD_PAGES, 1);
        Page p = new Page();
        p.vbo = glGenBuffers();
        while (glGetError() != GL_NO_ERROR) ; // only this allocation's error counts below
        glBindBuffer(GL_ARRAY_BUFFER, p.vbo);
        // Only GPU copies write it: video memory, not memory the CPU can map (see GLCaps).
        if (GLCaps.bufferStorage)
            GLCaps.storage(GL_ARRAY_BUFFER, (long) PAGE_VERTICES * LodMesher.VERTEX_BYTES, StagingUpload.targetStorageFlags());
        else
            glBufferData(GL_ARRAY_BUFFER, (long) PAGE_VERTICES * LodMesher.VERTEX_BYTES, GL_STATIC_DRAW);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
        if (glGetError() == GL_OUT_OF_MEMORY) {
            glDeleteBuffers(p.vbo);
            outOfMemory = true;
            maxPages = pages.size();
            System.out.println("[Neodymium LOD] The GPU is out of memory: LOD storage stays at " + pages.size() * (PAGE_VERTICES
                    * (long) LodMesher.VERTEX_BYTES >> 20) + " MB. Lower the LOD distance or detail.");
            return null;
        }
        p.free.put(0, PAGE_VERTICES);
        p.vao = glGenVertexArrays();
        setupVao(p);
        pages.add(p);
        return p;
    }

    private static void setupVao(Page p) {
        glBindVertexArray(p.vao);
        glBindBuffer(GL_ARRAY_BUFFER, p.vbo);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, false, LodMesher.VERTEX_BYTES, 0);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 4, GL_UNSIGNED_BYTE, true, LodMesher.VERTEX_BYTES, 12);
        glEnableVertexAttribArray(2);
        glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, LodMesher.VERTEX_BYTES, 16);
        glEnableVertexAttribArray(3);
        glVertexAttribIPointer(3, 1, GL_UNSIGNED_INT, LodMesher.VERTEX_BYTES, 20);
        glBindVertexArray(0);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
    }

    private static int compile() {
        int vs = shader(GL_VERTEX_SHADER, Util.readFile("shaders/lod.vert"));
        int fs = shader(GL_FRAGMENT_SHADER, Util.readFile("shaders/lod.frag"));
        if (vs == 0 || fs == 0)
            return 0;
        int p = glCreateProgram();
        glAttachShader(p, vs);
        glAttachShader(p, fs);
        glBindAttribLocation(p, 0, "aPos");
        glBindAttribLocation(p, 1, "aColor");
        glBindAttribLocation(p, 2, "aAux");
        glBindAttribLocation(p, 3, "aInfo");
        glLinkProgram(p);
        glDeleteShader(vs);
        glDeleteShader(fs);
        if (glGetProgrami(p, GL_LINK_STATUS) == 0) {
            System.out.println("[Neodymium LOD] Error linking shader: " + glGetProgramInfoLog(p, 1024));
            glDeleteProgram(p);
            return 0;
        }
        return p;
    }

    private static int shader(int type, String src) {
        int s = glCreateShader(type);
        glShaderSource(s, src);
        glCompileShader(s);
        if (glGetShaderi(s, GL_COMPILE_STATUS) == 0) {
            System.out.println("[Neodymium LOD] Error compiling shader: " + glGetShaderInfoLog(s, 1024));
            glDeleteShader(s);
            return 0;
        }
        return s;
    }

    public void destroy() {
        StagingUpload.flush(); // never copy into a deleted (and maybe reused) buffer name
        if (program != 0)
            glDeleteProgram(program);
        for (Page p : pages) {
            glDeleteVertexArrays(p.vao);
            glDeleteBuffers(p.vbo);
        }
        pages.clear();
        pendingFree.clear();
        indirect.destroy();
        for (int i = 0; i < maskTexs.length; i++) {
            if (maskTexs[i] != 0)
                glDeleteTextures(maskTexs[i]);
            maskTexs[i] = 0;
        }
        if (iconTex != 0)
            glDeleteTextures(iconTex);
        iconTex = 0;
        iconTexVersion = -1;
        if (timerSupported) {
            glDeleteQueries(queries[0]);
            glDeleteQueries(queries[1]);
        }
        program = 0;
    }

    public long usedBytes() {
        long n = 0;
        for (Page p : pages)
            n += p.used;
        return n * LodMesher.VERTEX_BYTES;
    }

    public long maxBytes() {
        return (long) maxPages * PAGE_VERTICES * LodMesher.VERTEX_BYTES;
    }

    public long capacityBytes() {
        return (long) pages.size() * PAGE_VERTICES * LodMesher.VERTEX_BYTES;
    }

    public boolean upload(LodTile t, LodMesher.Result r) {
        release(t);
        t.meshMinY = r.minY;
        t.meshMaxY = r.maxY;
        if (r.vertexCount == 0) {
            t.gpuFirstVertex = Integer.MAX_VALUE; // "has a mesh", but nothing to draw
            t.gpuVertexCount = 0;
            return true;
        }
        int first = allocate(t, r.vertexCount);
        if (first < 0)
            return false;
        if (staging.capacity() < r.data.length)
            staging = BufferUtils.createByteBuffer(Integer.highestOneBit(r.data.length) << 1);
        staging.clear();
        staging.put(r.data);
        staging.flip();
        StagingUpload.upload(pages.get(t.gpuPage).vbo, (long) first * LodMesher.VERTEX_BYTES, staging);
        LodProf.count(LodProf.C_LOD_UPLOAD, r.data.length);
        t.gpuFirstVertex = first;
        t.gpuVertexCount = r.vertexCount;
        return true;
    }

    public void release(LodTile t) {
        if (t.gpuFirstVertex >= 0 && t.gpuFirstVertex != Integer.MAX_VALUE && t.gpuVertexCount > 0
                && t.gpuPage < pages.size())
            pendingFree.add(new long[]{frame, t.gpuPage, t.gpuFirstVertex, t.gpuVertexCount});
        t.gpuFirstVertex = -1;
        t.gpuVertexCount = 0;
    }

    public void nextFrame() {
        frame++;
        long[] e;
        while ((e = pendingFree.peek()) != null && frame - e[0] >= REUSE_DELAY_FRAMES) {
            pendingFree.poll();
            if (e[1] < pages.size())
                freeRange(pages.get((int) e[1]), (int) e[2], (int) e[3]);
        }
    }

    private int allocate(LodTile t, int n) {
        if (n > PAGE_VERTICES)
            return -1;
        for (int i = 0; i <= pages.size(); i++) {
            if (i == pages.size()) {
                if (pages.size() >= maxPages || addPage() == null)
                    return -1;
            }
            Page p = pages.get(i);
            if (PAGE_VERTICES - p.used < n || p.maxFree < n)
                continue;
            int longest = 0;
            for (Map.Entry<Integer, Integer> e : p.free.entrySet()) {
                longest = Math.max(longest, e.getValue());
                if (e.getValue() >= n) {
                    int start = e.getKey(), len = e.getValue();
                    p.free.remove(start);
                    if (len > n)
                        p.free.put(start + n, len - n);
                    p.used += n;
                    t.gpuPage = i;
                    return start;
                }
            }
            p.maxFree = longest;
        }
        return -1;
    }

    private static void freeRange(Page p, int start, int n) {
        p.used -= n;
        TreeMap<Integer, Integer> free = p.free;
        Map.Entry<Integer, Integer> lower = free.floorEntry(start);
        if (lower != null && lower.getKey() + lower.getValue() == start) {
            start = lower.getKey();
            n += lower.getValue();
            free.remove(lower.getKey());
        }
        Integer nextLen = free.get(start + n);
        if (nextLen != null) {
            free.remove(start + n);
            n += nextLen;
        }
        free.put(start, n);
        p.maxFree = Math.max(p.maxFree, n);
    }

    private void updateIconTable() {
        int v = LodColors.version;
        if (v == iconTexVersion)
            return;
        float[][] d = LodColors.iconData();
        if (d == null)
            return;
        int n = d[0].length / 4;
        FloatBuffer fb = BufferUtils.createFloatBuffer(n * 4 * 3);
        fb.put(d[0]).put(d[1]).put(d[2]);
        fb.flip();
        glActiveTexture(GL_TEXTURE0 + 6);
        glBindTexture(GL_TEXTURE_2D, iconTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, n, 3, 0, GL_RGBA, GL_FLOAT, fb);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0);
        iconTexVersion = v;
    }

    public FloatBuffer lodProjection(FloatBuffer gameProj, float near, float far) {
        projBuf.clear();
        for (int i = 0; i < 16; i++)
            projBuf.put(i, gameProj.get(i));
        projBuf.put(10, -(far + near) / (far - near));
        projBuf.put(14, -2f * far * near / (far - near));
        projBuf.position(0);
        projBuf.limit(16);
        return projBuf;
    }

    public void draw(int[] slots, int nSlots, int[] slotPage, int[] slotFirst, int[] slotCount, FloatBuffer modelView,
                     FloatBuffer proj, float offX, float offY, float offZ,
                     float[] fogColor, float fogStart, float fogEnd, int fogMode, float fogDensity, boolean fogEnabled,
                     int[] skyLightmap, int anchorChunkX, int anchorChunkZ, int camChunkX, int camChunkZ, float realFar) {
        int n = nSlots;
        if (n == 0) {
            StagingUpload.flush();
            return;
        }
        if (firsts.capacity() < n) {
            firsts = BufferUtils.createIntBuffer(Integer.highestOneBit(n) << 1);
            counts = BufferUtils.createIntBuffer(firsts.capacity());
        }

        // All queries first: after the uploads are issued, each one would wait for the driver to finish them.
        boolean cull = glIsEnabled(GL_CULL_FACE);
        boolean blend = glIsEnabled(GL_BLEND);
        boolean alphaTest = glIsEnabled(GL_ALPHA_TEST);
        boolean depthTest = glIsEnabled(GL_DEPTH_TEST);
        int prevProgram = glGetInteger(GL_CURRENT_PROGRAM);
        glActiveTexture(GL_TEXTURE0);
        int prevAtlas = glGetInteger(GL_TEXTURE_BINDING_2D);
        int q = queryIndex;
        // Only for the F3 screen: timer queries make some drivers drain the GPU, and asking for the result flushes.
        boolean timed = timerSupported && (LodProf.ENABLED || Minecraft.getMinecraft().gameSettings.debugScreenState != 0);
        if (timed && queryIssued[q] && glGetQueryObjecti(queries[q], GL_QUERY_RESULT_AVAILABLE) != 0) {
            long ns = GL33.glGetQueryObjecti64(queries[q], GL_QUERY_RESULT);
            gpuMicros = gpuMicros == 0 ? ns / 1000.0 : gpuMicros * 0.95 + ns / 1000.0 * 0.05;
            queryIssued[q] = false;
        }

        int np = pages.size();
        if (pageStart.length < np + 1)
            pageStart = new int[np + 1];
        Arrays.fill(pageStart, 0, np + 1, 0);
        for (int k = 0; k < nSlots; k++) {
            int p = slotPage[slots[k]];
            if (p < np)
                pageStart[p + 1]++;
        }
        for (int pi = 0; pi < np; pi++)
            pageStart[pi + 1] += pageStart[pi];
        firsts.clear();
        counts.clear();
        if (pagePos.length < np)
            pagePos = new int[np];
        System.arraycopy(pageStart, 0, pagePos, 0, np);
        for (int k = 0; k < nSlots; k++) {
            int s = slots[k], p = slotPage[s];
            if (p < np) {
                int at = pagePos[p]++;
                firsts.put(at, slotFirst[s]);
                counts.put(at, slotCount[s]);
            }
        }
        boolean useIndirect = GLCaps.indirectDraw;
        if (useIndirect) {
            firsts.limit(pageStart[np]).position(0);
            counts.limit(pageStart[np]).position(0);
            indirect.begin();
            indirect.append(firsts, counts);
            indirect.upload();
            firsts.limit(firsts.capacity()).position(0);
            counts.limit(counts.capacity()).position(0);
        }
        StagingUpload.flush();

        glClear(GL_DEPTH_BUFFER_BIT);
        glEnable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glDisable(GL_ALPHA_TEST);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);

        glUseProgram(program);
        glUniformMatrix4(uModelView, false, modelView);
        glUniformMatrix4(uProj, false, proj);
        glUniform3f(uRenderOffset, offX, offY, offZ);
        glUniform4f(uFogColor, fogColor[0], fogColor[1], fogColor[2], 1f);
        glUniform2f(uFogStartEnd, fogStart, fogEnd);
        glUniform1i(uFogMode, fogMode);
        glUniform1f(uFogDensity, fogDensity);
        glUniform1i(uFogEnabled, fogEnabled ? 1 : 0);
        lightBuf.clear();
        for (int l = 0; l < 16; l++) {
            int c = skyLightmap[l];
            lightBuf.put(((c >> 16) & 255) / 255f).put(((c >> 8) & 255) / 255f).put((c & 255) / 255f);
        }
        lightBuf.flip();
        glUniform3(uSkyLight, lightBuf);
        glUniform1f(uWaterK, LodColors.waterTransmission());
        LodColors.underIceWater(iceWater);
        int top = skyLightmap[15];
        glUniform3f(uIceWater, iceWater[0] * ((top >> 16) & 255) / 255f, iceWater[1] * ((top >> 8) & 255) / 255f,
                iceWater[2] * (top & 255) / 255f);
        glUniform1i(uMask, 7);
        glUniform2i(uAnchorChunk, anchorChunkX, anchorChunkZ);
        glUniform2i(uCamChunk, camChunkX, camChunkZ);
        glUniform1f(uRealFar, realFar);

        glActiveTexture(GL_TEXTURE0 + 7);
        if (maskDirty) {
            maskCurrent = (maskCurrent + 1) % maskTexs.length;
            glBindTexture(GL_TEXTURE_2D, maskTexs[maskCurrent]);
            maskBuf.clear();
            maskBuf.put(mask);
            maskBuf.flip();
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, MASK_SIZE, MASK_SIZE, GL_RED, GL_UNSIGNED_BYTE, maskBuf);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            maskDirty = false;
        } else {
            glBindTexture(GL_TEXTURE_2D, maskTexs[maskCurrent]);
        }

        if (timed && !queryIssued[q])
            glBeginQuery(GL_TIME_ELAPSED, queries[q]);
        updateIconTable();
        glUniform1i(uAtlas, 0);
        glUniform1i(uIcons, 6);
        glActiveTexture(GL_TEXTURE0 + 6);
        glBindTexture(GL_TEXTURE_2D, iconTex);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, LodColors.atlasTexture());

        useIndirect = useIndirect && indirect.bind();
        for (int pi = 0; pi < np; pi++) {
            int from = pageStart[pi], to = pageStart[pi + 1];
            if (from == to)
                continue;
            glBindVertexArray(pages.get(pi).vao);
            if (useIndirect) {
                indirect.draw(GL_TRIANGLES, from, to - from);
            } else {
                firsts.limit(to).position(from);
                counts.limit(to).position(from);
                glMultiDrawArrays(GL_TRIANGLES, firsts, counts);
                firsts.limit(firsts.capacity());
                counts.limit(counts.capacity());
            }
        }
        glBindVertexArray(0);
        if (useIndirect)
            indirect.unbind();
        if (timed && !queryIssued[q]) {
            glEndQuery(GL_TIME_ELAPSED);
            queryIssued[q] = true;
        }
        queryIndex ^= 1;

        glActiveTexture(GL_TEXTURE0 + 7);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0 + 6);
        glBindTexture(GL_TEXTURE_2D, 0);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, prevAtlas);
        glUseProgram(prevProgram);

        glClear(GL_DEPTH_BUFFER_BIT);
        if (!cull) glDisable(GL_CULL_FACE);
        if (blend) glEnable(GL_BLEND);
        if (alphaTest) glEnable(GL_ALPHA_TEST);
        if (!depthTest) glDisable(GL_DEPTH_TEST);
    }
}
