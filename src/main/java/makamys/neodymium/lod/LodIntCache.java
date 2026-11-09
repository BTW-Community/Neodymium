package makamys.neodymium.lod;

import java.util.ArrayList;
import java.util.List;

/** Vanilla's IntCache is one static pool, unsafe once LOD threads generate biomes beside the server. */
public final class LodIntCache {
    private static final class Pool {
        int largeSize = 256;
        final List<int[]> freeSmall = new ArrayList<>(), inUseSmall = new ArrayList<>();
        final List<int[]> freeLarge = new ArrayList<>(), inUseLarge = new ArrayList<>();
    }

    private static final ThreadLocal<Pool> POOLS = ThreadLocal.withInitial(Pool::new);

    private LodIntCache() {}

    public static int[] get(int size) {
        Pool p = POOLS.get();
        int[] a;
        if (size <= 256) {
            a = p.freeSmall.isEmpty() ? new int[256] : p.freeSmall.remove(p.freeSmall.size() - 1);
            p.inUseSmall.add(a);
            return a;
        }
        if (size > p.largeSize) {
            p.largeSize = size;
            p.freeLarge.clear();
            p.inUseLarge.clear();
            a = new int[size];
        } else {
            a = p.freeLarge.isEmpty() ? new int[p.largeSize] : p.freeLarge.remove(p.freeLarge.size() - 1);
        }
        p.inUseLarge.add(a);
        return a;
    }

    public static void reset() {
        Pool p = POOLS.get();
        if (!p.freeLarge.isEmpty())
            p.freeLarge.remove(p.freeLarge.size() - 1);
        if (!p.freeSmall.isEmpty())
            p.freeSmall.remove(p.freeSmall.size() - 1);
        p.freeLarge.addAll(p.inUseLarge);
        p.freeSmall.addAll(p.inUseSmall);
        p.inUseLarge.clear();
        p.inUseSmall.clear();
    }
}
