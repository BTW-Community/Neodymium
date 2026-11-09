package makamys.neodymium.lod;

import makamys.neodymium.util.Util;
import org.lwjgl.BufferUtils;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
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

/** GPU resources of the LOD renderer: vertex storage, shader, real-chunk mask. Client (GL) thread only. */
public final class LodGpu {
    public static final int MASK_SIZE = 256;
    /**
     * Vertex storage comes in fixed-size pages, added as needed. (A single buffer that doubles and copies
     * itself stalls the driver for hundreds of ms once it is big.)
     */
    private static final int PAGE_VERTICES = 2 << 20;           // 48 MB
    private static final int MAX_PAGES = 24;                     // ~1.1 GB

    private int program;
    private int uModelView, uProj, uRenderOffset, uFogColor, uFogStartEnd, uFogMode, uFogDensity, uSkyLight,
            uMask, uAnchorChunk, uCamChunk, uFogEnabled, uAtlas, uIcons, uRealFar;

    // Icon table: per texture icon its atlas rectangle and average colors (see LodColors)
    private int iconTex;
    private int iconTexVersion = -1;

    private static final class Page {
        int vao, vbo;
        int used;   // in vertices
        /** Free ranges, start -> length (in vertices). */
        final TreeMap<Integer, Integer> free = new TreeMap<>();
    }

    private final List<Page> pages = new ArrayList<>();

    private int maskTex;
    final byte[] mask = new byte[MASK_SIZE * MASK_SIZE];
    boolean maskDirty = true;
    private final ByteBuffer maskBuf = BufferUtils.createByteBuffer(MASK_SIZE * MASK_SIZE);

    private ByteBuffer staging = BufferUtils.createByteBuffer(256 * 1024);
    private IntBuffer firsts = BufferUtils.createIntBuffer(4096);
    private IntBuffer counts = BufferUtils.createIntBuffer(4096);
    private int[] pageStart = new int[0], pagePos = new int[0];
    private final FloatBuffer projBuf = BufferUtils.createFloatBuffer(16);

    // GPU timing of the LOD pass (ping-pong queries, read a frame late so they never stall)
    private final int[] queries = new int[2];
    private final boolean[] queryIssued = new boolean[2];
    private int queryIndex;
    private boolean timerSupported;
    /** Exponential moving average of the LOD pass GPU time, in microseconds. */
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
        uMask = glGetUniformLocation(program, "mask");
        uAnchorChunk = glGetUniformLocation(program, "anchorChunk");
        uCamChunk = glGetUniformLocation(program, "camChunk");
        uRealFar = glGetUniformLocation(program, "realFar");
        uAtlas = glGetUniformLocation(program, "atlas");
        uIcons = glGetUniformLocation(program, "icons");
        iconTex = glGenTextures();

        addPage();

        timerSupported = org.lwjgl.opengl.GLContext.getCapabilities().OpenGL33
                || org.lwjgl.opengl.GLContext.getCapabilities().GL_ARB_timer_query;
        if (timerSupported) {
            queries[0] = glGenQueries();
            queries[1] = glGenQueries();
        }

        maskTex = glGenTextures();
        int prev = glGetInteger(GL_TEXTURE_BINDING_2D);
        glBindTexture(GL_TEXTURE_2D, maskTex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_REPEAT);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_REPEAT);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, MASK_SIZE, MASK_SIZE, 0, GL_RED, GL_UNSIGNED_BYTE, (ByteBuffer) null);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glBindTexture(GL_TEXTURE_2D, prev);
        maskDirty = true;
        return true;
    }

    private Page addPage() {
        LodProf.count(LodProf.C_LOD_PAGES, 1);
        Page p = new Page();
        p.vbo = glGenBuffers();
        glBindBuffer(GL_ARRAY_BUFFER, p.vbo);
        glBufferData(GL_ARRAY_BUFFER, (long) PAGE_VERTICES * LodMesher.VERTEX_BYTES, GL_DYNAMIC_DRAW);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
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
        if (program != 0)
            glDeleteProgram(program);
        for (Page p : pages) {
            glDeleteVertexArrays(p.vao);
            glDeleteBuffers(p.vbo);
        }
        pages.clear();
        if (maskTex != 0)
            glDeleteTextures(maskTex);
        if (iconTex != 0)
            glDeleteTextures(iconTex);
        iconTex = 0;
        iconTexVersion = -1;
        if (timerSupported) {
            glDeleteQueries(queries[0]);
            glDeleteQueries(queries[1]);
        }
        program = maskTex = 0;
    }

    public long usedBytes() {
        long n = 0;
        for (Page p : pages)
            n += p.used;
        return n * LodMesher.VERTEX_BYTES;
    }

    public long capacityBytes() {
        return (long) pages.size() * PAGE_VERTICES * LodMesher.VERTEX_BYTES;
    }

    /** Uploads a built mesh for a tile, replacing its previous mesh. */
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
        glBindBuffer(GL_ARRAY_BUFFER, pages.get(t.gpuPage).vbo);
        glBufferSubData(GL_ARRAY_BUFFER, (long) first * LodMesher.VERTEX_BYTES, staging);
        LodProf.count(LodProf.C_LOD_UPLOAD, r.data.length);
        glBindBuffer(GL_ARRAY_BUFFER, 0);
        t.gpuFirstVertex = first;
        t.gpuVertexCount = r.vertexCount;
        return true;
    }

    /** Frees a tile's GPU storage. */
    public void release(LodTile t) {
        if (t.gpuFirstVertex >= 0 && t.gpuFirstVertex != Integer.MAX_VALUE && t.gpuVertexCount > 0
                && t.gpuPage < pages.size())
            freeRange(pages.get(t.gpuPage), t.gpuFirstVertex, t.gpuVertexCount);
        t.gpuFirstVertex = -1;
        t.gpuVertexCount = 0;
    }

    /** Allocates {@code n} vertices for a tile (sets its page), or returns -1 if the storage is full. */
    private int allocate(LodTile t, int n) {
        if (n > PAGE_VERTICES)
            return -1;
        for (int i = 0; i <= pages.size(); i++) {
            if (i == pages.size()) {
                if (pages.size() >= MAX_PAGES)
                    return -1;
                addPage();
            }
            Page p = pages.get(i);
            if (PAGE_VERTICES - p.used < n)
                continue;
            for (Map.Entry<Integer, Integer> e : p.free.entrySet()) {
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
    }

    /** Uploads the icon table (3 rows of RGBA32F: rect, effective average, opaque average) when it changed. */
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

    /** Builds the LOD projection: same FOV/aspect as the game's, but with its own near/far planes. */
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

    public void draw(List<LodTile> tiles, FloatBuffer modelView, FloatBuffer proj, float offX, float offY, float offZ,
                     float[] fogColor, float fogStart, float fogEnd, int fogMode, float fogDensity, boolean fogEnabled,
                     int skyLightRgb, int anchorChunkX, int anchorChunkZ, int camChunkX, int camChunkZ, float realFar) {
        int n = 0;
        for (LodTile t : tiles)
            if (t.gpuVertexCount > 0)
                n++;
        if (n == 0)
            return;
        if (firsts.capacity() < n) {
            firsts = BufferUtils.createIntBuffer(Integer.highestOneBit(n) << 1);
            counts = BufferUtils.createIntBuffer(firsts.capacity());
        }

        boolean cull = glIsEnabled(GL_CULL_FACE);
        boolean blend = glIsEnabled(GL_BLEND);
        boolean alphaTest = glIsEnabled(GL_ALPHA_TEST);
        boolean depthTest = glIsEnabled(GL_DEPTH_TEST);
        int prevProgram = glGetInteger(GL_CURRENT_PROGRAM);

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
        glUniform3f(uSkyLight, ((skyLightRgb >> 16) & 255) / 255f, ((skyLightRgb >> 8) & 255) / 255f, (skyLightRgb & 255) / 255f);
        glUniform1i(uMask, 7);
        glUniform2i(uAnchorChunk, anchorChunkX, anchorChunkZ);
        glUniform2i(uCamChunk, camChunkX, camChunkZ);
        glUniform1f(uRealFar, realFar);

        glActiveTexture(GL_TEXTURE0 + 7);
        glBindTexture(GL_TEXTURE_2D, maskTex);
        if (maskDirty) {
            maskBuf.clear();
            maskBuf.put(mask);
            maskBuf.flip();
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, MASK_SIZE, MASK_SIZE, GL_RED, GL_UNSIGNED_BYTE, maskBuf);
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            maskDirty = false;
        }

        int q = queryIndex;
        if (timerSupported) {
            if (queryIssued[q] && glGetQueryObjecti(queries[q], GL_QUERY_RESULT_AVAILABLE) != 0) {
                long ns = org.lwjgl.opengl.GL33.glGetQueryObjecti64(queries[q], GL_QUERY_RESULT);
                gpuMicros = gpuMicros == 0 ? ns / 1000.0 : gpuMicros * 0.95 + ns / 1000.0 * 0.05;
                queryIssued[q] = false;
            }
            if (!queryIssued[q])
                glBeginQuery(GL_TIME_ELAPSED, queries[q]);
        }
        updateIconTable();
        glUniform1i(uAtlas, 0);
        glUniform1i(uIcons, 6);
        glActiveTexture(GL_TEXTURE0 + 6);
        glBindTexture(GL_TEXTURE_2D, iconTex);
        glActiveTexture(GL_TEXTURE0);
        int prevAtlas = glGetInteger(GL_TEXTURE_BINDING_2D);
        glBindTexture(GL_TEXTURE_2D, LodColors.atlasTexture());

        // One pass: the draws of each page are laid out contiguously (counting sort by page).
        int np = pages.size();
        if (pageStart.length < np + 1)
            pageStart = new int[np + 1];
        java.util.Arrays.fill(pageStart, 0, np + 1, 0);
        for (LodTile t : tiles)
            if (t.gpuVertexCount > 0 && t.gpuPage < np)
                pageStart[t.gpuPage + 1]++;
        for (int pi = 0; pi < np; pi++)
            pageStart[pi + 1] += pageStart[pi];
        firsts.clear();
        counts.clear();
        if (pagePos.length < np)
            pagePos = new int[np];
        System.arraycopy(pageStart, 0, pagePos, 0, np);
        for (LodTile t : tiles) {
            if (t.gpuVertexCount > 0 && t.gpuPage < np) {
                int at = pagePos[t.gpuPage]++;
                firsts.put(at, t.gpuFirstVertex);
                counts.put(at, t.gpuVertexCount);
            }
        }
        for (int pi = 0; pi < np; pi++) {
            int from = pageStart[pi], to = pageStart[pi + 1];
            if (from == to)
                continue;
            firsts.limit(to).position(from);
            counts.limit(to).position(from);
            glBindVertexArray(pages.get(pi).vao);
            glMultiDrawArrays(GL_TRIANGLES, firsts, counts);
            firsts.limit(firsts.capacity());
            counts.limit(counts.capacity());
        }
        glBindVertexArray(0);
        if (timerSupported && !queryIssued[q]) {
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
