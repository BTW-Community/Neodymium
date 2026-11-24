package makamys.neodymium.lod;

/** What lies below the tops of n columns: the ground under crowns and floating tops, and the base under floating ground. */
public final class LodLower {
    public final short[] ground;
    /** 0 = no ground below the top */
    public final int[] groundColor;
    /** id << 4 | meta */
    public final short[] groundState, groundSideState;
    /** Thickness of a floating top over the ground (unsigned); 0 = tree crown. */
    public final byte[] slab;
    /** Lowest block of a floating top; null = no such cell. */
    public short[] slabBottom;
    /** Water and ice ground: the lit floor under it; null = no such cell. */
    public int[] groundAux;
    /** Thickness of floating ground over the base (unsigned), 0 = none; null (like the arrays below) = no such cell. */
    public byte[] groundSlab;
    public short[] groundBottom;
    public short[] base;
    public int[] baseColor, baseAux;
    public short[] baseState, baseSideState;

    public LodLower(int n) {
        ground = new short[n];
        groundColor = new int[n];
        groundState = new short[n];
        groundSideState = new short[n];
        slab = new byte[n];
    }

    private LodLower(LodLower o) {
        ground = o.ground.clone();
        groundColor = o.groundColor.clone();
        groundState = o.groundState.clone();
        groundSideState = o.groundSideState.clone();
        slab = o.slab.clone();
        slabBottom = o.slabBottom == null ? null : o.slabBottom.clone();
        groundAux = o.groundAux == null ? null : o.groundAux.clone();
        if (o.groundSlab != null) {
            groundSlab = o.groundSlab.clone();
            groundBottom = o.groundBottom.clone();
            base = o.base.clone();
            baseColor = o.baseColor.clone();
            baseAux = o.baseAux.clone();
            baseState = o.baseState.clone();
            baseSideState = o.baseSideState.clone();
        }
    }

    public LodLower copy() {
        return new LodLower(this);
    }

    int slab(int i) {
        return slab[i] & 255;
    }

    int slabBottom(int i) {
        return slabBottom == null ? 0 : slabBottom[i] & 0xFFFF;
    }

    int groundAux(int i) {
        return groundAux == null ? 0 : groundAux[i];
    }

    int groundSlab(int i) {
        return groundSlab == null ? 0 : groundSlab[i] & 255;
    }

    void allocBase() {
        int n = ground.length;
        groundSlab = new byte[n];
        groundBottom = new short[n];
        base = new short[n];
        baseColor = new int[n];
        baseAux = new int[n];
        baseState = new short[n];
        baseSideState = new short[n];
    }

    /** Nothing below the top. The other values stay as they are: they don't count without a ground color. */
    void clear(int i, int height) {
        ground[i] = (short) height;
        groundColor[i] = 0;
        slab[i] = 0;
        if (groundSlab != null)
            groundSlab[i] = 0;
    }

    /** Also resets the slab and the base. */
    void setGround(int i, int height, int color, int aux, int state, int sideState) {
        ground[i] = (short) height;
        groundColor[i] = color;
        groundState[i] = (short) state;
        groundSideState[i] = (short) sideState;
        if (groundAux == null && aux != 0)
            groundAux = new int[ground.length];
        if (groundAux != null)
            groundAux[i] = aux;
        if (groundSlab != null)
            groundSlab[i] = 0;
        setSlab(i, 0, 0);
    }

    void setSlab(int i, int thickness, int bottomState) {
        slab[i] = (byte) Math.min(255, thickness);
        if (slabBottom == null && bottomState != 0)
            slabBottom = new short[ground.length];
        if (slabBottom != null)
            slabBottom[i] = (short) bottomState;
    }

    void setBase(int i, int thickness, int bottomState, int height, int color, int aux, int state, int sideState) {
        if (groundSlab == null)
            allocBase();
        groundSlab[i] = (byte) Math.min(255, thickness);
        groundBottom[i] = (short) bottomState;
        base[i] = (short) height;
        baseColor[i] = color;
        baseAux[i] = aux;
        baseState[i] = (short) state;
        baseSideState[i] = (short) sideState;
    }

    void set(int i, LodLower o, int oi) {
        if (o.groundColor[oi] == 0) {
            clear(i, o.ground[oi]);
            return;
        }
        setGround(i, o.ground[oi], o.groundColor[oi], o.groundAux(oi), o.groundState[oi], o.groundSideState[oi]);
        setSlab(i, o.slab(oi), o.slabBottom(oi));
        if (o.groundSlab(oi) != 0)
            setBase(i, o.groundSlab(oi), o.groundBottom[oi], o.base[oi], o.baseColor[oi], o.baseAux[oi], o.baseState[oi],
                    o.baseSideState[oi]);
    }

    boolean same(int i, LodLower o, int oi) {
        if (ground[i] != o.ground[oi] || groundColor[i] != o.groundColor[oi])
            return false;
        if (groundColor[i] == 0)
            return true;
        if (groundState[i] != o.groundState[oi] || groundSideState[i] != o.groundSideState[oi] || slab[i] != o.slab[oi] || slabBottom(i) != o.slabBottom(oi)
                || groundAux(i) != o.groundAux(oi) || groundSlab(i) != o.groundSlab(oi))
            return false;
        return groundSlab(i) == 0 || groundBottom[i] == o.groundBottom[oi] && base[i] == o.base[oi] && baseColor[i] == o.baseColor[oi]
                && baseAux[i] == o.baseAux[oi] && baseState[i] == o.baseState[oi] && baseSideState[i] == o.baseSideState[oi];
    }

    private static boolean seeThrough(short state) {
        return LodColors.isWaterState(state & 0xFFFF) || LodColors.isIceState(state & 0xFFFF);
    }

    /** Whether there is water or ice below the top. */
    boolean seeThrough(int i) {
        return groundColor[i] != 0 && (seeThrough(groundState[i]) || groundSlab(i) != 0 && seeThrough(baseState[i]));
    }
}
