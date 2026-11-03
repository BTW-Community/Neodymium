package makamys.neodymium.lod;

/**
 * Coordinate conventions of the LOD system.
 * <p>
 * A tile at level {@code L} is a 16x16 grid of cells, each cell {@code 2^L} blocks wide, so the tile
 * spans {@code 2^L} chunks ({@code 16 * 2^L} blocks) per side. Tile {@code (tx, tz)} at level {@code L}
 * covers chunks {@code [tx << L, (tx + 1) << L)}.
 */
public final class LodMath {
    public static final int CELLS = 16;
    public static final int CELL_COUNT = CELLS * CELLS;
    /** Highest tile level. Level 9 cells are 512 blocks, tiles 8192 blocks wide. */
    public static final int MAX_LEVEL = 9;
    /** Regions group 16x16 tiles of the same level for disk storage. */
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

    /** Size of a tile at the given level, in blocks. */
    public static int tileSizeBlocks(int level) {
        return CELLS << level;
    }

    /** Distance in the XZ plane from a point to an axis-aligned square. */
    public static double distToSquare(double px, double pz, double x0, double z0, double size) {
        double dx = Math.max(0, Math.max(x0 - px, px - (x0 + size)));
        double dz = Math.max(0, Math.max(z0 - pz, pz - (z0 + size)));
        return Math.sqrt(dx * dx + dz * dz);
    }
}
