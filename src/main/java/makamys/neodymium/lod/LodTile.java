package makamys.neodymium.lod;

import static makamys.neodymium.lod.LodMath.CELL_COUNT;

public final class LodTile {
    public static final byte KNOWN = 1;
    /** Levels > 4: the value came from the chunk at the cell's center (authoritative). */
    public static final byte CENTER = 2;
    public static final byte TRUNK = 4;
    /** Level 1: the trunk's box within the 2x2 cell, bits 3-6: x0, x1, z0, z1. */
    public static final int TRUNK_BOX_SHIFT = 3;

    public final int level, tx, tz;
    public final long key;
    public final short[] height = new short[CELL_COUNT];
    public final int[] color = new int[CELL_COUNT];
    /** Side color; water and ice: the lit floor under them. */
    public final int[] aux = new int[CELL_COUNT];
    /** id << 4 | meta */
    public final short[] topState = new short[CELL_COUNT];
    public final short[] sideState = new short[CELL_COUNT];
    public final short[] ground = new short[CELL_COUNT];
    public final int[] groundColor = new int[CELL_COUNT];
    public final short[] groundState = new short[CELL_COUNT], groundSideState = new short[CELL_COUNT];
    /** Thickness of a floating top over the ground; 0 = tree crown. */
    public final byte[] slab = new byte[CELL_COUNT];
    public final byte[] flags = new byte[CELL_COUNT];
    /** Provisional cells: grid stride of the sample they came from (finer replaces coarser); 0 = exact. */
    public final byte[] provStride = new byte[CELL_COUNT];
    public int known;
    public int exact;
    /** Water and ice cells: tiles with them are drawn even under real chunks (the floor seen through them). */
    public int waterCells;

    public int dataVersion;
    /** Own data or neighbor edges changed. */
    public int meshInputVersion;
    public int meshedVersion = -1;
    public boolean meshPending;
    public long lastMeshBuildMs;

    public long lastUsedMs;
    public LodStore.Region region;
    /** -1: not in the compact draw arrays */
    public int drawSlot = -1;
    public double selDist;
    LodTile seededParent;
    int seededParentVersion;
    public boolean covered;

    public int gpuFirstVertex = -1;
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

    public boolean isCompleteFor() {
        return exact == CELL_COUNT;
    }

    public boolean hasMesh() {
        return gpuFirstVertex >= 0;
    }

    public boolean meshGood;

    public static final byte STRIDE_FROM_PARENT = 2;

    public int goodCells() {
        int n = 0;
        for (int i = 0; i < flags.length; i++)
            if ((flags[i] & CENTER) != 0 || (flags[i] & KNOWN) != 0 && provStride[i] > 0 && provStride[i] <= 2)
                n++;
        return n;
    }

    void setGround(int i, int g, int gc, short gs, short gss, byte sl) {
        ground[i] = (short) g;
        groundColor[i] = gc;
        groundState[i] = gs;
        groundSideState[i] = gss;
        slab[i] = sl;
    }

    void setGround(int i, LodTile from, int fi) {
        setGround(i, from.ground[fi], from.groundColor[fi], from.groundState[fi], from.groundSideState[fi], from.slab[fi]);
    }

    private static boolean seeThrough(int state) {
        return LodColors.isWaterState(state) || LodColors.isIceState(state);
    }

    void setCell(int i, int h, int c, int a, int ts, int ss, byte f) {
        boolean wasWater = (flags[i] & KNOWN) != 0 && seeThrough(topState[i] & 0xFFFF);
        boolean isWater = seeThrough(ts & 0xFFFF);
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
