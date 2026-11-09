package makamys.neodymium.lod;

import static makamys.neodymium.lod.LodMath.CELL_COUNT;

/** One LOD tile: a 16x16 grid of terrain cells at a single level. Owned by the client thread. */
public final class LodTile {
    public static final byte KNOWN = 1;
    /** For levels > 4: the cell value came from the chunk at the cell's center (authoritative). */
    public static final byte CENTER = 2;
    /** A tree trunk stands under the crown of this cell (fine levels only). */
    public static final byte TRUNK = 4;
    /**
     * Level 1: which blocks of the 2x2 cell the trunk covers, as a box: bit 3 x0, bit 4 x1, bit 5 z0, bit 6
     * z1 (block offsets 0 or 1). Exact for 1-block trunks and the 2x2 trunks of huge jungle trees.
     */
    public static final int TRUNK_BOX_SHIFT = 3;

    public final int level, tx, tz;
    public final long key;
    public final short[] height = new short[CELL_COUNT];
    /** Top color (water: already composited over the sea floor). */
    public final int[] color = new int[CELL_COUNT];
    /** Side color; for water cells the lit sea floor instead. */
    public final int[] aux = new int[CELL_COUNT];
    /** Block states ({@code id << 4 | meta}) shown on top and on the sides, for textures. */
    public final short[] topState = new short[CELL_COUNT];
    public final short[] sideState = new short[CELL_COUNT];
    /** Ground below tree crowns (top face height and color); for other cells ground = height, color 0. */
    public final short[] ground = new short[CELL_COUNT];
    public final int[] groundColor = new int[CELL_COUNT];
    public final byte[] flags = new byte[CELL_COUNT];
    /**
     * For provisional cells (KNOWN without CENTER): the grid stride of the sample they were copied from.
     * Finer samples replace coarser ones. 0 for exact cells. Not persisted (provisional cells loaded from
     * disk count as coarsest).
     */
    public final byte[] provStride = new byte[CELL_COUNT];
    public int known;
    /** Number of cells with exact (non-provisional) data. */
    public int exact;
    /** Number of water cells. Tiles with water are drawn even under real chunks (for the sea floor). */
    public int waterCells;

    /** Incremented whenever the tile's own data changes. */
    public int dataVersion;
    /** Incremented whenever anything the mesh depends on changes (own data or neighbor edges). */
    public int meshInputVersion;
    public int meshedVersion = -1;
    public boolean meshPending;
    public long lastMeshBuildMs;

    public long lastUsedMs;
    /** The region this tile belongs to (tiles are removed together with their region). */
    public LodStore.Region region;
    /** Index in the renderer's compact copy of the drawn tiles ({@code -1}: not in it). */
    public int drawSlot = -1;
    /** Distance from the camera at the last selection (client thread). */
    public double selDist;
    /** The parent tile (and its data version) this tile was last seeded from: nothing new to copy if unchanged. */
    LodTile seededParent;
    int seededParentVersion;
    /** Fully hidden by real chunk meshes this selection; not meshed or drawn. */
    public boolean covered;

    // GPU state (managed by LodGpu)
    public int gpuFirstVertex = -1;
    /** Index of the vertex buffer page holding the mesh. */
    public int gpuPage;
    public int gpuVertexCount;
    public int gpuBytes;
    public int meshMinY, meshMaxY;

    public LodTile(int level, int tx, int tz) {
        this.level = level;
        this.tx = tx;
        this.tz = tz;
        this.key = LodMath.tileKey(level, tx, tz);
    }

    public boolean isComplete() {
        return known == CELL_COUNT;
    }

    /** Every cell has exact (non-provisional) data. */
    public boolean isCompleteFor() {
        return exact == CELL_COUNT;
    }

    public boolean hasMesh() {
        return gpuFirstVertex >= 0;
    }

    /** The uploaded mesh was built from mostly good data (exact, or derived from the parent tile). */
    public boolean meshGood;

    /** Provisional stride of cells copied from an exact parent cell (as good as a stride-2 fill). */
    public static final byte STRIDE_FROM_PARENT = 2;

    /** Cells with exact data or from a sample at most 2 cells away (not a widely smeared single sample). */
    public int goodCells() {
        int n = 0;
        for (int i = 0; i < flags.length; i++)
            if ((flags[i] & CENTER) != 0 || (flags[i] & KNOWN) != 0 && provStride[i] > 0 && provStride[i] <= 2)
                n++;
        return n;
    }

    void setGround(int i, int g, int gc) {
        ground[i] = (short) g;
        groundColor[i] = gc;
    }

    void setCell(int i, int h, int c, int a, int ts, int ss, byte f) {
        boolean wasWater = (flags[i] & KNOWN) != 0 && LodColors.isWaterState(topState[i] & 0xFFFF);
        boolean isWater = LodColors.isWaterState(ts & 0xFFFF);
        waterCells += (isWater ? 1 : 0) - (wasWater ? 1 : 0);
        aux[i] = a;
        topState[i] = (short) ts;
        sideState[i] = (short) ss;
        if ((flags[i] & KNOWN) == 0)
            known++;
        if ((flags[i] & CENTER) == 0 && (f & CENTER) != 0)
            exact++;
        else if ((flags[i] & CENTER) != 0 && (f & CENTER) == 0)
            exact--;
        height[i] = (short) h;
        color[i] = c;
        flags[i] = f;
    }
}
