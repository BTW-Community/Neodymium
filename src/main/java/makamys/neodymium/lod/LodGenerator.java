package makamys.neodymium.lod;

import makamys.neodymium.config.Config;
import net.minecraft.server.MinecraftServer;
import net.minecraft.src.*;

import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Produces LOD samples for terrain nobody has explored yet, on the integrated server thread (world
 * generation isn't thread-safe: the biome layers share a global int cache). Only the terrain shape and
 * biome surface blocks are generated: no caves, structures, decoration or Chunk objects, and nothing is
 * saved or added to the world.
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

    private LodGenerator() {}

    static void enqueue(long chunkKey, int requestEpoch) {
        queued.incrementAndGet();
        queue.add(new long[]{chunkKey, requestEpoch});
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
    public static void onServerTick(MinecraftServer server, long tickStartNanos) {
        long genStart = System.nanoTime();
        int before = generated.intValue();
        try {
            generate(server, tickStartNanos);
        } finally {
            if (LodProf.ENABLED) {
                long end = System.nanoTime();
                if (end - tickStartNanos > 50_000_000L)
                    System.out.println(String.format("[Neodymium LOD] slow server tick %.1f ms (ended %s): lod generation %.1f ms (%d chunks)",
                            (end - tickStartNanos) / 1e6, java.time.LocalTime.now(), (end - genStart) / 1e6, generated.intValue() - before));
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
        }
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
        while (queue.poll() != null)
            queued.decrementAndGet();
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
