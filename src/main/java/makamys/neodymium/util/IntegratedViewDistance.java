package makamys.neodymium.util;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import api.world.ChunkTracker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.src.AnvilChunkLoader;
import net.minecraft.src.ChunkCoordIntPair;
import net.minecraft.src.ChunkProviderServer;
import net.minecraft.src.EntityPlayer;
import net.minecraft.src.EntityPlayerMP;
import net.minecraft.src.Minecraft;
import net.minecraft.src.RegionFileCache;
import net.minecraft.src.WorldServer;

// The integrated server tracks 10 chunks around players, but Far's renderer grid is 26 chunks wide (~12.5 each way).
// The trackers cover the client's grid; chunks beyond 10 load in idle tick time and are never simulated.
public final class IntegratedViewDistance {
    private static final long TICK_BUDGET_NS = 30_000_000L, GENERATE_BEFORE_NS = 10_000_000L;

    private static double avgLoadNanos = 3_000_000;
    private static long lastTickNanos;

    private IntegratedViewDistance() {}

    public static void onServerTick(MinecraftServer server, long tickStartNanos) {
        if (server.isDedicatedServer() || server.worldServers == null)
            return;
        int target = AutoTest.VANILLA_VIEW_DISTANCE ? vanilla(server) : Math.max(vanilla(server), gridRadius());
        for (WorldServer world : server.worldServers) {
            if (world == null)
                continue;
            ViewDistanceTracker tracker = (ViewDistanceTracker) world.getChunkTracker();
            if (tracker.nd$getViewDistance() != target)
                tracker.nd$setViewDistance(target);
            loadPending(world, world.getChunkTracker(), tickStartNanos, tickStartNanos + TICK_BUDGET_NS);
        }
        lastTickNanos = System.nanoTime() - tickStartNanos;
    }

    // RenderGlobal.loadRenderers: min(400, 64 << (3 - renderDistance)) blocks wide, plus one chunk.
    private static int gridRadius() {
        int renderDistance = Math.max(0, Math.min(3, Minecraft.getMinecraft().gameSettings.renderDistance));
        int wide = Math.min(400, 64 << (3 - renderDistance)) / 16 + 1;
        return (wide + 1) / 2;
    }

    /** Called when the tracker would load a chunk: chunks beyond vanilla's distance of every player are deferred. */
    public static boolean deferLoad(ChunkTracker tracker, ChunkProviderServer provider, int x, int z) {
        WorldServer world = tracker.worldServer;
        if (world.getMinecraftServer().isDedicatedServer() || provider.chunkExists(x, z)
                || nearPlayer(world, x, z, vanilla(world.getMinecraftServer())))
            return false;
        ((ViewDistanceTracker) tracker).nd$getPending().add(key(x, z));
        return true;
    }

    /** Loaded only because of the larger tracker radius (vanilla wouldn't have it loaded). */
    public static boolean isExtension(WorldServer world, int cx, int cz) {
        ChunkTracker tracker = world.getChunkTracker();
        ViewDistanceTracker t = (ViewDistanceTracker) tracker;
        int vanilla = vanilla(world.getMinecraftServer());
        if (t.nd$getViewDistance() <= vanilla)
            return false;
        for (EntityPlayerMP p : t.nd$getPlayers())
            if (Math.abs(chunk(p.managedPosX) - cx) <= vanilla && Math.abs(chunk(p.managedPosZ) - cz) <= vanilla)
                return false;
        // Spawn chunks stay loaded anyway (as ChunkProviderServer.isSpawnChunk).
        if (world.provider.canRespawnHere() && Math.abs(cx - (world.getWorldInfo().getSpawnX() >> 4)) <= vanilla
                && Math.abs(cz - (world.getWorldInfo().getSpawnZ() >> 4)) <= vanilla)
            return false;
        return tracker.isChunkBeingWatched(cx, cz);
    }

    // Deferred chunks now near a player load right away (vanilla would have them), the rest while the tick has time.
    private static void loadPending(WorldServer world, ChunkTracker tracker, long tickStartNanos, long deadline) {
        Set<Long> pending = ((ViewDistanceTracker) tracker).nd$getPending();
        if (pending.isEmpty())
            return;
        int vanilla = vanilla(world.getMinecraftServer());
        List<long[]> now = new ArrayList<>();
        for (Iterator<Long> it = pending.iterator(); it.hasNext(); ) {
            long k = it.next();
            int x = (int) k, z = (int) (k >> 32);
            boolean watched = tracker.isChunkBeingWatched(x, z);
            if (!watched || nearPlayer(world, x, z, vanilla)) {
                it.remove();
                if (watched)
                    now.add(new long[]{x, z});
            }
        }
        for (long[] c : now)
            load(world, tracker, (int) c[0], (int) c[1]);
        // Generating a chunk can take tens of ms: at most one per tick, early in it, and not after a slow tick.
        boolean generated = lastTickNanos > GENERATE_BEFORE_NS * 2;
        Map<Long, Boolean> regions = new HashMap<>();
        for (long k : new ArrayList<>(pending)) {
            if (System.nanoTime() + (long) avgLoadNanos >= deadline)
                break;
            int x = (int) k, z = (int) (k >> 32);
            boolean saved = isSaved(world, x, z, regions);
            if (!saved && (generated || System.nanoTime() > tickStartNanos + GENERATE_BEFORE_NS))
                continue;
            pending.remove(k);
            long t0 = System.nanoTime();
            load(world, tracker, x, z);
            if (saved)
                avgLoadNanos = avgLoadNanos * 0.9 + (System.nanoTime() - t0) * 0.1;
            else
                generated = true;
        }
    }

    private static boolean isSaved(WorldServer world, int x, int z, Map<Long, Boolean> regions) {
        if (world.theChunkProviderServer.chunkExists(x, z) || !(world.theChunkProviderServer.currentChunkLoader instanceof AnvilChunkLoader loader))
            return true;
        File dir = loader.chunkSaveLocation;
        // createOrLoadRegionFile would create missing region files
        boolean region = regions.computeIfAbsent(key(x >> 5, z >> 5),
                r -> new File(new File(dir, "region"), "r." + (x >> 5) + "." + (z >> 5) + ".mca").exists());
        return region && RegionFileCache.createOrLoadRegionFile(dir, x, z).isChunkSaved(x & 31, z & 31);
    }

    // The send queue drops chunks that aren't loaded yet: queue it again.
    private static void load(WorldServer world, ChunkTracker tracker, int x, int z) {
        world.theChunkProviderServer.loadChunk(x, z);
        ViewDistanceTracker t = (ViewDistanceTracker) tracker;
        int r = t.nd$getViewDistance();
        ChunkCoordIntPair coord = new ChunkCoordIntPair(x, z);
        for (EntityPlayerMP p : t.nd$getPlayers())
            if (Math.abs(chunk(p.managedPosX) - x) <= r && Math.abs(chunk(p.managedPosZ) - z) <= r
                    && !p.chunksToBeSentToClient.contains(coord))
                p.chunksToBeSentToClient.add(coord);
    }

    private static boolean nearPlayer(WorldServer world, int x, int z, int dist) {
        for (Object o : world.playerEntities) {
            EntityPlayer p = (EntityPlayer) o;
            if (Math.abs(chunk(p.posX) - x) <= dist && Math.abs(chunk(p.posZ) - z) <= dist)
                return true;
        }
        return false;
    }

    private static int vanilla(MinecraftServer server) {
        return server.getConfigurationManager().getViewDistance();
    }

    private static int chunk(double pos) {
        return (int) Math.floor(pos / 16.0);
    }

    private static long key(int x, int z) {
        return (x & 0xFFFFFFFFL) | (long) z << 32;
    }
}
