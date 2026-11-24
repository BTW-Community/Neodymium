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

// Samples (terrain and surface only) for unexplored terrain: default worlds on low-priority worker threads,
// other world types in the idle part of server ticks.
public final class LodGenerator {
    private static final ConcurrentLinkedQueue<long[]> queue = new ConcurrentLinkedQueue<>();
    static final AtomicInteger queued = new AtomicInteger();
    static final AtomicLong generated = new AtomicLong();
    static final AtomicLong generationNanos = new AtomicLong();

    /** What is being generated for. Requests and samples of another world's target must never reach it. */
    private static final class Target {
        final LodManager manager;
        final int epoch, dimension;

        Target(LodManager manager, int epoch, int dimension) {
            this.manager = manager;
            this.epoch = epoch;
            this.dimension = dimension;
        }
    }

    private static final class WorkerSource {
        final Target target;
        final WorldServer world;

        WorkerSource(Target target, WorldServer world) {
            this.target = target;
            this.world = world;
        }
    }

    private static volatile Target target;
    /** Set on the server thread; only valid for its own target. */
    private static volatile WorkerSource workerSource;
    private static Target preparedFor;

    private static WorldServer generatorWorld;
    private static IChunkProvider generator;
    private static ChunkProviderGenerate fastGenerator;
    private static final short[] blocks = new short[32768];
    private static final byte[] metas = new byte[32768];
    private static final byte[] biomeIds = new byte[256];
    private static BiomeGenBase[] biomeBuf;
    private static double avgChunkNanos = 2_000_000;

    private static final Semaphore available = new Semaphore(0);
    private static int workersStarted;

    private LodGenerator() {}

    static void enqueue(long chunkKey, int requestEpoch) {
        queued.incrementAndGet();
        queue.add(new long[]{chunkKey, requestEpoch});
        available.release();
    }

    public static int workerCount() {
        if (AutoTest.ENABLED && Integer.getInteger("neodymium.autotest.genThreads") != null)
            return Integer.getInteger("neodymium.autotest.genThreads");
        int n = Config.lodThreads > 0 ? Config.lodThreads : autoWorkerCount();
        if (LodManager.isTurbo()) // all but one core: the lowest priority leaves the main thread its share
            n = Math.max(n, Runtime.getRuntime().availableProcessors() - 1);
        return n;
    }

    public static int autoWorkerCount() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(1, Math.min(4, cores - 3));
    }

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
                    Thread.sleep(500);
                available.acquire();
            } catch (InterruptedException e) {
                return;
            }
            generateOne(w);
        }
    }

    /** Client thread only: its own generator state. */
    private static final Worker callerWorker = new Worker();

    /** Turbo: the calling (client) thread generates queued chunks as well, until the deadline. */
    static void helpGenerate(long deadline) {
        WorkerSource s = workerSource;
        if (s == null || s.target != target)
            return; // generated in server ticks: not thread-safe to do here
        while (System.nanoTime() < deadline && available.tryAcquire())
            generateOne(callerWorker);
    }

    private static void generateOne(Worker w) {
        long[] req = queue.poll();
        if (req == null)
            return;
        queued.decrementAndGet();
        Target t = target;
        WorkerSource source = workerSource;
        if (t == null || (int) req[1] != t.epoch)
            return;
        if (source == null || source.target != t) {
            queued.incrementAndGet();
            queue.add(req);
            return;
        }
        WorldServer world = source.world;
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
        t.manager.offerSample(s, req[0], t.epoch);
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
        // Before the new target: the server thread may set its source right away.
        workerSource = null;
        target = manager == null ? null : new Target(manager, newEpoch, dim);
    }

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
        Target t = target;
        if (t == null || !(server instanceof IntegratedServer)) {
            drain();
            return;
        }
        if (server != Minecraft.getMinecraft().getIntegratedServer())
            return; // the previous world's server, still shutting down
        WorldServer world = server.worldServerForDimension(t.dimension);
        if (world == null) {
            drain();
            return;
        }
        if (t != preparedFor) {
            preparedFor = t;
            ensureGenerator(world);
            boolean workers = fastGenerator != null && world.getWorldChunkManager().getClass() == WorldChunkManager.class
                    && workerCount() > 0;
            workerSource = workers ? new WorkerSource(t, world) : null;
            if (workers) {
                startWorkers();
                available.release(queue.size());
            }
        }
        WorkerSource source = workerSource;
        if (source != null && source.target == t)
            return;
        long start = System.nanoTime();
        // Idle part of the tick only: keep it under ~35 ms (over 50 ms the server falls behind).
        long idle = 35_000_000L - (start - tickStartNanos);
        long budget = LodManager.isTurbo() ? Math.max(1_000_000L, idle)
                : Math.min(Math.max(0, Config.lodGenBudgetMs) * 1_000_000L, Math.max(1_000_000L, idle));
        long[] req;
        while (System.nanoTime() - start + (long) avgChunkNanos < budget && (req = queue.poll()) != null) {
            queued.decrementAndGet();
            if ((int) req[1] != t.epoch)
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
            t.manager.offerSample(s, req[0], t.epoch);
        }
    }

    private static void drain() {
        workerSource = null;
        preparedFor = null;
        generatorWorld = null;
        generator = null;
        fastGenerator = null;
        while (queue.poll() != null)
            queued.decrementAndGet();
    }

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
                        world.getChunkFromChunkCoords(cx + dx, cz + dz);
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
                        if (s.ground.height[i] < s.height[i]) {
                            int h = s.height[i] - s.ground.height[i];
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
        Chunk c = generator.provideChunk(cx, cz);
        LodSample s = LodSampler.sample(c, LodSample.SOURCE_GENERATED);
        LodDecorator.decorate(s);
        return s;
    }

    private static void ensureGenerator(WorldServer world) {
        if (generatorWorld == world && (generator != null || fastGenerator != null))
            return;
        generatorWorld = world;
        generator = null;
        fastGenerator = null;
        IChunkProvider p = world.provider.createChunkGenerator();
        if (p != null && p.getClass() == ChunkProviderGenerate.class) {
            // No map features: their structure bookkeeping would grow forever.
            fastGenerator = new ChunkProviderGenerate(world, world.getSeed(), false);
        } else {
            generator = p;
        }
    }
}
