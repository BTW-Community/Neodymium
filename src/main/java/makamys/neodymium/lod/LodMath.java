package makamys.neodymium.lod;

/** Tile (tx, tz) at level L: 16x16 cells of 2^L blocks, covering chunks [tx << L, (tx + 1) << L). */
public final class LodMath {
    public static final int CELLS = 16;
    public static final int CELL_COUNT = CELLS * CELLS;
    /** Tiles of up to 65536 blocks: cells stay as coarse as lodQuality allows out to the furthest lodDistance (16384 chunks). */
    public static final int MAX_LEVEL = 12;
    public static final int REGION_SHIFT = 4;

    private LodMath() {}

    public static long tileKey(int level, int tx, int tz) {
        return ((long) level << 58) | ((tx & 0x1FFFFFFFL) << 29) | (tz & 0x1FFFFFFFL);
    }

    public static int keyLevel(long key) {
        return (int) (key >>> 58);
    }

    public static int keyX(long key) {
        return (int) (((key >>> 29) & 0x1FFFFFFFL) << 35 >> 35);
    }

    public static int keyZ(long key) {
        return (int) ((key & 0x1FFFFFFFL) << 35 >> 35);
    }

    public static long chunkKey(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    public static int chunkKeyX(long key) {
        return (int) (key >> 32);
    }

    public static int chunkKeyZ(long key) {
        return (int) key;
    }

    public static long regionKeyOf(int level, int tx, int tz) {
        return tileKey(level, tx >> REGION_SHIFT, tz >> REGION_SHIFT);
    }

    public static int tileSizeBlocks(int level) {
        return CELLS << level;
    }

    public static double distToSquare(double px, double pz, double x0, double z0, double size) {
        double dx = Math.max(0, Math.max(x0 - px, px - (x0 + size)));
        double dz = Math.max(0, Math.max(z0 - pz, pz - (z0 + size)));
        return Math.sqrt(dx * dx + dz * dz);
    }
}
