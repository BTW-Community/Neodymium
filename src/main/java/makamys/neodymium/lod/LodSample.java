package makamys.neodymium.lod;

/**
 * The visible top surface of one chunk column: for each of the 16x16 block columns, the height of the
 * top face of the highest "surface" block, that block, the block whose sides show below it, the biome,
 * and for water the depth and the block at the bottom. Colors are resolved later on the client thread, so
 * samples can be produced on any thread.
 */
public final class LodSample {
    public static final int SOURCE_CLIENT = 0;
    public static final int SOURCE_DISK = 1;
    public static final int SOURCE_GENERATED = 2;

    public final int chunkX, chunkZ;
    public final int source;
    /** Top face height (block y + 1) per column, index {@code z << 4 | x}. 0 = nothing there. */
    public final short[] height = new short[256];
    public final short[] block = new short[256];
    public final byte[] meta = new byte[256];
    /** The block whose sides are visible below the top (differs from {@link #block} under snow layers). */
    public final short[] sideBlock = new short[256];
    public final byte[] sideMeta = new byte[256];
    public final byte[] biome = new byte[256];
    /** For water columns: number of water blocks, and the block below them. */
    public final byte[] depth = new byte[256];
    public final short[] floorBlock = new short[256];
    public final byte[] floorMeta = new byte[256];
    /**
     * Where the top is a tree crown: the top face height of the ground below it, and the ground block.
     * Otherwise the same as the top.
     */
    public final short[] groundHeight = new short[256];
    public final short[] groundBlock = new short[256];
    public final byte[] groundMeta = new byte[256];
    /** 1 where a tree trunk (log) stands under the crown. */
    public final byte[] trunk = new byte[256];

    public LodSample(int chunkX, int chunkZ, int source) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.source = source;
    }
}
