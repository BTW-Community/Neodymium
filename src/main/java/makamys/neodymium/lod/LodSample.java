package makamys.neodymium.lod;

/** Visible top surface of one chunk column; per block column, index z << 4 | x. */
public final class LodSample {
    public static final int SOURCE_CLIENT = 0;
    public static final int SOURCE_DISK = 1;
    public static final int SOURCE_GENERATED = 2;

    public final int chunkX, chunkZ;
    public final int source;
    /** Top face height (block y + 1), 0 = nothing */
    public final short[] height = new short[256];
    public final short[] block = new short[256];
    public final byte[] meta = new byte[256];
    public final short[] sideBlock = new short[256];
    public final byte[] sideMeta = new byte[256];
    public final byte[] biome = new byte[256];
    public final byte[] depth = new byte[256];
    public final short[] floorBlock = new short[256];
    public final byte[] floorMeta = new byte[256];
    /** Under tree crowns and floating tops: the ground below; otherwise the same as the top. */
    public final short[] groundHeight = new short[256];
    public final short[] groundBlock = new short[256];
    public final byte[] groundMeta = new byte[256];
    public final short[] groundSideBlock = new short[256];
    public final byte[] groundSideMeta = new byte[256];
    /** Thickness of a floating top (overhang, platform); 0 = tree crown. */
    public final byte[] slab = new byte[256];
    public final byte[] trunk = new byte[256];

    public LodSample(int chunkX, int chunkZ, int source) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.source = source;
    }
}
