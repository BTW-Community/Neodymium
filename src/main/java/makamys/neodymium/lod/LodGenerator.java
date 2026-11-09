package makamys.neodymium.lod;

import makamys.neodymium.config.Config;
import makamys.neodymium.util.AutoTest;
import net.minecraft.server.MinecraftServer;
import net.minecraft.src.*;

import java.time.LocalTime;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Produces LOD samples for terrain nobody has explored yet. Only the terrain shape and biome surface blocks
 * are generated (decoration is approximated by {@link LodDecorator}): no caves, structures or Chunk objects,
 * and nothing is saved or added to the world.
 * <p>
 * For the default world generator this runs on background threads of its own, with their own generator and
 * biome source instances (the biome layers' int cache is made per-thread by {@code IntCacheMixin}), at low
 * priority: it costs neither server ticks nor frames. Other generators run on the integrated server thread,
 * in the idle part of its ticks.
 */
public final class LodGenerator {
    private static final ConcurrentLinkedQueue<long[]> queue = new ConcurrentLinkedQueue<>();
    static final AtomicInteger queued = new AtomicInteger();
    static final AtomicLong generated = new AtomicLong();
    static final AtomicLong generationNanos = new AtomicLong();

    /** Requests from older sessions are dropped. */
    static volatile int epoch;
    static volatile int dimension;
    static volatile LodManager target;

    private static WorldServer generatorWorld;
    private static IChunkProvider generator;
    private static ChunkProviderGenerate fastGenerator;
    private static final short[] blocks = new short[32768];
    private static final byte[] metas = new byte[32768];
    private static final byte[] biomeIds = new byte[256];
    private static BiomeGenBase[] biomeBuf;
    /** Smoothed time to generate one chunk (server thread). */
    private static double avgChunkNanos = 2_000_000;

    /** The world the worker threads generate for; null when the server thread has to do it. */
    private static volatile WorldServer workerWorld;
    private static final Semaphore available = new Semaphore(0);
    /** Worker threads started so far; those beyond the current {@link #workerCount} wait. */
    private static int workersStarted;

    private LodGenerator() {}

    static void enqueue(long chunkKey, int requestEpoch) {
        queued.incrementAndGet();
        queue.add(new long[]{chunkKey, requestEpoch});
        available.release();
    }

    /**
     * As configured, or else: one thread each is left to the JVM, the client and the server; the rest (at most 4)
     * generate. They run at the lowest priority, so they only use time the game doesn't.
     */
    public static int workerCount() {
        if (AutoTest.ENABLED && Integer.getInteger("neodymium.autotest.genThreads") != null)
            return Integer.getInteger("neodymium.autotest.genThreads");
        if (Config.lodThreads > 0)
            return Config.lodThreads;
        return autoWorkerCount();
    }

    public static int autoWorkerCount() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(4, cores - 3));
    }

    /** Starts workers up to the configured count (if workers are in use). Fewer: the extra ones wait. */
    public static synchronized void applyWorkerCount() {
        if (workersStarted > 0)
            startWorkers();
    }

    private static synchronized void startWorkers() {
        for (int i = workersStarted; i < workerCount(); i++) {
            int index = i;
            Thread t = new Thread(() -> workerLoop(index), "Neodymium LOD Generator #" + (i + 1));
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            t.start();
            workersStarted = i + 1;
        }
    }

    /** Per worker thread: its own generator and biome source for the current world. */
    private static final class Worker {
        WorldServer world;
        ChunkProviderGenerate gen;
        WorldChunkManager biomes;
        final short[] blocks = new short[32768];
        final byte[] metas = new byte[32768];
        final byte[] biomeIds = new byte[256];
        BiomeGenBase[] biomeBuf;
    }

    private static void workerLoop(int index) {
        Worker w = new Worker();
        while (true) {
            try {
                while (index >= workerCount())
                    Thread.sleep(500); // fewer threads configured now
                available.acquire();
            } catch (InterruptedException e) {
                return;
            }
            long[] req = queue.poll();
            if (req == null)
                continue;
            queued.decrementAndGet();
            LodManager t = target;
            WorldServer world = workerWorld;
            int currentEpoch = epoch;
            if (t == null || world == null || (int) req[1] != currentEpoch) {
                if (world == null && t != null && (int) req[1] == currentEpoch) {
                    // The server thread generates for this world after all: hand the request back.
                    queued.incrementAndGet();
                    queue.add(req);
                }
                continue;
            }
            int cx = LodMath.chunkKeyX(req[0]), cz = LodMath.chunkKeyZ(req[0]);
            long t0 = System.nanoTime();
            LodSample s;
            try {
                if (w.world != world) {
                    w.world = world;
                    w.biomes = new WorldChunkManager(world.getSeed(), world.getWorldInfo().getTerrainType());
                    w.gen = new ChunkProviderGenerate(world, world.getSeed(), false);
                    ((LodBiomeSource) w.gen).nd$setBiomeSource(w.biomes);
                }
                s = generateFast(w.gen, w.biomes, cx, cz, w.blocks, w.metas, w.biomeIds, w);
            } catch (Throwable e) {
                e.printStackTrace();
                s = null;
            }
            generationNanos.addAndGet(System.nanoTime() - t0);
            generated.incrementAndGet();
            t.offerSample(s, req[0], currentEpoch);
        }
    }

    private static LodSample generateFast(ChunkProviderGenerate gen, WorldChunkManager biomes, int cx, int cz, short[] blocks,
                                          byte[] metas, byte[] biomeIds, Worker w) {
        gen.rand.setSeed(cx * 341873128712L + cz * 132897987541L);
        Arrays.fill(blocks, (short) 0);
        Arrays.fill(metas, (byte) 0);
        gen.generateTerrain(cx, cz, blocks, metas);
        w.biomeBuf = biomes.loadBlockGeneratorData(w.biomeBuf, cx * 16, cz * 16, 16, 16);
        gen.replaceBlocksForBiome(cx, cz, blocks, metas, w.biomeBuf);
        for (int i = 0; i < 256; i++)
            biomeIds[i] = (byte) (w.biomeBuf[i] != null ? w.biomeBuf[i].biomeID : 0);
        LodSample s = LodSampler.sampleRaw(cx, cz, blocks, metas, biomeIds, LodSample.SOURCE_GENERATED);
        LodDecorator.decorate(s);
        return s;
    }

    static void reset(LodManager manager, int newEpoch, int dim) {
        target = manager;
        dimension = dim;
        epoch = newEpoch;
    }

    /**
     * Called at the end of every server tick. Uses the idle part of the tick (keeping the whole tick
     * under ~40 of its 50 ms), at most {@code lodGenBudgetMs}.
     */
    /** Test only ({@link AutoTest}): areas to compare real and stand-in trees in. */
    public static final ConcurrentLinkedQueue<int[]> treeStatsRequests = new ConcurrentLinkedQueue<>();

    public static void onServerTick(MinecraftServer server, long tickStartNanos) {
        int[] statsReq = treeStatsRequests.poll();
        if (statsReq != null && server.worldServerForDimension(0) != null)
            treeStats(server.worldServerForDimension(0), statsReq[0], statsReq[1], statsReq[2]);
        long genStart = System.nanoTime();
        int before = generated.intValue();
        try {
            generate(server, tickStartNanos);
        } finally {
            if (LodProf.ENABLED) {
                long end = System.nanoTime();
                if (end - tickStartNanos > 50_000_000L)
                    System.out.println(String.format("[Neodymium LOD] slow server tick %.1f ms (ended %s): lod generation %.1f ms (%d chunks)",
                            (end - tickStartNanos) / 1e6, LocalTime.now(), (end - genStart) / 1e6, generated.intValue() - before));
            }
        }
    }

    private static void generate(MinecraftServer server, long tickStartNanos) {
        if (queue.isEmpty())
            return;
        LodManager t = target;
        if (t == null || !(server instanceof IntegratedServer)) {
            drain();
            return;
        }
        WorldServer world = server.worldServerForDimension(dimension);
        if (world == null) {
            drain();
            return;
        }
        if (world != generatorWorld) {
            generatorWorld = world;
            generator = null;
            fastGenerator = null;
            ensureGenerator(world);
            // The default generator runs on the worker threads; others stay on this thread.
            boolean workers = fastGenerator != null && world.getWorldChunkManager().getClass() == WorldChunkManager.class
                    && workerCount() > 0;
            workerWorld = workers ? world : null;
            if (workers) {
                startWorkers();
                available.release(queue.size());
            }
        }
        if (workerWorld == world)
            return;
        long start = System.nanoTime();
        // Only the idle part of the tick: the whole tick stays under ~35 of its 50 ms, and a chunk is only
        // started if one usually fits in what is left (a tick over 50 ms makes the server fall behind).
        long idle = 35_000_000L - (start - tickStartNanos);
        long budget = Math.min(Math.max(0, Config.lodGenBudgetMs) * 1_000_000L, Math.max(1_000_000L, idle));
        int currentEpoch = epoch;
        long[] req;
        while (System.nanoTime() - start + (long) avgChunkNanos < budget && (req = queue.poll()) != null) {
            queued.decrementAndGet();
            if ((int) req[1] != currentEpoch)
                continue;
            int cx = LodMath.chunkKeyX(req[0]), cz = LodMath.chunkKeyZ(req[0]);
            long t0 = System.nanoTime();
            LodSample s;
            try {
                s = sample(world, cx, cz);
            } catch (Throwable e) {
                e.printStackTrace();
                s = null;
            }
            long took = System.nanoTime() - t0;
            generationNanos.addAndGet(took);
            avgChunkNanos = avgChunkNanos * 0.9 + Math.min(took, 50_000_000L) * 0.1;
            generated.incrementAndGet();
            t.offerSample(s, req[0], currentEpoch);
        }
    }

    private static void drain() {
        workerWorld = null;
        generatorWorld = null;
        while (queue.poll() != null)
            queued.decrementAndGet();
    }

    /**
     * Test only: generates and populates an n x n chunk area around (cx, cz) for real, and compares its tree
     * crowns per biome with the LOD's stand-in (terrain + {@link LodDecorator}): share of columns under a
     * crown, mean crown top above the ground, and share of crowns 12+ blocks high.
     */
    private static void treeStats(WorldServer world, int cx0, int cz0, int n) {
        ensureGenerator(world);
        if (fastGenerator == null)
            return;
        // [biome][real/stand-in] -> columns, crown columns, sum of crown height, tall crowns
        long[][][] st = new long[256][2][4];
        for (int cz = cz0 - n / 2; cz < cz0 + n / 2; cz++)
            for (int cx = cx0 - n / 2; cx < cx0 + n / 2; cx++)
                for (int dz = 0; dz <= 1; dz++)
                    for (int dx = 0; dx <= 1; dx++)
                        world.getChunkFromChunkCoords(cx + dx, cz + dz); // loads, generates and populates
        for (int cz = cz0 - n / 2; cz < cz0 + n / 2; cz++) {
            for (int cx = cx0 - n / 2; cx < cx0 + n / 2; cx++) {
                LodSample real = LodSampler.sample(world.getChunkFromChunkCoords(cx, cz), LodSample.SOURCE_GENERATED);
                fastGenerator.rand.setSeed(cx * 341873128712L + cz * 132897987541L);
                Arrays.fill(blocks, (short) 0);
                Arrays.fill(metas, (byte) 0);
                fastGenerator.generateTerrain(cx, cz, blocks, metas);
                biomeBuf = world.getWorldChunkManager().loadBlockGeneratorData(biomeBuf, cx * 16, cz * 16, 16, 16);
                fastGenerator.replaceBlocksForBiome(cx, cz, blocks, metas, biomeBuf);
                for (int i = 0; i < 256; i++)
                    biomeIds[i] = (byte) (biomeBuf[i] != null ? biomeBuf[i].biomeID : 0);
                LodSample gen = LodSampler.sampleRaw(cx, cz, blocks, metas, biomeIds, LodSample.SOURCE_GENERATED);
                LodDecorator.decorate(gen);
                LodSample[] both = {real, gen};
                for (int k = 0; k < 2; k++) {
                    LodSample s = both[k];
                    for (int i = 0; i < 256; i++) {
                        long[] a = st[real.biome[i] & 255][k];
                        a[0]++;
                        if (s.groundHeight[i] < s.height[i]) {
                            int h = s.height[i] - s.groundHeight[i];
                            a[1]++;
                            a[2] += h;
                            if (h >= 12)
                                a[3]++;
                        }
                    }
                }
            }
        }
        for (int b = 0; b < 256; b++) {
            long[] r = st[b][0], g = st[b][1];
            if (r[0] < 256)
                continue;
            BiomeGenBase biome = BiomeGenBase.biomeList[b];
            System.out.println(String.format("[Neodymium LOD] tree stats %-14s columns %6d | crown cover real %5.1f%% lod %5.1f%% | mean crown height real %5.1f lod %5.1f | tall (12+) real %5.1f%% lod %5.1f%%",
                    biome != null ? biome.biomeName : "#" + b, r[0],
                    100.0 * r[1] / r[0], 100.0 * g[1] / g[0],
                    r[1] > 0 ? (double) r[2] / r[1] : 0, g[1] > 0 ? (double) g[2] / g[1] : 0,
                    r[1] > 0 ? 100.0 * r[3] / r[1] : 0, g[1] > 0 ? 100.0 * g[3] / g[1] : 0));
        }
    }

    private static LodSample sample(WorldServer world, int cx, int cz) {
        if (world.theChunkProviderServer.chunkExists(cx, cz)) {
            // Already loaded on the server: use the real thing.
            return LodSampler.sample(world.getChunkFromChunkCoords(cx, cz), LodSample.SOURCE_GENERATED);
        }
        ensureGenerator(world);
        if (fastGenerator != null) {
            fastGenerator.rand.setSeed(cx * 341873128712L + cz * 132897987541L);
            Arrays.fill(blocks, (short) 0);
            Arrays.fill(metas, (byte) 0);
            fastGenerator.generateTerrain(cx, cz, blocks, metas);
            biomeBuf = world.getWorldChunkManager().loadBlockGeneratorData(biomeBuf, cx * 16, cz * 16, 16, 16);
            fastGenerator.replaceBlocksForBiome(cx, cz, blocks, metas, biomeBuf);
            for (int i = 0; i < 256; i++)
                biomeIds[i] = (byte) (biomeBuf[i] != null ? biomeBuf[i].biomeID : 0);
            LodSample s = LodSampler.sampleRaw(cx, cz, blocks, metas, biomeIds, LodSample.SOURCE_GENERATED);
            LodDecorator.decorate(s);
            return s;
        }
        // Other world types (e.g. flat): generate a throwaway chunk with the world's own generator type.
        Chunk c = generator.provideChunk(cx, cz);
        LodSample s = LodSampler.sample(c, LodSample.SOURCE_GENERATED);
        LodDecorator.decorate(s);
        return s;
    }

    private static void ensureGenerator(WorldServer world) {
        if (generator != null || fastGenerator != null)
            return;
        IChunkProvider p = world.provider.createChunkGenerator();
        if (p != null && p.getClass() == ChunkProviderGenerate.class) {
            // Separate instance without map features: no structure bookkeeping that would grow forever.
            fastGenerator = new ChunkProviderGenerate(world, world.getSeed(), false);
        } else {
            generator = p;
        }
    }
}
