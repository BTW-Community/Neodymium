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

/**
 * Level-of-detail rendering of distant terrain.
 * <p>
 * Pipeline: chunk columns are reduced to {@link LodSample}s (top surface per block column) from three
 * sources, cheapest first: chunks the client has loaded, chunks saved in the singleplayer world, and
 * (singleplayer) a background terrain generator on the server thread. Samples are reduced into a
 * pyramid of 16x16-cell {@link LodTile}s (cell size {@code 2^level} blocks) that is cached on disk.
 * Every few ticks a quadtree of tiles is selected around the camera: a tile is split while its cells
 * would be larger than {@code distance / lodQuality} blocks, so the on-screen size of a cell stays
 * roughly constant and detail falls off gradually with distance. Selected tiles are meshed on worker
 * threads and drawn with one multi-draw call before the real terrain, which then covers them wherever
 * real chunk meshes exist (a per-chunk mask discards LOD fragments there).
 */
public final class LodManager {
    private static LodManager instance;
    /** Debug: keep everything (incl. the pushed-out fog) but don't draw LOD terrain. */
    private static final boolean DEBUG_NO_DRAW = Boolean.getBoolean("neodymium.lod.debugNoDraw");
    private static final AtomicInteger EPOCHS = new AtomicInteger();

    private static final long SELECT_INTERVAL_MS = 400;
    private static final long REGION_EVICT_MS = 20_000;
    private static final long SAVE_INTERVAL_MS = 20_000;
    private static final int MAX_IO_OUTSTANDING = 256;
    private static final int MAX_GEN_OUTSTANDING = 192;
    private static final int MAX_MESH_OUTSTANDING = 48;
    private static final long MESH_REBUILD_MIN_MS = 750;

    private final World world;
    private final int dimension;
    private final int epoch;
    private final File cacheDir;  // null = no disk cache
    private final File saveDir;   // null = no world save access (multiplayer)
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

    /** chunk key -> time requested (ms). Negative = unavailable until -time. */
    private final HashMap<Long, Long> requested = new HashMap<>();
    private final LinkedHashSet<Long> dirtyClientChunks = new LinkedHashSet<>();

    private final List<LodTile> leaves = new ArrayList<>();
    private final List<LodTile> visible = new ArrayList<>();
    /**
     * What is drawn: the wanted {@link #leaves}, except where a leaf has no usable mesh yet. There its parent
     * (or its children) is drawn instead, so moving never opens holes while finer tiles are built.
     */
    private final List<LodTile> drawTiles = new ArrayList<>();
    private long lastFogNanos;
    private final FrustumHelper frustum = new FrustumHelper();
    private final Matrix4f mvMat = new Matrix4f(), projMat = new Matrix4f(), mvpMat = new Matrix4f();
    private final FloatBuffer fogColorBuf = BufferUtils.createFloatBuffer(16);
    private final float[] fogColor = new float[4];

    private double camX, camY, camZ;
    /** Distance of the real terrain's far clipping plane (last frame). */
    private float realFar = Float.MAX_VALUE;
    private double lastSelectX = Double.NaN, lastSelectZ;
    private long lastSelectMs, lastEvictMs, lastSaveMs;
    private int anchorX, anchorZ;
    private boolean frameDrawn;
    /** Distance up to which LOD terrain has data; the fog is pushed out to (at most) here. */
    private float coverage, fogEnd = -1;

    // Stats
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
        this.canGenerate = canGenerate;
        this.store = new LodStore(this::loadRegion);
        this.ioExec = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new PriorityBlockingQueue<>(), daemon("Neodymium LOD IO"));
        int meshThreads = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 3));
        this.meshExec = new ThreadPoolExecutor(meshThreads, meshThreads, 30, TimeUnit.SECONDS, new PriorityBlockingQueue<>(), daemon("Neodymium LOD Mesher"));
        LodGenerator.reset(this, epoch, dimension);
    }

    private static ThreadFactory daemon(String name) {
        AtomicInteger n = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + " #" + n.incrementAndGet());
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        };
    }

    // ------------------------------------------------------------------------------------------------
    // Static facade used by hooks
    // ------------------------------------------------------------------------------------------------

    public static LodManager get() {
        return instance;
    }

    public static boolean isActive() {
        return instance != null && Config.lodEnabled;
    }

    /** Called when the player's world changes (null = left the world). Client thread. */
    public static void onWorldChanged(World newWorld) {
        if (instance != null) {
            instance.shutdown();
            instance = null;
        }
        if (newWorld == null || !Config.lodEnabled || newWorld.provider == null || newWorld.provider.hasNoSky)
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
        File cache = Config.lodDiskCache
                ? new File(mc.mcDataDir, "neodymium-lod" + File.separator + key + File.separator + "DIM" + newWorld.provider.dimensionId)
                : null;
        instance = new LodManager(newWorld, cache, saveDir, canGenerate);
    }

    /** Deletes caches of worlds with this folder name but another seed (and the old, seedless layout). */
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
        if (instance != null)
            instance.frameDrawn = false;
    }

    public static void onClientTickStatic() {
        LodManager m = instance;
        if (m != null && Config.lodEnabled) {
            long t0 = System.nanoTime();
            m.tick();
            m.statTickMicros = m.statTickMicros * 0.95 + (System.nanoTime() - t0) / 1000.0 * 0.05;
        }
    }

    /** A chunk on the client changed (received, or a section was rebuilt). */
    public static void markClientChunkDirty(int cx, int cz) {
        if (instance != null)
            instance.dirtyClientChunks.add(chunkKey(cx, cz));
    }

    /** Whether a real (full detail) chunk mesh exists for this chunk column. */
    public static void setChunkMask(int cx, int cz, boolean hasMesh) {
        LodManager m = instance;
        if (m == null)
            return;
        int i = (cz & 255) << 8 | (cx & 255);
        byte v = (byte) (hasMesh ? 255 : 0); // R8 texture: 255 reads as 1.0 in the shader
        if (m.gpu.mask[i] != v) {
            m.gpu.mask[i] = v;
            m.gpu.maskDirty = true;
        }
    }

    /**
     * Whether (x, z) lies in a chunk without any block data, as seen by a chunk section being rebuilt:
     * missing, the empty placeholder, or created but not filled yet (no storage sections at all).
     */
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

    /**
     * Whether all 8 neighbors of a chunk have block data on the client. Lighting at the edge of the loaded
     * area isn't settled (light can't come in from missing chunks), so the outer ring is left to the LOD.
     */
    public static boolean hasNeighborData(int cx, int cz) {
        World w = Minecraft.getMinecraft().theWorld;
        if (w == null)
            return true;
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
    private int statMaskFull, statMaskPartial;

    /** Called before the real chunks to draw this frame are collected. */
    public static void beginFrameMask() {
        LodManager m = instance;
        if (m != null)
            Arrays.fill(m.frameMask, (byte) 0);
    }

    /** A real chunk is drawn this frame: the LOD terrain under it is hidden. */
    public static void markRealChunkDrawn(int cx, int cz, boolean complete) {
        LodManager m = instance;
        if (m == null)
            return;
        int i = (cz & 255) << 8 | (cx & 255);
        if (complete)
            m.frameMask[i] = (byte) 255;
        else if (m.frameMask[i] == 0)
            m.frameMask[i] = 1; // drawn, but not all sections built yet (debug count only)
    }

    /** Makes the mask exactly the real chunks drawn this frame (uploaded only if it changed). */
    public static void endFrameMask() {
        LodManager m = instance;
        if (m == null)
            return;
        int full = 0, partial = 0;
        for (int i = 0; i < m.frameMask.length; i++) {
            byte v = m.frameMask[i];
            if (v == (byte) 255)
                full++;
            else if (v == 1) {
                partial++;
                m.frameMask[i] = 0;
            }
        }
        m.statMaskFull = full;
        m.statMaskPartial = partial;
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
        return gpu.mask[(cz & 255) << 8 | (cx & 255)] != 0;
    }

    /**
     * Called at the end of EntityRenderer.setupFog. Pushes normal distance fog out to the LOD distance
     * (only as far as LOD terrain actually has data), leaving special fogs (water, lava, blindness, void,
     * sky) alone.
     */
    public static void adjustFog(int fogType, float farPlaneDistance) {
        LodManager m = instance;
        if (m == null || !Config.lodEnabled || fogType < 0 || m.fogEnd <= 0)
            return;
        if (GL11.glGetInteger(GL11.GL_FOG_MODE) != GL11.GL_LINEAR)
            return;
        float end = GL11.glGetFloat(GL11.GL_FOG_END);
        if (end < farPlaneDistance * 0.9f || m.fogEnd <= end)
            return;
        // Start the fog early (vanilla uses 25% of the far plane) for some atmospheric perspective.
        GL11.glFogf(GL11.GL_FOG_START, m.fogEnd * 0.3f);
        GL11.glFogf(GL11.GL_FOG_END, m.fogEnd);
    }

    // ------------------------------------------------------------------------------------------------
    // Data flow
    // ------------------------------------------------------------------------------------------------

    /** Hands a finished sample (or null = unavailable) from any thread to the client thread. */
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
        if (!LodColors.isReady())
            LodColors.ensureBuilt();
        int[] colors = new int[256], aux = new int[256], groundColor = new int[256];
        short[] top = new short[256], side = new short[256], groundHeight = new short[256];
        for (int i = 0; i < 256; i++) {
            if (s.height[i] <= 0)
                continue;
            int biome = s.biome[i] & 255;
            int id = s.block[i], meta = s.meta[i] & 15;
            top[i] = (short) (id << 4 | meta);
            side[i] = (short) (s.sideBlock[i] << 4 | (s.sideMeta[i] & 15));
            groundHeight[i] = s.groundHeight[i];
            groundColor[i] = s.groundHeight[i] < s.height[i]
                    ? LodColors.topColor(s.groundBlock[i], s.groundMeta[i] & 15, biome) : 0;
            if (s.depth[i] > 0) {
                // Water: composite like the real translucent water over its (depth-lit) floor.
                int floor = LodColors.floorColor(s.depth[i], s.floorBlock[i], s.floorMeta[i] & 15, biome);
                colors[i] = LodColors.waterColor(biome, floor);
                aux[i] = floor;
            } else {
                colors[i] = LodColors.topColor(id, meta, biome);
                if (LodSampler.isTree(id) || LodSampler.isTree(s.sideBlock[i])) {
                    // Real tree crowns look a little less saturated from afar (trunks, shadows, holes).
                    colors[i] = LodColors.desaturate(colors[i], 0.12f);
                }
                boolean snowyGrass = Block.snow != null && id == Block.snow.blockID && Block.blocksList[s.sideBlock[i]] instanceof BlockGrass;
                aux[i] = snowyGrass ? LodColors.snowySideColor() : LodColors.sideColor(s.sideBlock[i], s.sideMeta[i] & 15, biome);
                if (LodSampler.isTree(s.sideBlock[i]))
                    aux[i] = LodColors.desaturate(aux[i], 0.12f);
            }
        }
        int minLevel = 0;
        if (s.source != LodSample.SOURCE_CLIENT) {
            // Far-away samples only matter for the coarse levels displayed there.
            double d = distToSquare(camX, camZ, s.chunkX << 4, s.chunkZ << 4, 16);
            minLevel = Math.max(0, displayLevel(d) - 1);
        }
        store.applySample(s, colors, aux, top, side, groundHeight, groundColor, minLevel, System.currentTimeMillis());
        statSamplesApplied++;
    }

    /** The tile level that the selection shows at the given distance. */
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
        submitIO(0, () -> {
            List<LodRegionIO.TileData> data;
            try {
                data = LodRegionIO.read(dir, r.level, r.rx, r.rz);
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
        submitIO(1, () -> {
            try {
                LodRegionIO.write(dir, r.level, r.rx, r.rz, snapshot);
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
        File dir = saveDir;
        int myEpoch = epoch;
        boolean gen = canGenerate && Config.lodGenerate;
        submitIO(10 + priority, () -> {
            try {
                LodSample s = readSavedChunk(dir, cx, cz);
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

    private static LodSample readSavedChunk(File saveDir, int cx, int cz) throws Exception {
        // Don't let RegionFileCache create empty region files for regions that don't exist yet.
        File region = new File(saveDir, "region" + File.separator + "r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
        if (!region.isFile())
            return null;
        DataInputStream in = RegionFileCache.getChunkInputStream(saveDir, cx, cz);
        if (in == null)
            return null;
        try {
            NBTTagCompound root = CompressedStreamTools.read(in);
            if (root == null || !root.hasKey("Level"))
                return null;
            NBTTagCompound level = root.getCompoundTag("Level");
            if (!level.hasKey("Sections"))
                return null;
            LodSample s = LodSampler.sampleNBT(level, cx, cz, LodSample.SOURCE_DISK);
            if (!level.getBoolean("TerrainPopulated"))
                LodDecorator.decorate(s); // saved, but trees and snow not placed yet
            return s;
        } finally {
            in.close();
        }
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

    // ------------------------------------------------------------------------------------------------
    // Client tick: apply results, select tiles, request data and meshes
    // ------------------------------------------------------------------------------------------------

    private void tick() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld != world || mc.renderViewEntity == null)
            return;
        camX = mc.renderViewEntity.posX;
        camY = mc.renderViewEntity.posY;
        camZ = mc.renderViewEntity.posZ;
        long now = System.currentTimeMillis();

        long deadline = System.nanoTime() + 4_000_000L;
        Runnable r;
        while (System.nanoTime() < deadline && (r = mainQueue.poll()) != null)
            r.run();

        processDirtyClientChunks(System.nanoTime() + 2_000_000L);

        boolean moved = Double.isNaN(lastSelectX) || Math.abs(camX - lastSelectX) > 24 || Math.abs(camZ - lastSelectZ) > 24;
        if (moved || now - lastSelectMs > SELECT_INTERVAL_MS) {
            updateAnchor();
            select(now);
            requestData(now);
            lastSelectMs = now;
            lastSelectX = camX;
            lastSelectZ = camZ;
        }
        requestMeshes(now);

        if (now - lastEvictMs > 2000) {
            evict(now);
            lastEvictMs = now;
        }
        if (now - lastSaveMs > SAVE_INTERVAL_MS) {
            for (LodStore.Region reg : store.regions.values())
                saveRegion(reg);
            lastSaveMs = now;
        }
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
            if (c == null || c.isEmpty())
                continue;
            applySample(LodSampler.sample(c, LodSample.SOURCE_CLIENT));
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
            }
        }
    }

    private void select(long now) {
        leaves.clear();
        Arrays.fill(statLeavesPerLevel, 0);
        double maxDist = Config.lodDistance * 16.0;
        int top = MAX_LEVEL;
        int size = tileSizeBlocks(top);
        int minTx = (int) Math.floor((camX - maxDist) / size), maxTx = (int) Math.floor((camX + maxDist) / size);
        int minTz = (int) Math.floor((camZ - maxDist) / size), maxTz = (int) Math.floor((camZ + maxDist) / size);
        for (int tx = minTx; tx <= maxTx; tx++)
            for (int tz = minTz; tz <= maxTz; tz++)
                visit(top, tx, tz, maxDist, now);
        leaves.sort(Comparator.comparingDouble(this::tileDistance));

        // What to draw, and how far out the LOD terrain has no holes (the fog follows that).
        drawTiles.clear();
        holeDist = maxDist;
        for (int tx = minTx; tx <= maxTx; tx++)
            for (int tz = minTz; tz <= maxTz; tz++)
                drawSelect(top, tx, tz, maxDist, now, false);
        coverage = (float) holeDist;
    }

    private double holeDist;

    /** A tile can be drawn: it has a mesh of mostly exact data (or real chunks cover it). */
    private static boolean ready(LodTile t) {
        if (t == null)
            return false;
        if (t.covered)
            return true;
        return t.hasMesh() && t.meshedVersion >= 0 && t.meshGood;
    }

    private void touch(LodTile t, long now) {
        t.lastUsedMs = now;
        LodStore.Region r = store.regions.get(regionKeyOf(t.level, t.tx, t.tz));
        if (r != null)
            r.lastUsedMs = now;
    }

    /**
     * Mirrors {@link #visit}: adds what to draw for this subtree to {@link #drawTiles}. Returns whether the
     * subtree is fully drawn. A leaf that isn't ready falls back to its children (if they are), a subtree
     * that isn't complete to this tile (if it is ready). Holes are only counted where no ancestor can stand in.
     */
    private boolean drawSelect(int level, int tx, int tz, double maxDist, long now, boolean ancestorReady) {
        int size = tileSizeBlocks(level);
        double d = distToSquare(camX, camZ, (double) tx * size, (double) tz * size, size);
        if (d > maxDist)
            return true;
        LodTile t = store.tiles.get(tileKey(level, tx, tz));
        if (t != null)
            t.covered = level <= 3 && t.waterCells == 0 && withinRealFar(t) && fullyMasked(t);
        boolean selfReady = ready(t);
        boolean split = level > 0 && d < (double) Config.lodQuality * (1 << level);
        if (!split) {
            if (selfReady) {
                add(t);
                return true;
            }
            // Not built yet: the finer tiles may still be there (when moving away).
            if (level > 0) {
                LodTile[] kids = new LodTile[4];
                boolean all = true;
                for (int k = 0; k < 4; k++) {
                    kids[k] = store.tiles.get(tileKey(level - 1, tx * 2 + (k & 1), tz * 2 + (k >> 1)));
                    all &= ready(kids[k]);
                }
                if (all) {
                    for (LodTile c : kids) {
                        touch(c, now);
                        add(c);
                    }
                    return true;
                }
            }
            if (!ancestorReady) {
                // Nothing better to show: whatever mesh there is (e.g. of provisional data).
                if (t != null && t.hasMesh() && t.meshedVersion >= 0) {
                    add(t);
                    if (t.known < CELL_COUNT / 2)
                        holeDist = Math.min(holeDist, d);
                } else {
                    holeDist = Math.min(holeDist, d);
                }
            }
            return false;
        }
        int mark = drawTiles.size();
        boolean all = true;
        for (int a = 0; a < 2; a++)
            for (int b = 0; b < 2; b++)
                all &= drawSelect(level - 1, tx * 2 + a, tz * 2 + b, maxDist, now, ancestorReady || selfReady);
        if (all)
            return true;
        if (selfReady) {
            // Some finer tile isn't ready: show this one until all are.
            while (drawTiles.size() > mark)
                drawTiles.remove(drawTiles.size() - 1);
            touch(t, now);
            add(t);
            return true;
        }
        return false;
    }

    private void add(LodTile t) {
        if (!t.covered && t.gpuVertexCount > 0)
            drawTiles.add(t);
    }

    private void visit(int level, int tx, int tz, double maxDist, long now) {
        int size = tileSizeBlocks(level);
        double d = distToSquare(camX, camZ, (double) tx * size, (double) tz * size, size);
        if (d > maxDist)
            return;
        if (level > 0 && d < (double) Config.lodQuality * (1 << level)) {
            for (int a = 0; a < 2; a++)
                for (int b = 0; b < 2; b++)
                    visit(level - 1, tx * 2 + a, tz * 2 + b, maxDist, now);
            return;
        }
        LodTile t = store.getOrCreate(level, tx, tz, now);
        if (t.known < CELL_COUNT)
            store.seedFromParent(t, now);
        LodStore.Region r = store.regions.get(regionKeyOf(level, tx, tz));
        if (r != null)
            r.lastUsedMs = now;
        // Tiles entirely under drawn real chunks are skipped.
        t.covered = level <= 3 && t.waterCells == 0 && withinRealFar(t) && fullyMasked(t);
        leaves.add(t);
        statLeavesPerLevel[level]++;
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

    /** Whether all of the tile is nearer than the real far clipping plane (so real chunks there are visible). */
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

    /**
     * Requests missing samples in passes: first one sample per tile, then a 2x2 grid, 4x4, ... (see
     * {@link LodStore#strideOf}). Within a pass, nearer tiles go first. Since tiles get bigger with
     * distance, this roughly orders requests by on-screen error: the whole view fills in coarsely within
     * seconds and is then refined.
     */
    private void requestData(long now) {
        requested.values().removeIf(v -> v >= 0 ? now - v > 60_000 : now > -v);

        int[] budget = {MAX_IO_OUTSTANDING - ioOutstanding.get(), 64};
        boolean genFull = LodGenerator.queued.get() >= MAX_GEN_OUTSTANDING;
        for (int pass = 0; pass <= 4; pass++) {
            for (LodTile t : leaves) {
                if ((budget[0] <= 0 || genFull) && budget[1] <= 0)
                    return;
                if (t.covered || t.isCompleteFor())
                    continue;
                LodStore.Region r = store.regions.get(regionKeyOf(t.level, t.tx, t.tz));
                if (r == null || r.state != LodStore.REGION_LOADED)
                    continue; // wait for the disk cache first
                int level = t.level;
                int grid = level <= 4 ? 1 << level : CELLS;
                if (pass > Integer.numberOfTrailingZeros(grid))
                    continue;
                int stride = grid >> pass;
                double dist = tileDistance(t);
                for (int b = 0; b < grid; b += stride) {
                    for (int a = 0; a < grid; a += stride) {
                        if (pass > 0 && a % (stride * 2) == 0 && b % (stride * 2) == 0)
                            continue; // belongs to an earlier pass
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
                        request(cx, cz, pass * 1_000_000L + (long) dist, budget, genFull);
                    }
                }
            }
        }
    }

    private void request(int cx, int cz, long priority, int[] budget, boolean genFull) {
        long key = chunkKey(cx, cz);
        if (requested.containsKey(key))
            return;
        if (budget[1] > 0) {
            Chunk c = world.getChunkFromChunkCoords(cx, cz);
            if (c != null && !c.isEmpty()) {
                applySample(LodSampler.sample(c, LodSample.SOURCE_CLIENT));
                budget[1]--;
                return;
            }
        }
        if (budget[0] <= 0 || genFull)
            return;
        requestChunk(cx, cz, priority);
        budget[0]--;
    }

    /** Whether any cell in the block lacks exact data. */
    private static boolean cellsInexact(LodTile t, int i0, int j0, int n) {
        for (int j = j0; j < j0 + n; j++)
            for (int i = i0; i < i0 + n; i++)
                if ((t.flags[j * CELLS + i] & LodTile.CENTER) == 0)
                    return true;
        return false;
    }

    private void requestMeshes(long now) {
        if (!gpuReady)
            return;
        for (LodTile t : leaves) {
            if (meshOutstanding.get() >= MAX_MESH_OUTSTANDING)
                break;
            if (t.covered || t.known == 0 || t.meshPending || t.meshInputVersion == t.meshedVersion)
                continue;
            if (t.hasMesh() && now - t.lastMeshBuildMs < MESH_REBUILD_MIN_MS)
                continue;
            LodStore.Region r = store.regions.get(regionKeyOf(t.level, t.tx, t.tz));
            if (r == null || r.state != LodStore.REGION_LOADED)
                continue;
            t.meshPending = true;
            t.lastMeshBuildMs = now;
            LodMesher.Input in = new LodMesher.Input(t, LodMesher.gatherEdges(store, t), anchorX, anchorZ);
            meshOutstanding.incrementAndGet();
            meshExec.execute(new PTask((long) tileDistance(t), seq.incrementAndGet(), () -> {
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
        long deadline = System.nanoTime() + 3_000_000L;
        int bytes = 0;
        LodMesher.Result res;
        while (bytes < 8 << 20 && System.nanoTime() < deadline && (res = meshResults.poll()) != null) {
            LodTile t = store.tiles.get(res.key);
            if (t == null)
                continue;
            t.meshPending = false;
            if (res.anchorX != anchorX || res.anchorZ != anchorZ) {
                t.meshedVersion = -1;
                continue;
            }
            if (gpu.upload(t, res)) {
                t.meshedVersion = res.version;
                t.meshGood = res.good;
                bytes += res.data.length;
            }
        }
    }

    private void evict(long now) {
        List<LodStore.Region> old = new ArrayList<>();
        for (LodStore.Region r : store.regions.values()) {
            if (r.state != LodStore.REGION_LOADED)
                continue;
            long last = r.lastUsedMs;
            for (LodTile t : r.tiles)
                last = Math.max(last, t.lastUsedMs);
            r.lastUsedMs = last;
            if (now - last > REGION_EVICT_MS)
                old.add(r);
        }
        for (LodStore.Region r : old) {
            saveRegion(r);
            store.removeRegion(r, t -> {
                if (gpuReady)
                    gpu.release(t);
            });
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Rendering
    // ------------------------------------------------------------------------------------------------

    /**
     * Draws LOD terrain. Called by the chunk renderer before it draws pass 0, with the game's
     * model-view (rotation only) and projection matrices and the eye position.
     */
    public static void render(FloatBuffer modelView, FloatBuffer gameProj, double eyeX, double eyeY, double eyeZ) {
        LodManager m = instance;
        if (m == null || !Config.lodEnabled || m.frameDrawn)
            return;
        long t0 = System.nanoTime();
        m.renderImpl(modelView, gameProj, eyeX, eyeY, eyeZ);
        m.statRenderMicros = m.statRenderMicros * 0.95 + (System.nanoTime() - t0) / 1000.0 * 0.05;
    }

    private void renderImpl(FloatBuffer modelView, FloatBuffer gameProj, double eyeX, double eyeY, double eyeZ) {
        if (frameDrawn)
            return;
        frameDrawn = true;
        if (!gpuReady) {
            if (gpuFailed)
                return;
            gpuReady = gpu.init();
            gpuFailed = !gpuReady;
            if (!gpuReady)
                return;
        }
        LodColors.ensureBuilt();
        processMeshResults();

        // Fog distance follows the LOD coverage, smoothly.
        float maxEnd = Config.lodDistance * 16f;
        float target = Math.min(maxEnd, coverage);
        long nowNanos = System.nanoTime();
        float dt = lastFogNanos == 0 ? 0f : Math.min(0.1f, (nowNanos - lastFogNanos) / 1e9f);
        lastFogNanos = nowNanos;
        if (fogEnd < 0) {
            fogEnd = target;
        } else if (target > fogEnd) {
            // Out: up to half the distance per second. In: slower, so short-lived gaps don't pump the fog.
            fogEnd = Math.min(target, fogEnd + Math.max(64f, fogEnd * 0.5f) * dt);
        } else {
            fogEnd = Math.max(target, fogEnd - Math.max(32f, fogEnd * 0.2f) * dt);
        }

        float near = 8f, far = maxEnd * 1.3f + 256f;
        // The real terrain's far clipping plane: past it, real chunks are clipped away, so the LOD must
        // show there even where the mask says a real chunk exists.
        float m10 = gameProj.get(10), m14 = gameProj.get(14);
        realFar = Math.abs(m10 + 1f) > 1e-6f ? m14 / (m10 + 1f) : Float.MAX_VALUE;
        FloatBuffer proj = gpu.lodProjection(gameProj, near, far);

        mvMat.load(modelView);
        modelView.position(0);
        projMat.load(proj);
        proj.position(0);
        Matrix4f.mul(projMat, mvMat, mvpMat);
        frustum.extractPlanes(mvpMat);

        visible.clear();
        statDrawnVertices = 0;
        for (LodTile t : drawTiles) {
            if (t.covered || t.gpuVertexCount <= 0)
                continue;
            int size = tileSizeBlocks(t.level);
            double x0 = (double) t.tx * size - eyeX, z0 = (double) t.tz * size - eyeZ;
            if (!frustum.testAABB(x0, t.meshMinY - eyeY, z0, x0 + size, t.meshMaxY - eyeY, z0 + size))
                continue;
            visible.add(t);
            statDrawnVertices += t.gpuVertexCount;
        }
        statDrawnTiles = visible.size();

        fogColorBuf.clear();
        GL11.glGetFloat(GL11.GL_FOG_COLOR, fogColorBuf);
        for (int i = 0; i < 4; i++)
            fogColor[i] = fogColorBuf.get(i);
        float fogStart = GL11.glGetFloat(GL11.GL_FOG_START);
        float fogEndGl = GL11.glGetFloat(GL11.GL_FOG_END);
        int fogMode = GL11.glGetInteger(GL11.GL_FOG_MODE);
        float fogDensity = GL11.glGetFloat(GL11.GL_FOG_DENSITY);
        boolean fogOn = GL11.glIsEnabled(GL11.GL_FOG);

        int sky = 0xFFFFFF;
        try {
            int[] lm = Minecraft.getMinecraft().entityRenderer.lightmapColors;
            if (lm != null && lm.length > 240)
                sky = lm[240];
        } catch (Throwable ignored) {
        }

        int camCx = (int) Math.floor(eyeX) >> 4, camCz = (int) Math.floor(eyeZ) >> 4;
        if (DEBUG_NO_DRAW)
            return;
        gpu.draw(visible, modelView, proj,
                (float) (anchorX - eyeX), (float) (-eyeY + 0.12), (float) (anchorZ - eyeZ),
                fogColor, fogStart, fogEndGl, fogMode, fogDensity, fogOn, sky,
                anchorX >> 4, anchorZ >> 4, camCx, camCz, realFar);
    }

    // ------------------------------------------------------------------------------------------------

    private void shutdown() {
        LodGenerator.reset(null, EPOCHS.incrementAndGet(), dimension);
        // Apply what already arrived, then save everything.
        Runnable r;
        while ((r = mainQueue.poll()) != null) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
        for (LodStore.Region reg : store.regions.values())
            saveRegion(reg);
        meshExec.shutdownNow();
        ioExec.shutdown();
        try {
            ioExec.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        if (gpuReady)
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
        return out;
    }
}
