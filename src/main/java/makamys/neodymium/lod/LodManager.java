package makamys.neodymium.lod;

import makamys.neodymium.config.Config;
import makamys.neodymium.util.FrustumHelper;
import net.minecraft.src.*;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.util.vector.Matrix4f;

import java.io.DataInputStream;
import java.io.File;
import java.nio.FloatBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static makamys.neodymium.lod.LodMath.*;

// Distant terrain: chunk columns are sampled (client chunks, saved chunks, generator) into a pyramid of
// 16x16-cell tiles cached on disk. A quadtree of tiles around the camera is meshed off-thread and drawn
// before the real terrain, which masks it out where real chunks are drawn.
public final class LodManager {
    private static LodManager instance;
    private static final boolean DEBUG_NO_DRAW = Boolean.getBoolean("neodymium.lod.debugNoDraw");
    private static final AtomicInteger EPOCHS = new AtomicInteger();

    private static final long SELECT_INTERVAL_MS = 400;
    private static final long REGION_EVICT_MS = 20_000;
    private static final long SAVE_INTERVAL_MS = 20_000;
    private static final int MAX_IO_OUTSTANDING = 256;
    private static final int MAX_GEN_OUTSTANDING = 192;
    private static final int MAX_MESH_OUTSTANDING = 48;
    private static final long MESH_REBUILD_MIN_MS = 750;

    /** Debug "renderer speedup" (F3 + right arrow): LOD loads as fast as it can, at the frame rate's expense. */
    private static volatile boolean turbo;
    /** Turbo frame time aimed for (15 fps): the main thread fills it with LOD work, the background threads' too. */
    private static final long TURBO_FRAME_NS = 66_666_666L, TURBO_UPLOAD_NS = 20_000_000L;
    private static final int TURBO_UPLOAD_MAX_BYTES = 32 << 20;

    private final World world;
    private final int dimension;
    private final int epoch;
    private final File cacheDir;  // null = no disk cache
    private File worldCacheDir;
    private boolean discard;
    private final File saveDir;   // null = no world save access (multiplayer)
    private final LodSavedChunks savedChunks;
    private final boolean canGenerate;

    final LodStore store;
    private final LodGpu gpu = new LodGpu();
    private boolean gpuReady, gpuFailed;

    private final ThreadPoolExecutor ioExec;
    private final ThreadPoolExecutor meshExec;
    private final ThreadLocal<LodMesher> meshers = ThreadLocal.withInitial(LodMesher::new);
    private final ConcurrentLinkedQueue<Runnable> mainQueue = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<LodMesher.Result> meshResults = new ConcurrentLinkedQueue<>();
    private final AtomicInteger ioOutstanding = new AtomicInteger();
    private final AtomicInteger meshOutstanding = new AtomicInteger();
    private final AtomicLong seq = new AtomicLong();

    /** chunk key -> time requested (ms); negative: unavailable until -time */
    private final HashMap<Long, Long> requested = new HashMap<>();
    private final LinkedHashSet<Long> dirtyClientChunks = new LinkedHashSet<>();

    private List<LodTile> leaves = new ArrayList<>();
    /** The leaves, with parent or children standing in where a leaf has no mesh yet (no holes while moving). */
    private List<LodTile> drawTiles = new ArrayList<>();
    private long lastFogNanos;
    private final FrustumHelper frustum = new FrustumHelper();
    private final Matrix4f mvMat = new Matrix4f(), projMat = new Matrix4f(), mvpMat = new Matrix4f();
    private final float[] fogColor = new float[4];
    private final int[] skyLightmap = new int[16];

    private double camX, camY, camZ;
    private float realFar = Float.MAX_VALUE;
    private double lastSelectX = Double.NaN, lastSelectZ;
    private long lastSelectMs, lastEvictMs, lastSaveMs, lastRequestExpiryMs;
    /** Resumable position of requestData: pass, index and cell of that tile's grid; done when pass > 4. */
    private int reqPass = 5, reqIndex, reqCell;
    private int stallPass = -1, stallIndex;
    private boolean stallResumed;
    private final ArrayDeque<LodStore.Region> saveQueue = new ArrayDeque<>();
    private int anchorX, anchorZ;
    private boolean frameDrawn;
    private float coverage, fogEnd = -1;

    private double statRenderMicros, statTickMicros;
    private int statDrawnTiles, statDrawnVertices;
    private long statSamplesApplied;
    private final int[] statLeavesPerLevel = new int[MAX_LEVEL + 1];

    private LodManager(World world, File cacheDir, File saveDir, boolean canGenerate) {
        this.world = world;
        this.dimension = world.provider.dimensionId;
        this.epoch = EPOCHS.incrementAndGet();
        this.cacheDir = cacheDir;
        this.saveDir = saveDir;
        this.savedChunks = saveDir != null ? new LodSavedChunks(saveDir) : null;
        this.canGenerate = canGenerate;
        this.store = new LodStore(this::loadRegion);
        this.ioExec = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new PriorityBlockingQueue<>(), daemon("Neodymium LOD IO"));
        int meshThreads = meshThreadCount();
        this.meshExec = new ThreadPoolExecutor(meshThreads, meshThreads, 30, TimeUnit.SECONDS, new PriorityBlockingQueue<>(), daemon("Neodymium LOD Mesher"));
        LodGenerator.reset(this, epoch, dimension);
    }

    private static ThreadFactory daemon(String name) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + " #" + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 2);
            return t;
        };
    }

    public static boolean isTurbo() {
        return turbo;
    }

    private static void updateTurbo() {
        makamys.neodymium.renderer.NeoRenderer r = makamys.neodymium.Neodymium.renderer;
        boolean on = r != null && r.rendererSpeedup > 0;
        if (on == turbo)
            return;
        turbo = on;
        LodGenerator.applyWorkerCount();
        LodManager m = instance;
        if (m != null)
            m.applyMeshThreads();
    }

    private static int meshThreadCount() {
        int cores = Runtime.getRuntime().availableProcessors();
        int normal = Math.max(1, Math.min(3, cores / 3));
        return turbo ? Math.max(normal, Math.min(8, cores / 2)) : normal;
    }

    private void applyMeshThreads() {
        int n = meshThreadCount();
        // Core and maximum may never cross, whichever way the size changes.
        if (n > meshExec.getMaximumPoolSize()) {
            meshExec.setMaximumPoolSize(n);
            meshExec.setCorePoolSize(n);
        } else {
            meshExec.setCorePoolSize(n);
            meshExec.setMaximumPoolSize(n);
        }
    }

    private static int maxIoOutstanding() {
        return turbo ? 2048 : MAX_IO_OUTSTANDING;
    }

    /** Enough to keep every generator thread busy until the next frame refills the queue, even at a low frame rate. */
    private static int maxGenOutstanding() {
        return turbo ? Math.max(MAX_GEN_OUTSTANDING, LodGenerator.workerCount() * 128) : MAX_GEN_OUTSTANDING;
    }

    private int maxMeshOutstanding() {
        return turbo ? Math.max(MAX_MESH_OUTSTANDING, meshExec.getCorePoolSize() * 16) : MAX_MESH_OUTSTANDING;
    }

    public static LodManager get() {
        return instance;
    }

    public static boolean isActive() {
        return instance != null && Config.lodEnabled;
    }

    public static void onWorldChanged(World newWorld) {
        if (instance != null) {
            instance.shutdown();
            instance = null;
        }
        if (newWorld == null || !Config.lodEnabled || gpuUnsupported || newWorld.provider == null || newWorld.provider.hasNoSky)
            return;
        Minecraft mc = Minecraft.getMinecraft();
        String key;
        File saveDir = null;
        boolean canGenerate = false;
        IntegratedServer server = mc.getIntegratedServer();
        if (server != null) {
            String folder = sanitize(server.getFolderName());
            key = "sp/" + folder;
            try {
                WorldServer ws = server.worldServerForDimension(newWorld.provider.dimensionId);
                if (ws != null) {
                    // A world recreated under the same name must not show the old world's terrain.
                    key = "sp/" + folder + "-" + Long.toHexString(ws.getSeed());
                    if (Config.lodDiskCache)
                        deleteStaleCaches(new File(mc.mcDataDir, "neodymium-lod" + File.separator + "sp"), folder, key.substring(3));
                }
                if (ws != null && ws.theChunkProviderServer.currentChunkLoader instanceof AnvilChunkLoader)
                    saveDir = ((AnvilChunkLoader) ws.theChunkProviderServer.currentChunkLoader).chunkSaveLocation;
                canGenerate = ws != null;
            } catch (Throwable t) {
                t.printStackTrace();
            }
        } else {
            ServerData sd = mc.currentServerData;
            key = "mp/" + sanitize(sd != null && sd.serverIP != null ? sd.serverIP : "unknown");
        }
        File worldDir = new File(mc.mcDataDir, "neodymium-lod" + File.separator + key);
        File cache = Config.lodDiskCache ? new File(worldDir, "DIM" + newWorld.provider.dimensionId) : null;
        instance = new LodManager(newWorld, cache, saveDir, canGenerate);
        instance.worldCacheDir = worldDir;
    }

    public static void restart() {
        LodManager m = instance;
        Minecraft mc = Minecraft.getMinecraft();
        onWorldChanged(m != null ? m.world : makamys.neodymium.Neodymium.renderer != null ? mc.theWorld : null);
    }

    public static void clearCache() {
        LodManager m = instance;
        File dir;
        if (m != null) {
            dir = m.worldCacheDir;
            m.discard = true;
            onWorldChanged(null);
        } else {
            dir = new File(Minecraft.getMinecraft().mcDataDir, "neodymium-lod");
        }
        if (dir != null)
            deleteInBackground(dir);
        if (m != null)
            onWorldChanged(m.world);
    }

    private static void deleteInBackground(File dir) {
        File parent = dir.getParentFile();
        File[] leftovers = parent != null ? parent.listFiles((d, n) -> n.contains(".deleting-")) : null;
        File gone = new File(parent, dir.getName() + ".deleting-" + Long.toHexString(System.nanoTime()));
        if (!dir.exists())
            gone = null;
        else if (!dir.renameTo(gone)) {
            deleteRecursively(dir);
            gone = null;
        }
        File target = gone;
        Thread t = new Thread(() -> {
            if (target != null)
                deleteRecursively(target);
            if (leftovers != null)
                for (File f : leftovers)
                    deleteRecursively(f);
        }, "Neodymium LOD cache cleanup");
        t.setDaemon(true);
        t.start();
    }

    public static long gpuLimitMb() {
        LodManager m = instance;
        return m != null && m.gpuReady ? m.gpu.maxBytes() >> 20 : 0;
    }

    public static long gpuUsedMb() {
        LodManager m = instance;
        return m != null && m.gpuReady ? m.gpu.capacityBytes() >> 20 : 0;
    }

    private static boolean gpuUnsupported;

    private static void deleteStaleCaches(File spDir, String folder, String current) {
        File[] dirs = spDir.listFiles();
        if (dirs == null)
            return;
        for (File d : dirs) {
            String n = d.getName();
            if (d.isDirectory() && !n.equals(current) && (n.equals(folder) || n.startsWith(folder + "-") && n.length() - folder.length() - 1 <= 16
                    && n.substring(folder.length() + 1).matches("[0-9a-f]+")))
                deleteRecursively(d);
        }
    }

    private static void deleteRecursively(File f) {
        File[] kids = f.listFiles();
        if (kids != null)
            for (File k : kids)
                deleteRecursively(k);
        f.delete();
    }

    private static String sanitize(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    public static void onFrameStart() {
        LodProf.frame();
        updateTurbo();
        LodManager m = instance;
        if (m != null) {
            m.frameDrawn = false;
            if (Config.lodEnabled)
                m.frameWork();
        }
    }

    public static void onClientTickStatic() {
        LodManager m = instance;
        if (m != null && Config.lodEnabled) {
            if (m.gpuFailed) {
                gpuUnsupported = true;
                System.out.println("[Neodymium LOD] LOD terrain is off: its shader or storage can't be set up with this graphics driver (see above).");
                onWorldChanged(null);
                return;
            }
            if (m.colorSignature != 0 && LodColors.isReady() && LodColors.signature() != m.colorSignature) {
                // Resource pack changed: the stored colors are outdated.
                onWorldChanged(m.world);
                return;
            }
            long t0 = System.nanoTime();
            m.tick();
            m.statTickMicros = m.statTickMicros * 0.95 + (System.nanoTime() - t0) / 1000.0 * 0.05;
        }
    }

    public static void markClientChunkDirty(int cx, int cz) {
        if (instance != null)
            instance.dirtyClientChunks.add(chunkKey(cx, cz));
    }

    public static void setChunkMask(int cx, int cz, boolean hasMesh) {
        LodManager m = instance;
        if (m == null)
            return;
        int i = (cz & 255) << 8 | (cx & 255);
        byte v = (byte) (hasMesh ? 255 : 0);
        if (m.gpu.mask[i] != v) {
            m.gpu.mask[i] = v;
            m.gpu.maskDirty = true;
        }
    }

    public static boolean isChunkWithoutData(IBlockAccess access, int x, int z) {
        if (!(access instanceof ChunkCache))
            return false;
        ChunkCache cc = (ChunkCache) access;
        int ix = (x >> 4) - cc.chunkX, iz = (z >> 4) - cc.chunkZ;
        Chunk[][] arr = cc.chunkArray;
        if (arr == null || ix < 0 || ix >= arr.length || iz < 0 || iz >= arr[ix].length)
            return false;
        Chunk c = arr[ix][iz];
        if (c == null || c.isEmpty())
            return true;
        for (ExtendedBlockStorage ebs : c.getBlockStorageArray())
            if (ebs != null)
                return false;
        return true;
    }

    /** Edge chunks have unsettled lighting and undecorated chunks lack trees: the LOD stands in for them. */
    public static boolean hasNeighborData(int cx, int cz) {
        World w = Minecraft.getMinecraft().theWorld;
        if (w == null)
            return true;
        if (w.provider != null && !LodPopulation.isDecorated(w.provider.dimensionId, cx, cz, LodPopulation.SETTLE_MS))
            return false;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0)
                    continue;
                Chunk c = w.getChunkFromChunkCoords(cx + dx, cz + dz);
                if (c == null || c.isEmpty() || !hasData(c))
                    return false;
            }
        }
        return true;
    }

    private static boolean hasData(Chunk c) {
        for (ExtendedBlockStorage ebs : c.getBlockStorageArray())
            if (ebs != null)
                return true;
        return false;
    }

    private int maskCount() {
        int n = 0;
        for (byte b : gpu.mask)
            if (b != 0)
                n++;
        return n;
    }

    private final byte[] frameMask = new byte[256 * 256];
    /** Indices set in frameMask this frame */
    private int[] maskTouched = new int[1024];
    private int maskTouchedCount;
    private int statMaskFull, statMaskPartial;

    public static void beginFrameMask() {
        LodManager m = instance;
        if (m != null) {
            Arrays.fill(m.frameMask, (byte) 0);
            m.maskTouchedCount = 0;
            m.frameRealExtent = 0;
        }
    }

    /** Mask values: 255 settled, 128 not yet but its water and ice are drawn (the LOD's defer to them), 1 not yet settled. */
    public static void markRealChunkDrawn(int cx, int cz, boolean complete, boolean translucent) {
        LodManager m = instance;
        if (m == null)
            return;
        int i = (cz & 255) << 8 | (cx & 255);
        if (m.frameMask[i] == 0) {
            if (m.maskTouchedCount == m.maskTouched.length)
                m.maskTouched = Arrays.copyOf(m.maskTouched, m.maskTouchedCount * 2);
            m.maskTouched[m.maskTouchedCount++] = i;
        }
        if (complete)
            m.frameMask[i] = (byte) 255;
        else if (translucent && m.frameMask[i] != (byte) 255)
            m.frameMask[i] = (byte) 128;
        else if (m.frameMask[i] == 0)
            m.frameMask[i] = 1;
    }

    public static void endFrameMask() {
        LodManager m = instance;
        if (m == null)
            return;
        int full = 0, partial = 0;
        for (int k = 0; k < m.maskTouchedCount; k++) {
            int i = m.maskTouched[k];
            byte v = m.frameMask[i];
            if (v == (byte) 255)
                full++;
            else if (v == 1 || v == (byte) 128) {
                partial++;
                if (v == 1)
                    m.frameMask[i] = 0;
            }
        }
        m.statMaskFull = full;
        m.statMaskPartial = partial;
        // Out-of-view regions aren't visited: keep the farthest edge seen, shrinking slowly, so the fog doesn't jump.
        long now = System.nanoTime();
        float dt = m.lastExtentNanos == 0 ? 0f : Math.min(1f, (now - m.lastExtentNanos) / 1e9f);
        m.lastExtentNanos = now;
        m.realExtent = Math.max(m.frameRealExtent, m.realExtent - 32f * dt);
        if (!Arrays.equals(m.frameMask, m.gpu.mask)) {
            System.arraycopy(m.frameMask, 0, m.gpu.mask, 0, m.frameMask.length);
            m.gpu.maskDirty = true;
        }
    }

    public static void clearMask() {
        LodManager m = instance;
        if (m != null) {
            Arrays.fill(m.gpu.mask, (byte) 0);
            m.gpu.maskDirty = true;
        }
    }

    private boolean masked(int cx, int cz) {
        int camCx = (int) Math.floor(camX) >> 4, camCz = (int) Math.floor(camZ) >> 4;
        if (Math.max(Math.abs(cx - camCx), Math.abs(cz - camCz)) >= 120)
            return false;
        return gpu.mask[(cz & 255) << 8 | (cx & 255)] == (byte) 255;
    }

    private boolean reselect;

    /** A real chunk stopped covering its LOD: tiles hidden under it must come back now, not at the next selection. */
    public static void realChunkLost() {
        LodManager m = instance;
        if (m != null)
            m.reselect = true;
    }

    // What the running setupFog call has set (EntityRendererLodMixin): adjustFog needn't read it back from GL.
    private static int setFogMode = -1;
    private static float setFogStart = Float.NaN, setFogEnd = Float.NaN;

    public static void beginFogSetup() {
        setFogMode = -1;
        setFogStart = setFogEnd = Float.NaN;
    }

    public static void noteFogi(int pname, int value) {
        if (pname == GL11.GL_FOG_MODE)
            setFogMode = value;
    }

    public static void noteFogf(int pname, float value) {
        if (pname == GL11.GL_FOG_START)
            setFogStart = value;
        else if (pname == GL11.GL_FOG_END)
            setFogEnd = value;
    }

    public static void adjustFog(int fogType, float farPlaneDistance) {
        LodManager m = instance;
        if (m == null || !Config.lodEnabled || fogType < 0)
            return;
        int mode = setFogMode != -1 ? setFogMode : GL11.glGetInteger(GL11.GL_FOG_MODE);
        if (mode != GL11.GL_LINEAR)
            return;
        float start = !Float.isNaN(setFogStart) ? setFogStart : GL11.glGetFloat(GL11.GL_FOG_START);
        float end = !Float.isNaN(setFogEnd) ? setFogEnd : GL11.glGetFloat(GL11.GL_FOG_END);
        if (end < farPlaneDistance * 0.9f)
            return; // special fog (water, lava, blindness, ...)
        float newStart = start, newEnd = end;
        if (m.fogEnd > end) {
            newEnd = m.fogEnd;
            newStart = m.fogEnd * 0.3f;
        }
        // Never closer than the real terrain.
        float real = m.realExtent;
        if (real > newStart) {
            newStart = real;
            newEnd = Math.max(newEnd, real + Math.max(32f, real * 0.25f));
        }
        if (newStart != start || newEnd != end) {
            GL11.glFogf(GL11.GL_FOG_START, newStart);
            GL11.glFogf(GL11.GL_FOG_END, newEnd);
        }
    }

    private float realExtent, frameRealExtent;
    private long lastExtentNanos;

    public static void noteRealChunk(int cx, int cz) {
        LodManager m = instance;
        if (m == null)
            return;
        double dx = Math.max(Math.abs((cx << 4) - m.camX), Math.abs((cx << 4) + 16 - m.camX));
        double dz = Math.max(Math.abs((cz << 4) - m.camZ), Math.abs((cz << 4) + 16 - m.camZ));
        float d = (float) Math.sqrt(dx * dx + dz * dz);
        if (d > m.frameRealExtent)
            m.frameRealExtent = d;
    }

    void offerSample(LodSample s, long chunkKey, int sampleEpoch) {
        if (sampleEpoch != epoch)
            return;
        mainQueue.add(() -> {
            if (s != null) {
                requested.remove(chunkKey);
                applySample(s);
            } else {
                requested.put(chunkKey, -(System.currentTimeMillis() + 600_000));
            }
        });
    }

    private void applySample(LodSample s) {
        long p0 = LodProf.start();
        try {
            applySampleImpl(s);
        } finally {
            LodProf.end(LodProf.APPLY, p0);
        }
    }

    private void applySampleImpl(LodSample s) {
        if (!LodColors.isReady())
            LodColors.ensureBuilt();
        int[] colors = new int[256], aux = new int[256];
        short[] top = new short[256], side = new short[256];
        LodLower lower = store.sampleLower();
        long iceKey = -1;
        int iceColor = 0, iceFloor = 0;
        for (int i = 0; i < 256; i++) {
            if (s.height[i] <= 0) {
                lower.clear(i, 0);
                continue;
            }
            int biome = s.biome[i] & 255;
            int id = s.block[i], meta = s.meta[i] & 15;
            top[i] = (short) (id << 4 | meta);
            side[i] = (short) (s.sideBlock[i] << 4 | (s.sideMeta[i] & 15));
            LodSample.Layer g = s.ground, b = s.base;
            if (g.height[i] < s.height[i]) {
                lower.setGround(i, g.height[i], lowerColor(g, i, biome), lowerAux(g, i, biome), g.block[i] << 4 | g.meta[i] & 15,
                        g.sideBlock[i] << 4 | g.sideMeta[i] & 15);
                if (s.slab[i] > 0)
                    lower.setSlab(i, s.slab[i], s.slabBottom[i]);
                if (b != null && s.groundSlab[i] > 0)
                    lower.setBase(i, s.groundSlab[i], s.groundBottom[i], b.height[i], lowerColor(b, i, biome), lowerAux(b, i, biome),
                            b.block[i] << 4 | b.meta[i] & 15, b.sideBlock[i] << 4 | b.sideMeta[i] & 15);
            } else {
                lower.clear(i, s.height[i]);
            }
            if (LodSampler.isIce(id)) {
                // Mostly the same for a whole chunk
                long key = (long) biome << 40 | (long) (s.floorBlock[i] & 0xFFFF) << 16 | (s.floorMeta[i] & 15) << 8 | s.depth[i] & 255;
                if (key != iceKey) {
                    iceKey = key;
                    iceColor = LodColors.iceColor(s.depth[i], s.floorBlock[i], s.floorMeta[i] & 15, biome);
                    iceFloor = LodColors.iceFloorColor(s.depth[i], s.floorBlock[i], s.floorMeta[i] & 15, biome);
                }
                colors[i] = iceColor;
                aux[i] = iceFloor;
            } else if (s.depth[i] > 0) {
                colors[i] = LodColors.waterSurfaceColor(biome);
                aux[i] = LodColors.floorColor(s.depth[i], s.floorBlock[i], s.floorMeta[i] & 15, biome);
            } else {
                colors[i] = LodColors.topColor(id, meta, biome);
                if (LodSampler.isTree(id) || LodSampler.isTree(s.sideBlock[i])) {
                    // Real tree crowns look a little less saturated from afar (trunks, shadows, holes).
                    colors[i] = LodColors.desaturate(colors[i], 0.12f);
                }
                aux[i] = LodColors.wallColor(top[i] & 0xFFFF, side[i] & 0xFFFF, biome);
                if (LodSampler.isTree(s.sideBlock[i]))
                    aux[i] = LodColors.desaturate(aux[i], 0.12f);
            }
        }
        int minLevel = 0;
        if (s.source != LodSample.SOURCE_CLIENT) {
            double d = distToSquare(camX, camZ, s.chunkX << 4, s.chunkZ << 4, 16);
            minLevel = Math.max(0, displayLevel(d) - 1);
        }
        store.applySample(s, colors, aux, top, side, minLevel, System.currentTimeMillis());
        statSamplesApplied++;
    }

    private static int lowerColor(LodSample.Layer l, int i, int biome) {
        int id = l.block[i];
        return LodStore.quantize(LodSampler.isIce(id) ? LodColors.iceColor(l.depth[i], l.floorBlock[i], l.floorMeta[i] & 15, biome)
                : l.depth[i] > 0 ? LodColors.waterSurfaceColor(biome) : LodColors.topColor(id, l.meta[i] & 15, biome));
    }

    /** Water and ice: the floor under it; otherwise 0. */
    private static int lowerAux(LodSample.Layer l, int i, int biome) {
        if (LodSampler.isIce(l.block[i]))
            return LodStore.quantize(LodColors.iceFloorColor(l.depth[i], l.floorBlock[i], l.floorMeta[i] & 15, biome));
        return l.depth[i] > 0 ? LodStore.quantize(LodColors.floorColor(l.depth[i], l.floorBlock[i], l.floorMeta[i] & 15, biome)) : 0;
    }

    private static int displayLevel(double d) {
        int k = Math.max(1, Config.lodQuality);
        int level = 0;
        while (level < MAX_LEVEL && d >= (double) k * (1 << (level + 1)))
            level++;
        return level;
    }

    private void loadRegion(LodStore.Region r) {
        if (cacheDir == null) {
            r.state = LodStore.REGION_LOADED;
            return;
        }
        File dir = cacheDir;
        int signature = colorSignature;
        submitIO(0, () -> {
            List<LodRegionIO.TileData> data;
            try {
                data = LodRegionIO.read(dir, r.level, r.rx, r.rz, signature);
            } catch (Exception e) {
                System.out.println("[Neodymium LOD] Failed to read " + LodRegionIO.fileFor(dir, r.level, r.rx, r.rz) + ": " + e);
                data = Collections.emptyList();
            }
            List<LodRegionIO.TileData> result = data;
            mainQueue.add(() -> {
                if (store.regions.get(r.key) == r)
                    store.mergeLoaded(r, result, System.currentTimeMillis());
            });
        });
    }

    private void saveRegion(LodStore.Region r) {
        if (cacheDir == null || r.state != LodStore.REGION_LOADED || !r.dirty)
            return;
        r.dirty = false;
        List<LodRegionIO.TileData> snapshot = new ArrayList<>(r.tiles.size());
        for (LodTile t : r.tiles)
            if (t.known > 0)
                snapshot.add(LodRegionIO.TileData.copyOf(t));
        File dir = cacheDir;
        int signature = colorSignature;
        submitIO(1, () -> {
            try {
                LodRegionIO.write(dir, r.level, r.rx, r.rz, snapshot, signature);
            } catch (Exception e) {
                System.out.println("[Neodymium LOD] Failed to write region: " + e);
            }
        });
    }

    private void requestChunk(int cx, int cz, long priority) {
        long key = chunkKey(cx, cz);
        requested.put(key, System.currentTimeMillis());
        if (saveDir == null) {
            // Multiplayer: we only know what the client has seen.
            requested.put(key, -(System.currentTimeMillis() + 600_000));
            return;
        }
        ioOutstanding.incrementAndGet();
        int myEpoch = epoch;
        boolean gen = canGenerate && Config.lodGenerate;
        submitIO(10 + priority, () -> {
            try {
                LodSample s = readSavedChunk(cx, cz);
                if (s != null) {
                    offerSample(s, key, myEpoch);
                } else if (gen) {
                    LodGenerator.enqueue(key, myEpoch);
                } else {
                    offerSample(null, key, myEpoch);
                }
            } catch (Throwable t) {
                offerSample(null, key, myEpoch);
            } finally {
                ioOutstanding.decrementAndGet();
            }
        });
    }

    /** IO thread only. */
    private LodSample readSavedChunk(int cx, int cz) throws Exception {
        NBTTagCompound root = savedChunks.read(cx, cz);
        if (root == null || !root.hasKey("Level"))
            return null;
        NBTTagCompound level = root.getCompoundTag("Level");
        if (!level.hasKey("Sections"))
            return null;
        LodSample s = LodSampler.sampleNBT(level, cx, cz, LodSample.SOURCE_DISK);
        if (!level.getBoolean("TerrainPopulated"))
            LodDecorator.decorate(s); // saved, but trees and snow not placed yet
        return s;
    }

    private void submitIO(long priority, Runnable r) {
        ioExec.execute(new PTask(priority, seq.incrementAndGet(), r));
    }

    private static final class PTask implements Runnable, Comparable<PTask> {
        final long priority, seq;
        final Runnable r;

        PTask(long priority, long seq, Runnable r) {
            this.priority = priority;
            this.seq = seq;
            this.r = r;
        }

        @Override
        public void run() {
            r.run();
        }

        @Override
        public int compareTo(PTask o) {
            int c = Long.compare(priority, o.priority);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
    }

    private int colorSignature;

    private void tick() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld != world || mc.renderViewEntity == null)
            return;
        if (colorSignature == 0) {
            if (!LodColors.isReady())
                return;
            colorSignature = LodColors.signature();
        }
        camX = mc.renderViewEntity.posX;
        camY = mc.renderViewEntity.posY;
        camZ = mc.renderViewEntity.posZ;
        long now = System.currentTimeMillis();

        boolean moved = Double.isNaN(lastSelectX) || Math.abs(camX - lastSelectX) > 24 || Math.abs(camZ - lastSelectZ) > 24;
        if (!selRunning && (moved || reselect || now - lastSelectMs > SELECT_INTERVAL_MS)) {
            reselect = false;
            startSelect(now);
        }

        if (now - lastEvictMs > 2000) {
            long p0 = LodProf.start();
            evict(now);
            lastEvictMs = now;
            LodProf.end(LodProf.EVICT, p0);
        }
        if (now - lastSaveMs > SAVE_INTERVAL_MS) {
            for (LodStore.Region reg : store.regions.values())
                queueSave(reg);
            lastSaveMs = now;
        }
    }

    private double avgFrameNs = 16_000_000;
    private long lastWorkNanos, lastWorkSpentNs;
    /** The part of a frame that isn't frameWork (rendering, vanilla chunk updates, uploads). */
    private double avgOtherNs;
    private static final double[] WORK_FRACTION = {0.06, 0.12, 0.22}, UPLOAD_FRACTION = {0.04, 0.08, 0.14};
    private static final long[] WORK_MAX_NS = {2_000_000L, 4_000_000L, 8_000_000L};
    private static final int[] UPLOAD_MAX_BYTES = {256 << 10, 512 << 10, 1 << 20};

    private static int speed() {
        return Math.max(0, Math.min(2, Config.lodLoadingSpeed));
    }

    private void frameWork() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld != world || mc.renderViewEntity == null || colorSignature == 0)
            return;
        long start = System.nanoTime();
        if (lastWorkNanos != 0) {
            long interval = Math.min(100_000_000L, start - lastWorkNanos);
            avgFrameNs = avgFrameNs * 0.9 + interval * 0.1;
            avgOtherNs = avgOtherNs * 0.8 + Math.max(0, interval - lastWorkSpentNs) * 0.2;
        }
        lastWorkNanos = start;
        long budget = turbo ? Math.max(2_000_000L, TURBO_FRAME_NS - (long) avgOtherNs)
                : Math.max(500_000L, Math.min(WORK_MAX_NS[speed()], (long) (avgFrameNs * WORK_FRACTION[speed()])));
        long end = start + budget;
        long now = System.currentTimeMillis();

        long p0 = LodProf.start();
        runQueue(slice(end, budget, 0.3));
        LodProf.end(LodProf.QUEUE, p0);

        p0 = LodProf.start();
        processDirtyClientChunks(slice(end, budget, 0.1));
        LodProf.end(LodProf.DIRTY, p0);

        if (selRunning) {
            p0 = LodProf.start();
            selectStep(slice(end, budget, 0.3));
            LodProf.end(LodProf.SELECT, p0);
        }
        if (reqPass <= 4) {
            p0 = LodProf.start();
            requestData(now, slice(end, budget, 0.1), end);
            LodProf.end(LodProf.REQUEST, p0);
        }
        p0 = LodProf.start();
        requestMeshes(now, slice(end, budget, 0.1));
        LodProf.end(LodProf.MESH_REQ, p0);

        if (!saveQueue.isEmpty()) {
            p0 = LodProf.start();
            long saveDeadline = slice(end, budget, 0.1);
            LodStore.Region reg;
            while (System.nanoTime() < saveDeadline && (reg = saveQueue.poll()) != null) {
                reg.saveQueued = false;
                if (store.regions.get(reg.key) == reg)
                    saveRegion(reg);
            }
            LodProf.end(LodProf.SAVE, p0);
        }

        if (System.nanoTime() < end) {
            p0 = LodProf.start();
            runQueue(end);
            LodProf.end(LodProf.QUEUE, p0);
        }
        if (selRunning && System.nanoTime() < end) {
            p0 = LodProf.start();
            selectStep(end);
            LodProf.end(LodProf.SELECT, p0);
        }
        if (turbo && System.nanoTime() < end)
            helpBackground(end);
        lastWorkSpentNs = System.nanoTime() - start;
    }

    /** Turbo: the rest of the frame goes into the background threads' queues, meshes first (they show soonest). */
    private void helpBackground(long deadline) {
        Runnable r;
        while (System.nanoTime() < deadline && (r = meshExec.getQueue().poll()) != null)
            r.run(); // a PTask: counts itself done and queues its result, wherever it runs
        if (System.nanoTime() < deadline)
            LodGenerator.helpGenerate(deadline);
    }

    private static long slice(long end, long budget, double share) {
        return Math.min(end, System.nanoTime() + (long) (budget * share));
    }

    private void runQueue(long deadline) {
        Runnable r;
        while (System.nanoTime() < deadline && (r = mainQueue.poll()) != null)
            r.run();
    }

    private void processDirtyClientChunks(long deadline) {
        if (dirtyClientChunks.isEmpty())
            return;
        Iterator<Long> it = dirtyClientChunks.iterator();
        while (it.hasNext() && System.nanoTime() < deadline) {
            long key = it.next();
            it.remove();
            int cx = chunkKeyX(key), cz = chunkKeyZ(key);
            Chunk c = world.getChunkFromChunkCoords(cx, cz);
            if (c == null || c.isEmpty() || !LodPopulation.isDecorated(dimension, cx, cz, 0))
                continue; // undecorated: resampled once populated
            long p0 = LodProf.start();
            LodSample sample = LodSampler.sample(c, LodSample.SOURCE_CLIENT);
            LodProf.end(LodProf.SAMPLE, p0);
            applySample(sample);
            requested.remove(key);
        }
    }

    private void updateAnchor() {
        int ax = (int) Math.floor(camX / 8192.0) * 8192;
        int az = (int) Math.floor(camZ / 8192.0) * 8192;
        if (Math.abs(ax - anchorX) > 16384 || Math.abs(az - anchorZ) > 16384 || (fogEnd < 0 && (ax != anchorX || az != anchorZ))) {
            anchorX = ax;
            anchorZ = az;
            // Meshes are relative to the anchor: rebuild everything.
            for (LodTile t : store.tiles.values()) {
                if (gpuReady)
                    gpu.release(t);
                t.meshedVersion = -1;
                refreshDrawSlot(t);
            }
        }
    }

    // Rebuilt incrementally over several frames, then swapped in.

    private boolean selRunning;
    private double selX, selZ, selMaxDist;
    private long selNow;
    private int selMinTx, selMaxTx, selMinTz, selMaxTz, selTx, selTz;
    private List<LodTile> buildLeaves = new ArrayList<>(), buildDraw = new ArrayList<>(), sortTmp = new ArrayList<>();
    private float[] buildDist = new float[4096];
    private double buildHoleDist;
    private final int[] buildLeavesPerLevel = new int[MAX_LEVEL + 1];
    private final LodTile[] kidsTmp = new LodTile[4];
    private static final int SORT_BUCKETS = 4096;
    private final int[] bucketStart = new int[SORT_BUCKETS + 1];

    private static final int STACK = MAX_LEVEL + 2;
    private final int[] stLevel = new int[STACK], stTx = new int[STACK], stTz = new int[STACK], stChild = new int[STACK],
            stMark = new int[STACK];
    private final boolean[] stAll = new boolean[STACK], stAnc = new boolean[STACK], stSelfReady = new boolean[STACK];
    /** Per node: none of its children is split further. */
    private final boolean[] stKidsLeaves = new boolean[STACK];
    private final LodTile[] stTile = new LodTile[STACK];
    /** Per node: its distance, and the nearest place in it where nothing can be drawn (infinity = none). */
    private final double[] stDist = new double[STACK], stHole = new double[STACK];
    private int sp;
    private boolean childResult, childLeaf;
    private double childHole, leafHole;

    private void startSelect(long now) {
        updateAnchor();
        selRunning = true;
        selX = camX;
        selZ = camZ;
        selNow = now;
        selMaxDist = Config.lodDistance * 16.0;
        int size = tileSizeBlocks(MAX_LEVEL);
        selMinTx = (int) Math.floor((selX - selMaxDist) / size);
        selMaxTx = (int) Math.floor((selX + selMaxDist) / size);
        selMinTz = (int) Math.floor((selZ - selMaxDist) / size);
        selMaxTz = (int) Math.floor((selZ + selMaxDist) / size);
        selTx = selMinTx;
        selTz = selMinTz;
        buildLeaves.clear();
        buildDraw.clear();
        buildHoleDist = selMaxDist;
        Arrays.fill(buildLeavesPerLevel, 0);
        sp = 0;
        lastSelectMs = now;
        lastSelectX = camX;
        lastSelectZ = camZ;
    }

    private void selectStep(long deadline) {
        int steps = 0;
        while (true) {
            if (sp == 0) {
                if (selTx > selMaxTx) {
                    finishSelect();
                    return;
                }
                push(MAX_LEVEL, selTx, selTz, false);
                if (++selTz > selMaxTz) {
                    selTz = selMinTz;
                    selTx++;
                }
            }
            while (sp > 0) {
                stepNode();
                if ((++steps & 7) == 0 && System.nanoTime() > deadline)
                    return;
            }
        }
    }

    private void push(int level, int tx, int tz, boolean ancestorReady) {
        stLevel[sp] = level;
        stTx[sp] = tx;
        stTz[sp] = tz;
        stChild[sp] = -1;
        stAnc[sp] = ancestorReady;
        sp++;
    }

    private void pop(boolean result, double hole, boolean leaf) {
        stTile[--sp] = null;
        childResult = result;
        childHole = hole;
        childLeaf = leaf;
        if (sp == 0)
            buildHoleDist = Math.min(buildHoleDist, hole);
    }

    private void stepNode() {
        int f = sp - 1;
        int level = stLevel[f], tx = stTx[f], tz = stTz[f];
        if (stChild[f] < 0) {
            int size = tileSizeBlocks(level);
            double d = distToSquare(selX, selZ, (double) tx * size, (double) tz * size, size);
            if (d > selMaxDist) {
                pop(true, Double.POSITIVE_INFINITY, true);
                return;
            }
            if (level == 0 || d >= (double) Config.lodQuality * (1 << level)) {
                pop(leaf(level, tx, tz, d, stAnc[f]), leafHole, true);
                return;
            }
            LodTile t = store.tiles.get(tileKey(level, tx, tz));
            if (t != null)
                t.covered = coveredNow(t);
            stTile[f] = t;
            stSelfReady[f] = ready(t);
            stMark[f] = buildDraw.size();
            stAll[f] = true;
            stKidsLeaves[f] = true;
            stDist[f] = d;
            stHole[f] = Double.POSITIVE_INFINITY;
            stChild[f] = 0;
            push(level - 1, tx * 2, tz * 2, stAnc[f] || stSelfReady[f]);
            return;
        }
        stAll[f] &= childResult;
        stKidsLeaves[f] &= childLeaf;
        stHole[f] = Math.min(stHole[f], childHole);
        int k = ++stChild[f];
        if (k < 4) {
            push(level - 1, tx * 2 + (k >> 1), tz * 2 + (k & 1), stAnc[f] || stSelfReady[f]);
            return;
        }
        boolean result = stAll[f];
        double hole = stHole[f];
        LodTile t = stTile[f];
        // The tile was just split and a finer tile has no mesh yet: its mesh stays instead of a hole, also when its
        // data is still coarse. Not for tiles further up: those would be far too coarse.
        boolean standIn = !result && (stSelfReady[f]
                || stKidsLeaves[f] && hole != Double.POSITIVE_INFINITY && !stAnc[f] && usable(t));
        if (standIn) {
            while (buildDraw.size() > stMark[f])
                buildDraw.remove(buildDraw.size() - 1);
            touch(t, selNow);
            add(t);
            result = stSelfReady[f];
            hole = result || t.known >= CELL_COUNT / 2 ? Double.POSITIVE_INFINITY : stDist[f];
        }
        pop(result, hole, false);
    }

    private static boolean usable(LodTile t) {
        return t != null && (t.covered || t.hasMesh() && t.meshedVersion >= 0);
    }

    private boolean leaf(int level, int tx, int tz, double d, boolean ancestorReady) {
        long now = selNow;
        LodTile t = store.getOrCreate(level, tx, tz, now);
        if (t.known < CELL_COUNT)
            store.seedFromParent(t, now);
        if (t.region != null)
            t.region.lastUsedMs = now;
        t.covered = coveredNow(t);
        t.selDist = d;
        int n = buildLeaves.size();
        if (n == buildDist.length)
            buildDist = Arrays.copyOf(buildDist, n * 2);
        buildDist[n] = (float) d;
        buildLeaves.add(t);
        buildLeavesPerLevel[level]++;
        leafHole = Double.POSITIVE_INFINITY;

        if (ready(t)) {
            add(t);
            return true;
        }
        // The finer tiles stand in: all ready, or (when this one has no mesh at all) with whatever mesh they have.
        boolean own = t.hasMesh() && t.meshedVersion >= 0;
        if (level > 0) {
            boolean allReady = true, allUsable = true;
            for (int k = 0; k < 4; k++) {
                kidsTmp[k] = store.tiles.get(tileKey(level - 1, tx * 2 + (k & 1), tz * 2 + (k >> 1)));
                allReady &= ready(kidsTmp[k]);
                allUsable &= usable(kidsTmp[k]);
            }
            boolean kids = allReady || allUsable && !own && !ancestorReady;
            if (kids) {
                for (LodTile c : kidsTmp) {
                    touch(c, now);
                    add(c);
                }
            }
            Arrays.fill(kidsTmp, null);
            if (kids)
                return allReady;
        }
        if (!ancestorReady) {
            if (own)
                add(t);
            if (!own || t.known < CELL_COUNT / 2)
                leafHole = d;
        }
        return false;
    }

    private void finishSelect() {
        int n = buildLeaves.size();
        Arrays.fill(bucketStart, 0);
        for (int i = 0; i < n; i++)
            bucketStart[bucketOf(buildDist[i]) + 1]++;
        for (int b = 0; b < SORT_BUCKETS; b++)
            bucketStart[b + 1] += bucketStart[b];
        sortTmp.clear();
        for (int i = 0; i < n; i++)
            sortTmp.add(null);
        for (int i = 0; i < n; i++)
            sortTmp.set(bucketStart[bucketOf(buildDist[i])]++, buildLeaves.get(i));
        List<LodTile> old = leaves;
        leaves = sortTmp;
        sortTmp = old;
        old = drawTiles;
        drawTiles = buildDraw;
        buildDraw = old;
        rebuildDrawSlots();
        buildLeaves.clear();
        coverage = (float) buildHoleDist;
        System.arraycopy(buildLeavesPerLevel, 0, statLeavesPerLevel, 0, statLeavesPerLevel.length);
        selRunning = false;
        reqPass = 0;
        reqIndex = 0;
        reqCell = 0;
        stallPass = -1;
        stallResumed = false;
        meshCursor = 0;
    }

    private static int bucketOf(float d) {
        return Math.min(SORT_BUCKETS - 1, (int) (Math.sqrt(Math.max(0f, d)) * 16.0));
    }

    private static boolean ready(LodTile t) {
        if (t == null)
            return false;
        if (t.covered)
            return true;
        return t.hasMesh() && t.meshedVersion >= 0 && t.meshGood;
    }

    private boolean coveredNow(LodTile t) {
        return t.level <= 3 && t.waterCells == 0 && withinRealFar(t) && fullyMasked(t);
    }

    private void touch(LodTile t, long now) {
        t.lastUsedMs = now;
        LodStore.Region r = t.region;
        if (r != null)
            r.lastUsedMs = now;
    }

    private LodTile[] dTile = new LodTile[0];
    private double[] dX0 = new double[0], dZ0 = new double[0], dSize = new double[0];
    private float[] dMinY = new float[0], dMaxY = new float[0];
    private int[] dPage = new int[0], dFirst = new int[0], dCount = new int[0];
    private int[] visibleSlots = new int[0];
    private int dN;
    // Bounds of each CULL_GROUP consecutive slots (neighbors in the quadtree): most groups are culled or kept as a whole.
    private static final int CULL_GROUP = 16;
    private double[] gX0 = new double[0], gZ0 = new double[0], gX1 = new double[0], gZ1 = new double[0];
    private float[] gMinY = new float[0], gMaxY = new float[0];

    private void rebuildDrawSlots() {
        int n = drawTiles.size();
        if (dTile.length < n) {
            int cap = Math.max(n, dTile.length * 3 / 2);
            dTile = Arrays.copyOf(dTile, cap);
            dX0 = Arrays.copyOf(dX0, cap);
            dZ0 = Arrays.copyOf(dZ0, cap);
            dSize = Arrays.copyOf(dSize, cap);
            dMinY = Arrays.copyOf(dMinY, cap);
            dMaxY = Arrays.copyOf(dMaxY, cap);
            dPage = Arrays.copyOf(dPage, cap);
            dFirst = Arrays.copyOf(dFirst, cap);
            dCount = Arrays.copyOf(dCount, cap);
        }
        for (int i = n; i < dN; i++)
            dTile[i] = null;
        dN = n;
        int groups = (n + CULL_GROUP - 1) / CULL_GROUP;
        if (gX0.length < groups) {
            int cap = Math.max(groups, gX0.length * 3 / 2);
            gX0 = new double[cap];
            gZ0 = new double[cap];
            gX1 = new double[cap];
            gZ1 = new double[cap];
            gMinY = new float[cap];
            gMaxY = new float[cap];
        }
        Arrays.fill(gX0, 0, groups, Double.POSITIVE_INFINITY);
        Arrays.fill(gZ0, 0, groups, Double.POSITIVE_INFINITY);
        Arrays.fill(gX1, 0, groups, Double.NEGATIVE_INFINITY);
        Arrays.fill(gZ1, 0, groups, Double.NEGATIVE_INFINITY);
        Arrays.fill(gMinY, 0, groups, Float.POSITIVE_INFINITY);
        Arrays.fill(gMaxY, 0, groups, Float.NEGATIVE_INFINITY);
        for (int i = 0; i < n; i++) {
            LodTile t = drawTiles.get(i);
            dTile[i] = t;
            t.drawSlot = i;
            fillDrawSlot(i, t);
            int g = i / CULL_GROUP;
            gX0[g] = Math.min(gX0[g], dX0[i]);
            gZ0[g] = Math.min(gZ0[g], dZ0[i]);
            gX1[g] = Math.max(gX1[g], dX0[i] + dSize[i]);
            gZ1[g] = Math.max(gZ1[g], dZ0[i] + dSize[i]);
            growCullGroup(i);
        }
    }

    private void refreshDrawSlot(LodTile t) {
        int i = t.drawSlot;
        if (i >= 0 && i < dN && dTile[i] == t) {
            fillDrawSlot(i, t);
            growCullGroup(i);
        }
    }

    private void growCullGroup(int i) {
        if (dCount[i] > 0) {
            int g = i / CULL_GROUP;
            gMinY[g] = Math.min(gMinY[g], dMinY[i]);
            gMaxY[g] = Math.max(gMaxY[g], dMaxY[i]);
        }
    }

    private void fillDrawSlot(int i, LodTile t) {
        int size = tileSizeBlocks(t.level);
        dX0[i] = (double) t.tx * size;
        dZ0[i] = (double) t.tz * size;
        dSize[i] = size;
        dMinY[i] = t.meshMinY;
        dMaxY[i] = t.meshMaxY;
        boolean drawable = !t.covered && t.gpuVertexCount > 0 && t.gpuFirstVertex != Integer.MAX_VALUE;
        dPage[i] = t.gpuPage;
        dFirst[i] = t.gpuFirstVertex;
        dCount[i] = drawable ? t.gpuVertexCount : 0;
    }

    private void add(LodTile t) {
        if (!t.covered && t.gpuVertexCount > 0)
            buildDraw.add(t);
    }

    private boolean fullyMasked(LodTile t) {
        int n = 1 << t.level;
        int cx0 = t.tx << t.level, cz0 = t.tz << t.level;
        for (int a = 0; a < n; a++)
            for (int b = 0; b < n; b++)
                if (!masked(cx0 + a, cz0 + b))
                    return false;
        return true;
    }

    private boolean withinRealFar(LodTile t) {
        int size = tileSizeBlocks(t.level);
        double x0 = (double) t.tx * size, z0 = (double) t.tz * size;
        double dx = Math.max(Math.abs(camX - x0), Math.abs(camX - (x0 + size)));
        double dz = Math.max(Math.abs(camZ - z0), Math.abs(camZ - (z0 + size)));
        double dy = Math.max(camY, 256 - camY);
        return dx * dx + dz * dz + dy * dy < (double) realFar * realFar;
    }

    private double tileDistance(LodTile t) {
        int size = tileSizeBlocks(t.level);
        return distToSquare(camX, camZ, (double) t.tx * size, (double) t.tz * size, size);
    }

    /** Requests coarse grids first (one sample per tile, then 2x2, 4x4, ...), nearer tiles first in each pass. */
    private void requestData(long now, long deadline, long frameEnd) {
        if (now - lastRequestExpiryMs > 1000) {
            requested.values().removeIf(v -> v >= 0 ? now - v > 60_000 : now > -v);
            lastRequestExpiryMs = now;
        }

        int[] budget = {maxIoOutstanding() - ioOutstanding.get(), turbo ? 4096 : 64};
        boolean genFull = LodGenerator.queued.get() >= maxGenOutstanding();
        double clientRadius = Math.max(256.0, Math.min(realFar, 4096f)) + 64.0;
        if (stallResumed && (budget[0] <= 0 || genFull))
            return; // still full: the nearby client chunks after it were taken the last time round
        stallResumed = false;
        for (; reqPass <= 4; reqPass++, reqIndex = 0, reqCell = 0) {
            int pass = reqPass;
            for (; reqIndex < leaves.size(); reqIndex++, reqCell = 0) {
                LodTile t = leaves.get(reqIndex);
                boolean ioFull = budget[0] <= 0 || genFull;
                if (ioFull && budget[1] <= 0)
                    return;
                if ((reqIndex & 15) == 0 && System.nanoTime() > deadline)
                    return;
                if (ioFull && t.selDist > clientRadius) {
                    if (stallPass < 0) {
                        stallPass = pass;
                        stallIndex = reqIndex;
                    }
                    break;
                }
                if (t.covered || t.isCompleteFor())
                    continue;
                LodStore.Region r = t.region;
                if (r == null || r.state != LodStore.REGION_LOADED)
                    continue;
                int level = t.level;
                int grid = level <= 4 ? 1 << level : CELLS;
                if (pass > Integer.numberOfTrailingZeros(grid))
                    continue;
                int stride = grid >> pass, perSide = 1 << pass;
                double dist = t.selDist;
                for (int cell = reqCell; cell < perSide * perSide; cell++) {
                    int a = (cell & perSide - 1) * stride, b = (cell >> pass) * stride;
                    if (pass > 0 && a % (stride * 2) == 0 && b % (stride * 2) == 0)
                        continue;
                    int cx, cz;
                    if (level <= 4) {
                        int n = 16 >> level;
                        if (!cellsInexact(t, a * n, b * n, n))
                            continue;
                        cx = (t.tx << level) + a;
                        cz = (t.tz << level) + b;
                    } else {
                        if ((t.flags[b * CELLS + a] & LodTile.CENTER) != 0)
                            continue;
                        int sub = level - 4;
                        int half = 1 << (sub - 1);
                        cx = (((t.tx << 4) + a) << sub) + half;
                        cz = (((t.tz << 4) + b) << sub) + half;
                    }
                    int clientLeft = budget[1];
                    request(cx, cz, pass * 1_000_000L + (long) dist, budget, genFull);
                    // Sampling client chunks takes a while: past the frame's budget, the next frame goes on from here.
                    if (budget[1] != clientLeft && System.nanoTime() > frameEnd) {
                        reqCell = cell + 1;
                        return;
                    }
                }
            }
        }
        if (stallPass >= 0) {
            reqPass = stallPass;
            reqIndex = stallIndex;
            reqCell = 0;
            stallPass = -1;
            stallResumed = true;
        }
    }

    private void request(int cx, int cz, long priority, int[] budget, boolean genFull) {
        long key = chunkKey(cx, cz);
        if (requested.containsKey(key))
            return;
        if (budget[1] > 0) {
            Chunk c = world.getChunkFromChunkCoords(cx, cz);
            if (c != null && !c.isEmpty() && LodPopulation.isDecorated(dimension, cx, cz, 0)) {
                long p0 = LodProf.start();
                LodSample sample = LodSampler.sample(c, LodSample.SOURCE_CLIENT);
                LodProf.end(LodProf.SAMPLE, p0);
                applySample(sample);
                budget[1]--;
                return;
            }
        }
        if (budget[0] <= 0 || genFull)
            return;
        requestChunk(cx, cz, priority);
        budget[0]--;
    }

    private static boolean cellsInexact(LodTile t, int i0, int j0, int n) {
        for (int j = j0; j < j0 + n; j++)
            for (int i = i0; i < i0 + n; i++)
                if ((t.flags[j * CELLS + i] & LodTile.CENTER) == 0)
                    return true;
        return false;
    }

    private int meshCursor;

    private void requestMeshes(long now, long deadline) {
        if (!gpuReady)
            return;
        int n = leaves.size(), maxOutstanding = maxMeshOutstanding();
        for (int scanned = 0; scanned < n; scanned++) {
            if (meshOutstanding.get() >= maxOutstanding || (scanned & 31) == 0 && System.nanoTime() > deadline)
                break;
            if (meshCursor >= n)
                meshCursor = 0;
            LodTile t = leaves.get(meshCursor++);
            if (t.covered || t.known == 0 || t.meshPending || t.meshInputVersion == t.meshedVersion)
                continue;
            if (t.hasMesh() && now - t.lastMeshBuildMs < MESH_REBUILD_MIN_MS)
                continue;
            LodStore.Region r = t.region;
            if (r == null || r.state != LodStore.REGION_LOADED)
                continue;
            t.meshPending = true;
            t.lastMeshBuildMs = now;
            LodMesher.Input in = new LodMesher.Input(t, LodMesher.gatherEdges(store, t), anchorX, anchorZ);
            meshOutstanding.incrementAndGet();
            meshExec.execute(new PTask((long) t.selDist, seq.incrementAndGet(), () -> {
                try {
                    meshResults.add(meshers.get().build(in));
                } catch (Throwable e) {
                    e.printStackTrace();
                    meshResults.add(new LodMesher.Result(in, new byte[0], 0, 0, 0));
                } finally {
                    meshOutstanding.decrementAndGet();
                }
            }));
        }
    }

    private void processMeshResults() {
        long deadline = System.nanoTime() + (turbo ? TURBO_UPLOAD_NS : Math.max(300_000L, (long) (avgFrameNs * UPLOAD_FRACTION[speed()])));
        int bytes = 0, maxBytes = turbo ? TURBO_UPLOAD_MAX_BYTES : UPLOAD_MAX_BYTES[speed()];
        LodMesher.Result res;
        while (bytes < maxBytes && System.nanoTime() < deadline && (res = meshResults.poll()) != null) {
            LodTile t = store.tiles.get(res.key);
            if (t == null)
                continue;
            t.meshPending = false;
            if (res.anchorX != anchorX || res.anchorZ != anchorZ) {
                t.meshedVersion = -1;
                continue;
            }
            boolean uploaded = gpu.upload(t, res);
            refreshDrawSlot(t);
            if (uploaded) {
                t.meshedVersion = res.version;
                t.meshGood = res.good;
                bytes += res.data.length;
            }
        }
    }

    private void queueSave(LodStore.Region r) {
        if (r.dirty && !r.saveQueued && r.state == LodStore.REGION_LOADED && cacheDir != null) {
            r.saveQueued = true;
            saveQueue.add(r);
        }
    }

    private void reclaimMeshes(long now) {
        if (!gpuReady)
            return;
        long max = gpu.maxBytes(), used = gpu.usedBytes();
        if (used < max * 0.9)
            return;
        List<LodTile> idle = new ArrayList<>();
        for (LodTile t : store.tiles.values()) {
            if (t.gpuVertexCount > 0 && now - t.lastUsedMs > 20_000 && !(t.drawSlot >= 0 && t.drawSlot < dN && dTile[t.drawSlot] == t))
                idle.add(t);
        }
        idle.sort((a, b) -> Long.compare(a.lastUsedMs, b.lastUsedMs));
        long target = (long) (max * 0.75);
        for (LodTile t : idle) {
            if (gpu.usedBytes() <= target)
                break;
            gpu.release(t);
            t.meshedVersion = -1;
            refreshDrawSlot(t);
        }
    }

    private void evict(long now) {
        reclaimMeshes(now);
        List<LodStore.Region> old = new ArrayList<>();
        for (LodStore.Region r : store.regions.values()) {
            if (r.state != LodStore.REGION_LOADED)
                continue;
            if (now - r.lastUsedMs > REGION_EVICT_MS)
                old.add(r);
        }
        for (LodStore.Region r : old) {
            saveRegion(r);
            store.removeRegion(r, t -> {
                if (gpuReady)
                    gpu.release(t);
                refreshDrawSlot(t);
            });
        }
    }

    /** Called before pass 0, with the game's rotation-only model-view and the fog state NeoRenderer just read. */
    public static void render(FloatBuffer modelView, FloatBuffer gameProj, double eyeX, double eyeY, double eyeZ,
                              FloatBuffer fogColor, float fogStart, float fogEnd, int fogMode, float fogDensity, boolean fogOn) {
        LodManager m = instance;
        if (m == null || !Config.lodEnabled || m.frameDrawn)
            return;
        long t0 = System.nanoTime();
        m.renderImpl(modelView, gameProj, eyeX, eyeY, eyeZ, fogColor, fogStart, fogEnd, fogMode, fogDensity, fogOn);
        LodProf.end(LodProf.RENDER, t0);
        m.statRenderMicros = m.statRenderMicros * 0.95 + (System.nanoTime() - t0) / 1000.0 * 0.05;
    }

    private void renderImpl(FloatBuffer modelView, FloatBuffer gameProj, double eyeX, double eyeY, double eyeZ,
                            FloatBuffer fogColorIn, float fogStart, float fogEndGl, int fogMode, float fogDensity, boolean fogOn) {
        if (frameDrawn)
            return;
        frameDrawn = true;
        if (!gpuReady) {
            if (gpuFailed)
                return;
            try {
                gpuReady = gpu.init();
            } catch (Throwable e) {
                e.printStackTrace();
                gpuReady = false;
            }
            gpuFailed = !gpuReady;
            if (!gpuReady)
                return;
        }
        long p0 = LodProf.start();
        LodColors.ensureBuilt();
        LodProf.end(LodProf.COLORS, p0);
        gpu.nextFrame();
        p0 = LodProf.start();
        processMeshResults();
        LodProf.end(LodProf.UPLOAD, p0);
        long pre = LodProf.start();

        float maxEnd = Config.lodDistance * 16f;
        float target = Math.min(maxEnd, coverage);
        long nowNanos = System.nanoTime();
        float dt = lastFogNanos == 0 ? 0f : Math.min(0.1f, (nowNanos - lastFogNanos) / 1e9f);
        lastFogNanos = nowNanos;
        if (fogEnd < 0) {
            fogEnd = target;
        } else if (target > fogEnd) {
            // Out: up to half the distance per second. In: slower, so short gaps don't pump the fog.
            fogEnd = Math.min(target, fogEnd + Math.max(64f, fogEnd * 0.5f) * dt);
        } else {
            fogEnd = Math.max(target, fogEnd - Math.max(32f, fogEnd * 0.2f) * dt);
        }

        float near = 8f, far = maxEnd * 1.3f + 256f;
        // Real far clipping plane: past it, the LOD shows even where real chunks exist.
        float m10 = gameProj.get(10), m14 = gameProj.get(14);
        realFar = Math.abs(m10 + 1f) > 1e-6f ? m14 / (m10 + 1f) : Float.MAX_VALUE;
        FloatBuffer proj = gpu.lodProjection(gameProj, near, far);

        mvMat.load(modelView);
        modelView.position(0);
        projMat.load(proj);
        proj.position(0);
        Matrix4f.mul(projMat, mvMat, mvpMat);
        frustum.extractPlanes(mvpMat);

        long pt = LodProf.start();
        int nVisible = 0;
        statDrawnVertices = 0;
        if (visibleSlots.length < dN)
            visibleSlots = new int[dN];
        for (int g = 0, from = 0; from < dN; g++, from += CULL_GROUP) {
            if (gMinY[g] > gMaxY[g])
                continue; // nothing to draw in it
            int group = frustum.classifyAABB(gX0[g] - eyeX, gMinY[g] - eyeY, gZ0[g] - eyeZ, gX1[g] - eyeX, gMaxY[g] - eyeY,
                    gZ1[g] - eyeZ, 1f);
            if (group < 0)
                continue;
            for (int i = from, to = Math.min(dN, from + CULL_GROUP); i < to; i++) {
                int count = dCount[i];
                if (count <= 0)
                    continue;
                if (group == 0) {
                    double x0 = dX0[i] - eyeX, z0 = dZ0[i] - eyeZ, size = dSize[i];
                    if (!frustum.testAABB(x0, dMinY[i] - eyeY, z0, x0 + size, dMaxY[i] - eyeY, z0 + size))
                        continue;
                }
                visibleSlots[nVisible++] = i;
                statDrawnVertices += count;
            }
        }
        statDrawnTiles = nVisible;
        LodProf.end(LodProf.PRE_TILES, pt);

        // Reading GL state back makes threaded drivers wait for all queued work: NeoRenderer has it already.
        pt = LodProf.start();
        for (int i = 0; i < 4; i++)
            fogColor[i] = fogColorIn.get(i);
        LodProf.end(LodProf.PRE_GL, pt);

        try {
            int[] lm = Minecraft.getMinecraft().entityRenderer.lightmapColors;
            if (lm != null && lm.length >= 256)
                for (int l = 0; l < 16; l++)
                    skyLightmap[l] = lm[l * 16];
        } catch (Throwable ignored) {
        }

        int camCx = (int) Math.floor(eyeX) >> 4, camCz = (int) Math.floor(eyeZ) >> 4;
        if (DEBUG_NO_DRAW)
            return;
        LodProf.end(LodProf.PREDRAW, pre);
        p0 = LodProf.start();
        gpu.draw(visibleSlots, nVisible, dPage, dFirst, dCount, modelView, proj,
                (float) (anchorX - eyeX), (float) (-eyeY + 0.12), (float) (anchorZ - eyeZ),
                fogColor, fogStart, fogEndGl, fogMode, fogDensity, fogOn, skyLightmap,
                anchorX >> 4, anchorZ >> 4, camCx, camCz, realFar);
        LodProf.end(LodProf.DRAW, p0);
    }

    private void shutdown() {
        LodGenerator.reset(null, EPOCHS.incrementAndGet(), dimension);
        Runnable r;
        while ((r = mainQueue.poll()) != null) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
        if (!discard)
            for (LodStore.Region reg : store.regions.values())
                saveRegion(reg);
        meshExec.shutdownNow();
        ioExec.shutdown();
        try {
            ioExec.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        if (savedChunks != null)
            savedChunks.close();
        if (gpuReady || gpuFailed)
            gpu.destroy();
        gpuReady = false;
        store.clear(t -> {});
    }

    public static List<String> debugText() {
        LodManager m = instance;
        if (m == null)
            return Collections.emptyList();
        List<String> out = new ArrayList<>();
        StringBuilder lv = new StringBuilder();
        for (int l = 0; l <= MAX_LEVEL; l++)
            if (m.statLeavesPerLevel[l] > 0)
                lv.append(" L").append(l).append(':').append(m.statLeavesPerLevel[l]);
        out.add("LOD: " + m.statDrawnTiles + "/" + m.leaves.size() + " tiles, " + m.statDrawnVertices / 3000 + "K tris, "
                + m.gpu.usedBytes() / 1024 / 1024 + "/" + m.gpu.capacityBytes() / 1024 / 1024 + "MB");
        out.add("LOD levels:" + lv + String.format(" | cost: render %.0fus cpu, %.0fus gpu, tick %.0fus | real far %.0f | real chunks %d complete, %d partial",
                m.statRenderMicros, m.gpu.gpuMicros, m.statTickMicros, m.realFar, m.statMaskFull, m.statMaskPartial));
        long gen = LodGenerator.generated.get();
        out.add("LOD data: " + m.store.tiles.size() + " tiles, " + m.store.regions.size() + " regions, samples " + m.statSamplesApplied
                + ", io " + m.ioOutstanding.get() + ", gen " + LodGenerator.queued.get() + " (" + gen + " done, "
                + (gen > 0 ? LodGenerator.generationNanos.get() / gen / 1000 : 0) + "us avg), mesh " + m.meshOutstanding.get()
                + ", fog " + (int) m.fogEnd + ", mask " + m.maskCount());
        if (turbo)
            out.add("LOD turbo: " + LodGenerator.workerCount() + " generator, " + m.meshExec.getCorePoolSize() + " mesher threads");
        return out;
    }
}
