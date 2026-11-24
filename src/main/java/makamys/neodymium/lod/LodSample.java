package makamys.neodymium.lod;

/** Visible top surface of one chunk column; per block column, index z << 4 | x. */
public final class LodSample {
    public static final int SOURCE_CLIENT = 0;
    public static final int SOURCE_DISK = 1;
    public static final int SOURCE_GENERATED = 2;

    public static final class Layer {
        public final short[] height = new short[256], block = new short[256], sideBlock = new short[256], floorBlock = new short[256];
        public final byte[] meta = new byte[256], sideMeta = new byte[256], floorMeta = new byte[256], depth = new byte[256];

        void set(int i, Layer from) {
            height[i] = from.height[i];
            block[i] = from.block[i];
            meta[i] = from.meta[i];
            sideBlock[i] = from.sideBlock[i];
            sideMeta[i] = from.sideMeta[i];
            depth[i] = from.depth[i];
            floorBlock[i] = from.floorBlock[i];
            floorMeta[i] = from.floorMeta[i];
        }
    }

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
    public final Layer ground = new Layer();
    /** Under floating ground; null = no column has any. */
    public Layer base;
    /** Thickness of a floating top (overhang, platform, island); 0 = tree crown. */
    public final short[] slab = new short[256];
    /** Thickness of floating ground over the base; 0 = none. */
    public final short[] groundSlab = new short[256];
    /** Lowest block (id << 4 | meta) of a floating top or ground */
    public final short[] slabBottom = new short[256], groundBottom = new short[256];
    public final byte[] trunk = new byte[256];

    public LodSample(int chunkX, int chunkZ, int source) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.source = source;
    }

    Layer base() {
        if (base == null)
            base = new Layer();
        return base;
    }
}
