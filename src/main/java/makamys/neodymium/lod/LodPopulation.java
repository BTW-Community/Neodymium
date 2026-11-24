package makamys.neodymium.lod;

import net.minecraft.server.MinecraftServer;
import net.minecraft.src.Minecraft;
import net.minecraft.src.WorldServer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static makamys.neodymium.lod.LodMath.chunkKey;

// Population writes into a 2x2 chunk area: a chunk is final once it and its -x, -z, -x-z neighbors are
// populated. Only known in singleplayer; in multiplayer every chunk counts as decorated.
public final class LodPopulation {
    public static final long SETTLE_MS = 1000;

    /** chunk key -> time populated (0: before it was loaded) */
    private static final Map<Integer, Map<Long, Long>> populated = new ConcurrentHashMap<>();
    private static volatile MinecraftServer server;

    private LodPopulation() {}

    public static void onPopulated(WorldServer world, int cx, int cz, boolean justNow) {
        MinecraftServer s = world.getMinecraftServer();
        if (s != MinecraftServer.getServer())
            return; // the previous world's server, still shutting down
        if (s != server) {
            populated.clear();
            server = s;
        }
        populated.computeIfAbsent(world.provider.dimensionId, d -> new ConcurrentHashMap<>())
                .putIfAbsent(chunkKey(cx, cz), justNow ? System.currentTimeMillis() : 0L);
    }

    public static boolean isDecorated(int dimension, int cx, int cz, long settleMs) {
        MinecraftServer current = Minecraft.getMinecraft().getIntegratedServer(), known = server;
        if (current == null || known == null)
            return true;
        if (known != current)
            return false;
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
