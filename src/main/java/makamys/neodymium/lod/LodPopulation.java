package makamys.neodymium.lod;

import net.minecraft.server.MinecraftServer;
import net.minecraft.src.Minecraft;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static makamys.neodymium.lod.LodMath.chunkKey;

/**
 * Which chunks the integrated server has populated (decorated: trees, snow, ice, ...), and since when.
 * <p>
 * The server sends chunks to the client before populating them; population happens once their neighbors
 * are loaded, and its changes arrive later. In between, the real terrain shows bare ground (no trees, no snow,
 * no ice). The LOD terrain keeps standing in for such chunks, and isn't resampled from them, until their
 * whole area is decorated: population writes into a 2x2 chunk area, so a chunk is final once it and its -x,
 * -z and -x-z neighbors are populated.
 * <p>
 * Only known in singleplayer (the server thread records it); in multiplayer every chunk counts as decorated.
 */
public final class LodPopulation {
    /** Time to let population changes reach the client and its meshes before showing the real chunk. */
    public static final long SETTLE_MS = 1000;

    /** Per dimension: chunk key -> time it was populated (0: populated before it was loaded). */
    private static final Map<Integer, Map<Long, Long>> populated = new ConcurrentHashMap<>();
    private static volatile MinecraftServer server;

    private LodPopulation() {}

    /** Server thread: a chunk was loaded from disk or populated. */
    public static void onPopulated(int dimension, int cx, int cz, boolean justNow) {
        MinecraftServer s = MinecraftServer.getServer();
        if (s != server) {
            populated.clear();
            server = s;
        }
        populated.computeIfAbsent(dimension, d -> new ConcurrentHashMap<>())
                .putIfAbsent(chunkKey(cx, cz), justNow ? System.currentTimeMillis() : 0L);
    }

    /**
     * Whether the area of a chunk is fully decorated, for at least {@code settleMs}. Always true without an
     * integrated server.
     */
    public static boolean isDecorated(int dimension, int cx, int cz, long settleMs) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.getIntegratedServer() == null || server == null)
            return true;
        Map<Long, Long> m = populated.get(dimension);
        if (m == null)
            return false;
        long latest = 0;
        for (int dx = -1; dx <= 0; dx++) {
            for (int dz = -1; dz <= 0; dz++) {
                Long t = m.get(chunkKey(cx + dx, cz + dz));
                if (t == null)
                    return false;
                latest = Math.max(latest, t);
            }
        }
        return latest == 0 || System.currentTimeMillis() - latest >= settleMs;
    }
}
