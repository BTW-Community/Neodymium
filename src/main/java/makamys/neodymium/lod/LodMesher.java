package makamys.neodymium.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static makamys.neodymium.lod.LodMath.CELLS;
import static makamys.neodymium.lod.LodMath.CELL_COUNT;

// Vertex (24 bytes): position, color, aux color (water: sea floor), info: bits 0-15 icon, 16-17 axis
// (top, x, z), 18 water, 19 wall faces -x/-z, 20-23 sky light, 24 ice, 25 ice top with water under it. Colors are unlit:
// the shader applies the lightmap.
public final class LodMesher {
    public static final int VERTEX_BYTES = 24;
    private static final int UNKNOWN = -1, NONE = Integer.MIN_VALUE;
    private static final int[] AO = {255, 212, 178, 145};
    /** gatherEdges: 4 arrays (-x, +x, -z, +z) each; surface = top of the floating ground, else of the lowest layer. */
    private static final int TOP = 0, LOW = 4, SURFACE = 8, MID_FLOOR = 12, CROWN_FLOOR = 16;
    /** Bits: 1 = the lowest layer is water, 2 = the surface is; ground under trees (TREE_LEVEL only). */
    private static final int WATER = 20, GROUND = 24;
    /** The finest level without separate tree crowns */
    private static final int TREE_LEVEL = 3;

    public static final class Input {
        public final long key;
        public final int version;
        public final int level, tx, tz;
        public final short[] height;
        public final int[] color, aux;
        public final byte[] flags;
        private final short[] topState, sideState;
        private final LodLower lower;
        public final int[][] edges;
        public final int anchorX, anchorZ;
        public final boolean good;

        public Input(LodTile t, int[][] edges, int anchorX, int anchorZ) {
            this.good = t.goodCells() >= CELL_COUNT * 9 / 10;
            this.key = t.key;
            this.version = t.meshInputVersion;
            this.level = t.level;
            this.tx = t.tx;
            this.tz = t.tz;
            this.height = t.height.clone();
            this.color = t.color.clone();
            this.aux = t.aux.clone();
            this.flags = t.flags.clone();
            this.topState = t.topState.clone();
            this.sideState = t.sideState.clone();
            this.lower = t.lower.copy();
            this.edges = edges;
            this.anchorX = anchorX;
            this.anchorZ = anchorZ;
        }
    }

    public static final class Result {
        public final long key;
        public final int version;
        public final int anchorX, anchorZ;
        public final byte[] data;
        public final int vertexCount;
        public final int minY, maxY;
        public final boolean good;

        Result(Input in, byte[] data, int vertexCount, int minY, int maxY) {
            this.key = in.key;
            this.version = in.version;
            this.good = in.good;
            this.anchorX = in.anchorX;
            this.anchorZ = in.anchorZ;
            this.data = data;
            this.vertexCount = vertexCount;
            this.minY = minY;
            this.maxY = maxY;
        }
    }

    private ByteBuffer buf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
    private final boolean[] used = new boolean[CELL_COUNT];
    /** Per cell: AO shade of the 4 top corners (x0z0, x0z1, x1z1, x1z0) */
    private final int[] cornerAo = new int[CELL_COUNT];
    private int minY, maxY;
    private float eps;

    public static int[][] gatherEdges(LodStore store, LodTile t) {
        int[][] e = new int[t.level == TREE_LEVEL ? 28 : 24][CELLS];
        int gx = t.tx * CELLS, gz = t.tz * CELLS;
        Column col = new Column();
        gatherEdge(store, t.level, gx - 1, gz, 0, 1, e, 0, col);
        gatherEdge(store, t.level, gx + CELLS, gz, 0, 1, e, 1, col);
        gatherEdge(store, t.level, gx, gz - 1, 1, 0, e, 2, col);
        gatherEdge(store, t.level, gx, gz + CELLS, 1, 0, e, 3, col);
        return e;
    }

    /** The 16 cells from (x, z) in steps of (dx, dz): they are in one neighbor tile. */
    private static void gatherEdge(LodStore store, int level, int x, int z, int dx, int dz, int[][] e, int side, Column col) {
        LodTile n = store.get(level, x >> 4, z >> 4);
        for (int k = 0; k < CELLS; k++, x += dx, z += dz) {
            int ci = (z & 15) * CELLS + (x & 15);
            boolean known = n != null && (n.flags[ci] & LodTile.KNOWN) != 0;
            if (known)
                col.set(level, n.height[ci], n.topState[ci], n.lower, ci);
            else
                col.setPlain(store.heightAt(level, x, z), (short) 0);
            e[TOP + side][k] = col.top;
            e[LOW + side][k] = col.low;
            e[SURFACE + side][k] = col.surface;
            e[MID_FLOOR + side][k] = col.midFloor;
            e[CROWN_FLOOR + side][k] = col.crownFloor;
            e[WATER + side][k] = (LodColors.isWaterState(col.lowState & 0xFFFF) ? 1 : 0)
                    | (LodColors.isWaterState(col.surfaceState & 0xFFFF) ? 2 : 0);
            if (level == TREE_LEVEL)
                e[GROUND + side][k] = known && n.lower.groundColor[ci] != 0 ? Math.min(col.low, n.lower.ground[ci]) : col.low;
        }
    }

    /** What is drawn of a column: a floating crown (or upper island), floating ground (or a floating top) and the lowest layer. */
    private static final class Column {
        private static final int FROM_TOP = 0, FROM_GROUND = 1, FROM_BASE = 2;
        int top, surface, low;
        /** NONE = the column has no such layer. */
        int crownFloor, midFloor;
        int midFrom, lowFrom;
        short lowState, surfaceState;

        void setPlain(int height, short state) {
            top = surface = low = height;
            crownFloor = midFloor = NONE;
            midFrom = lowFrom = FROM_TOP;
            lowState = surfaceState = state;
        }

        void set(int level, int height, short topState, LodLower lower, int i) {
            setPlain(height, topState);
            if (lower.groundColor[i] == 0)
                return;
            int ground = lower.ground[i], slab = lower.slab(i);
            // Tree crowns are drawn only near, floating tops at every level.
            boolean floats = ground < height - 1
                    && (slab > 0 || level < TREE_LEVEL && !LodColors.isWaterState(topState & 0xFFFF));
            int floor = Math.max(ground + 1, height - (slab > 0 ? slab : 4));
            if (lower.groundSlab(i) != 0) {
                surface = ground;
                midFloor = Math.max(lower.base[i] + 1, ground - lower.groundSlab(i));
                midFrom = FROM_GROUND;
                crownFloor = floats ? floor : ground;
                low = lower.base[i];
                lowFrom = FROM_BASE;
                lowState = lower.baseState[i];
                surfaceState = lower.groundState[i];
            } else if (floats) {
                low = ground;
                lowFrom = FROM_GROUND;
                lowState = lower.groundState[i];
                surface = slab > 0 ? height : ground;
                if (slab > 0) {
                    midFloor = floor;
                } else {
                    crownFloor = floor;
                    surfaceState = lowState;
                }
            }
        }
    }

    private static final class Layer {
        /** Which neighbor tile heights this layer sees (see gatherEdges) */
        final int edgeBase;
        final boolean floating;
        boolean any;
        final boolean[] present = new boolean[CELL_COUNT];
        final int[] h = new int[CELL_COUNT];
        /** Height this cell presents to neighbors */
        final int[] nh = new int[CELL_COUNT];
        final int[] topColor = new int[CELL_COUNT], wallColor = new int[CELL_COUNT], fillColor = new int[CELL_COUNT];
        final char[] topIcon = new char[CELL_COUNT], wallIcon = new char[CELL_COUNT], fillIcon = new char[CELL_COUNT];
        final int[] deepColor = new int[CELL_COUNT];
        final char[] deepIcon = new char[CELL_COUNT];
        /** Underside of floating layers */
        final int[] bottomColor = new int[CELL_COUNT];
        final char[] bottomIcon = new char[CELL_COUNT];
        final boolean[] water = new boolean[CELL_COUNT], ice = new boolean[CELL_COUNT];
        /** Water and ice: the floor under it. */
        final int[] aux = new int[CELL_COUNT];
        final int[] light = new int[CELL_COUNT];
        /** Walls never go below this (bottom of a floating layer); NONE = not floating. */
        final int[] floor = new int[CELL_COUNT];

        Layer(int edgeBase, boolean floating) {
            this.edgeBase = edgeBase;
            this.floating = floating;
        }

        void begin(int k, boolean present, int height, int neighborHeight, int floor) {
            this.present[k] = present;
            any |= present;
            h[k] = height;
            nh[k] = neighborHeight;
            this.floor[k] = floor;
            light[k] = 15;
        }

        void setTop(Input in, int k) {
            int ts = in.topState[k] & 0xFFFF, ss = in.sideState[k] & 0xFFFF;
            setStates(k, ts, ss, in.color[k], in.aux[k], in.aux[k]);
        }

        void setLower(int k, int state, int side, int color, int floorColor) {
            state &= 0xFFFF;
            side &= 0xFFFF;
            setStates(k, state, side, color, LodColors.wallColor(state, side, 0), floorColor);
        }

        private void setStates(int k, int state, int side, int color, int wall, int floorColor) {
            water[k] = LodColors.isWaterState(state);
            ice[k] = LodColors.isIceState(state);
            topColor[k] = color;
            topIcon[k] = (char) LodColors.topIcon(state);
            wallIcon[k] = (char) LodColors.wallIcon(state, side);
            if (water[k] || ice[k]) {
                aux[k] = floorColor;
                wallColor[k] = water[k] ? color : LodColors.underIceColor(color);
                // Floating water lies in a basin of its floor.
                fillColor[k] = deepColor[k] = floating ? floorColor | 0xFF000000 : wallColor[k];
                fillIcon[k] = deepIcon[k] = floating ? 0 : wallIcon[k];
                return;
            }
            aux[k] = 0;
            wallColor[k] = wall;
            int fs = LodColors.fillState(side), ds = LodColors.deepState(fs);
            fillIcon[k] = fs != side ? (char) LodColors.sideIcon(fs) : wallIcon[k];
            fillColor[k] = fs != side ? LodColors.sideColor(fs >> 4, fs & 15, 0) : wall;
            deepIcon[k] = ds != fs ? (char) LodColors.sideIcon(ds) : fillIcon[k];
            deepColor[k] = ds != fs ? LodColors.sideColor(ds >> 4, ds & 15, 0) : fillColor[k];
        }

        /** state 0 = like the fill */
        void setBottom(int k, int state) {
            int fs = LodColors.fillState(state);
            bottomIcon[k] = fs != 0 ? (char) LodColors.sideIcon(fs) : fillIcon[k];
            bottomColor[k] = fs != 0 ? LodColors.sideColor(fs >> 4, fs & 15, 0) : fillColor[k];
        }
    }

    private final Layer groundLayer = new Layer(LOW, false), midLayer = new Layer(SURFACE, true), crownLayer = new Layer(TOP, true);
    private final Column column = new Column();

    private void setupLayers(Input in) {
        Layer g = groundLayer, mid = midLayer, cr = crownLayer;
        g.any = mid.any = cr.any = false;
        Column col = column;
        LodLower lower = in.lower;
        for (int k = 0; k < CELL_COUNT; k++) {
            boolean known = known(in, k);
            if (known)
                col.set(in.level, in.height[k], in.topState[k], lower, k);
            else
                col.setPlain(in.height[k], (short) 0);
            boolean hasMid = col.midFloor != NONE, hasCrown = col.crownFloor != NONE;
            g.begin(k, known, col.low, known ? col.low : UNKNOWN, NONE);
            mid.begin(k, hasMid, col.surface, known ? col.surface : UNKNOWN, col.midFloor);
            cr.begin(k, hasCrown, col.top, known ? col.top : UNKNOWN, col.crownFloor);
            if (hasCrown) {
                cr.setTop(in, k);
                cr.setBottom(k, lower.slab(k) > 0 ? lower.slabBottom(k) : 0);
            }
            if (hasMid && col.midFrom == Column.FROM_TOP) {
                mid.setTop(in, k);
                mid.setBottom(k, lower.slabBottom(k));
            } else if (hasMid) {
                mid.setLower(k, lower.groundState[k], lower.groundSideState[k], lower.groundColor[k], lower.groundAux(k));
                mid.setBottom(k, lower.groundBottom[k] & 0xFFFF);
            }
            if (col.lowFrom == Column.FROM_TOP)
                g.setTop(in, k);
            else if (col.lowFrom == Column.FROM_GROUND)
                g.setLower(k, lower.groundState[k], lower.groundSideState[k], lower.groundColor[k], lower.groundAux(k));
            else
                g.setLower(k, lower.baseState[k], lower.baseSideState[k], lower.baseColor[k], lower.baseAux[k]);
            int crownCover = hasCrown ? col.top - col.crownFloor : 0;
            skyLight[k] = 15 - Math.min(4, crownCover + (hasMid ? col.surface - col.midFloor : 0));
            crownLight[k] = 15 - Math.min(4, crownCover);
        }
        int c = 1 << in.level;
        seepLight(skyLight, c);
        if (mid.any)
            seepLight(crownLight, c);
        for (int k = 0; k < CELL_COUNT; k++) {
            g.light[k] = g.water[k] || g.ice[k] ? LodColors.floorLight(g.aux[k]) : dimmed(skyLight[k]);
            if (mid.present[k])
                mid.light[k] = mid.water[k] || mid.ice[k] ? LodColors.floorLight(mid.aux[k]) : dimmed(crownLight[k]);
            if (cr.present[k] && (cr.water[k] || cr.ice[k]))
                cr.light[k] = LodColors.floorLight(cr.aux[k]);
        }
    }

    /** Under crowns, sky light seeps in sideways (one level per block); only half of that is applied. */
    private static void seepLight(int[] light, int c) {
        for (int pass = 0; pass < 2; pass++) {
            for (int k = 0; k < CELL_COUNT; k++) {
                if (light[k] == 15)
                    continue;
                int i = k & 15, j = k >> 4, best = light[k];
                if (i > 0) best = Math.max(best, light[k - 1] - c);
                if (i < CELLS - 1) best = Math.max(best, light[k + 1] - c);
                if (j > 0) best = Math.max(best, light[k - CELLS] - c);
                if (j < CELLS - 1) best = Math.max(best, light[k + CELLS] - c);
                light[k] = best;
            }
        }
    }

    private static int dimmed(int light) {
        return 15 - (15 - Math.max(0, light) + 1) / 2;
    }

    /** Under all floating layers, and under the crown only. */
    private final int[] skyLight = new int[CELL_COUNT], crownLight = new int[CELL_COUNT];

    private static int lightBits(int light) {
        return Math.max(0, Math.min(15, light)) << 20;
    }

    public Result build(Input in) {
        buf.clear();
        minY = Integer.MAX_VALUE;
        maxY = Integer.MIN_VALUE;
        int c = 1 << in.level;
        float ox = (in.tx << (in.level + 4)) - in.anchorX;
        float oz = (in.tz << (in.level + 4)) - in.anchorZ;
        // Slight overlap, so T-junctions can't leave pixel holes.
        eps = 0.02f * c;

        setupLayers(in);
        emitLayer(in, groundLayer, c, ox, oz);
        emitLayer(in, midLayer, c, ox, oz);
        emitLayer(in, crownLayer, c, ox, oz);
        emitGapWalls(in, midLayer, c, ox, oz);
        emitGapWalls(in, crownLayer, c, ox, oz);
        if (in.level <= 1 && crownLayer.any)
            emitTrunks(in, c, ox, oz);

        int bytes = buf.position();
        byte[] out = new byte[bytes];
        buf.flip();
        buf.get(out);
        if (minY > maxY) {
            minY = 0;
            maxY = 0;
        }
        return new Result(in, out, bytes / VERTEX_BYTES, minY, maxY);
    }

    private void emitLayer(Input in, Layer L, int c, float ox, float oz) {
        if (!L.any)
            return;
        int skirt = Math.max(4, 4 * c);
        Arrays.fill(used, false);
        computeAo(in, L);

        for (int j = 0; j < CELLS; j++) {
            for (int i = 0; i < CELLS; i++) {
                int k = j * CELLS + i;
                if (used[k] || !L.present[k])
                    continue;
                int h = L.h[k];
                int w = 1, d = 1;
                if (cornerAo[k] == 0) {
                    while (i + w < CELLS && mergeable(in, L, k, j * CELLS + i + w))
                        w++;
                    outer:
                    while (j + d < CELLS) {
                        for (int a = 0; a < w; a++)
                            if (!mergeable(in, L, k, (j + d) * CELLS + i + a))
                                break outer;
                        d++;
                    }
                }
                for (int b = 0; b < d; b++)
                    for (int a = 0; a < w; a++)
                        used[(j + b) * CELLS + i + a] = true;
                // Overlap towards lower neighbors would stick out over their wall (flickering specks); walls reach up instead.
                float x0 = ox + i * c - (sealed(in, L, h, i - 1, j, 0, 1, d) ? eps : 0);
                float x1 = ox + (i + w) * c + (sealed(in, L, h, i + w, j, 0, 1, d) ? eps : 0);
                float z0 = oz + j * c - (sealed(in, L, h, i, j - 1, 1, 0, w) ? eps : 0);
                float z1 = oz + (j + d) * c + (sealed(in, L, h, i, j + d, 1, 0, w) ? eps : 0);
                boolean water = L.water[k], ice = L.ice[k];
                int info = L.topIcon[k] | (water ? 1 << 18 : 0) | (ice ? 1 << 24 : 0) | lightBits(L.light[k]);
                if (ice && LodColors.iceOverWater(L.aux[k]))
                    info |= 1 << 25;
                int aux = water || ice ? rgba(L.aux[k]) : 0;
                int ao = cornerAo[k];
                int col = L.topColor[k];
                // Real water surfaces are 8/9 of a block high (a source block's fluid height).
                top(x0, z0, x1, z1, water ? h - 1f / 9f : h,
                        rgba(shadeColor(col, aoShade(ao, 0))), rgba(shadeColor(col, aoShade(ao, 1))),
                        rgba(shadeColor(col, aoShade(ao, 2))), rgba(shadeColor(col, aoShade(ao, 3))), aux, info);
                if (L.floating && !restsOnMid(L, k)) {
                    bottom(x0, z0, x1, z1, L.floor[k], rgba(shadeColor(L.bottomColor[k], 150)), L.bottomIcon[k] | lightBits(15));
                }
            }
        }

        for (int dir = 0; dir < 4; dir++) {
            boolean xFace = dir < 2;
            int shade = xFace ? 153 : 204;
            for (int line = 0; line < CELLS; line++) {
                int runStart = -1, runTop = 0, runBottom = 0, runColor = 0, runIcon = 0, runAux = 0, runFill = 0, runFillIcon = 0;
                int runDeep = 0, runDeepIcon = 0;
                boolean runWater = false, runIce = false, runBorderWall = false;
                int runLight = 15;
                for (int pos = 0; pos <= CELLS; pos++) {
                    int top = 0, bottom = 0, col = 0, icon = 0, aux = 0, fill = 0, fillIcon = 0, deep = 0, deepIcon = 0;
                    boolean face = false, water = false, ice = false, borderWall = false, waterSeam = false;
                    int light = 15;
                    if (pos < CELLS) {
                        int i = xFace ? line : pos;
                        int j = xFace ? pos : line;
                        int k = j * CELLS + i;
                        if (L.present[k]) {
                            top = L.h[k];
                            int ni = i + (dir == 0 ? -1 : dir == 1 ? 1 : 0), nj = j + (dir == 2 ? -1 : dir == 3 ? 1 : 0);
                            int nTop = neighbor(in, TOP, ni, nj);
                            int nh = L.floating ? nTop : neighbor(in, LOW, ni, nj);
                            bottom = nh == UNKNOWN ? top - skirt : nh;
                            if (!L.floating && bottom >= top && !L.water[k] && !L.ice[k] && onSeam(in, i, j, dir)) {
                                // A real neighbor chunk or a tile of a finer level can be lower: close the gap with a skirt wall.
                                // Not for water and ice: it would show through the real water or ice.
                                bottom = Math.max(0, top - (in.level < TREE_LEVEL ? 4 * c : 2 * c));
                                borderWall = true;
                            } else if (!L.water[k] && nh != UNKNOWN && (nh < top ? !L.ice[k] : nh == top) && besideWater(in, L, nh, ni, nj)) {
                                // The water surface is a bit lower than its cell: close the slit above it.
                                bottom = nh - 1;
                                waterSeam = nh == top;
                            }
                            if (ni < 0 || nj < 0 || ni >= CELLS || nj >= CELLS) {
                                // A tile of a finer level can be a bit lower than the neighbor cell this wall reaches down to.
                                if (bottom < top && !borderWall && !L.water[k] && !L.ice[k])
                                    bottom = Math.max(0, bottom - 2 * c);
                                // It also shows the gap under its tree crowns: trees that are solid here must close it.
                                if (in.level == TREE_LEVEL)
                                    bottom = Math.min(bottom, treeFoot(in, L, k, ni, nj));
                            }
                            // Facing the gap under a floating layer: the part beside it is hidden, and its top edge would poke out.
                            boolean clipped = false;
                            if (!L.floating) {
                                int nCrown = neighbor(in, CROWN_FLOOR, ni, nj), nMid = neighbor(in, MID_FLOOR, ni, nj);
                                if (nCrown != NONE && nTop >= top && nCrown < top) {
                                    top = nCrown;
                                    clipped = true;
                                }
                                if (nMid != NONE && neighbor(in, SURFACE, ni, nj) >= top && nMid < top) {
                                    top = nMid;
                                    clipped = true;
                                }
                            }
                            bottom = Math.max(bottom, L.floor[k]);
                            if (bottom < top) {
                                face = true;
                                water = !L.floating && L.water[k];
                                ice = !L.floating && L.ice[k] && !waterSeam;
                                col = clipped ? L.fillColor[k] : L.wallColor[k];
                                icon = clipped ? L.fillIcon[k] : L.wallIcon[k];
                                aux = water || ice ? L.aux[k] : 0;
                                light = L.floating && (L.water[k] || L.ice[k]) || waterSeam && L.ice[k] ? 15 : L.light[k];
                                fill = L.fillColor[k];
                                fillIcon = L.fillIcon[k];
                                deep = L.deepColor[k];
                                deepIcon = L.deepIcon[k];
                                if (borderWall && in.level >= TREE_LEVEL) {
                                    // Hardly ever seen: one quad is enough
                                    col = deep = fill;
                                    icon = deepIcon = fillIcon;
                                }
                            }
                        }
                    }
                    if (runStart >= 0 && (!face || top != runTop || bottom != runBottom || col != runColor || icon != runIcon || water != runWater
                            || ice != runIce || light != runLight || borderWall != runBorderWall
                            || fill != runFill || fillIcon != runFillIcon || deep != runDeep || deepIcon != runDeepIcon)) {
                        int depthShade = Math.max(110, shade - Math.min(runTop - runBottom, 16) * 4);
                        int axisBits = (xFace ? 1 : 2) << 16 | (dir % 2 == 0 ? 1 << 19 : 0) | (runWater ? 1 << 18 : 0) | (runIce ? 1 << 24 : 0)
                                | lightBits(runLight);
                        int auxRgba = runWater || runIce ? rgba(runAux) : 0;
                        int wh = runTop - runBottom;
                        int s1 = runFill != runColor || runFillIcon != runIcon ? Math.max(runBottom, runTop - 1) : runTop;
                        int s2 = runDeep != runFill || runDeepIcon != runFillIcon
                                ? Math.max(runBottom, Math.min(s1, runTop - 3 - c)) : runBottom;
                        int sh1 = shade + (depthShade - shade) * (runTop - s1) / wh;
                        int sh2 = shade + (depthShade - shade) * (runTop - s2) / wh;
                        float up = runBorderWall ? 0 : eps;
                        if (s1 < runTop)
                            emitSide(dir, line, runStart, pos, s1, runTop + up, rgba(shadeColor(runColor, shade)),
                                    rgba(shadeColor(runColor, sh1)), auxRgba, runIcon | axisBits, ox, oz, c);
                        if (s2 < s1)
                            emitSide(dir, line, runStart, pos, s2, s1 + (s1 == runTop ? up : 0), rgba(shadeColor(runFill, sh1)),
                                    rgba(shadeColor(runFill, sh2)), auxRgba, runFillIcon | axisBits, ox, oz, c);
                        if (runBottom < s2)
                            emitSide(dir, line, runStart, pos, runBottom, s2 + (s2 == runTop ? up : 0), rgba(shadeColor(runDeep, sh2)),
                                    rgba(shadeColor(runDeep, depthShade)), auxRgba, runDeepIcon | axisBits, ox, oz, c);
                        runStart = -1;
                    }
                    if (face && runStart < 0) {
                        runStart = pos;
                        runTop = top;
                        runBottom = bottom;
                        runColor = col;
                        runIcon = icon;
                        runWater = water;
                        runIce = ice;
                        runBorderWall = borderWall;
                        runLight = light;
                        runAux = aux;
                        runFill = fill;
                        runFillIcon = fillIcon;
                        runDeep = deep;
                        runDeepIcon = deepIcon;
                    }
                }
            }
        }
    }

    /** A floating crown without a gap over the floating ground below it. */
    private boolean restsOnMid(Layer L, int k) {
        return L == crownLayer && midLayer.present[k] && L.floor[k] == midLayer.h[k];
    }

    /** Walls of floating layers only reach down to a neighbor's top: the parts beside the open gaps below that are added here. */
    private void emitGapWalls(Input in, Layer L, int c, float ox, float oz) {
        if (!L.any)
            return;
        for (int side = 0; side < 8; side++) {
            int dir = side & 3;
            boolean underCrown = side < 4, xFace = dir < 2;
            int shade = xFace ? 153 : 204;
            for (int line = 0; line < CELLS; line++) {
                int runStart = -1, runTop = 0, runBottom = 0, runColor = 0, runIcon = 0, runRest = 0, runRestIcon = 0;
                for (int pos = 0; pos <= CELLS; pos++) {
                    // rest: below the first block
                    int top = 0, bottom = 0, col = 0, icon = 0, rest = 0, restIcon = 0;
                    boolean face = false;
                    int i = xFace ? line : pos, j = xFace ? pos : line, k = j * CELLS + i;
                    if (pos < CELLS && L.present[k]) {
                        int ni = i + (dir == 0 ? -1 : dir == 1 ? 1 : 0), nj = j + (dir == 2 ? -1 : dir == 3 ? 1 : 0);
                        int nMid = neighbor(in, MID_FLOOR, ni, nj);
                        int gapTop = underCrown ? neighbor(in, CROWN_FLOOR, ni, nj) : nMid;
                        if (gapTop != NONE) {
                            top = Math.min(L.h[k], gapTop);
                            bottom = Math.max(neighbor(in, underCrown && nMid != NONE ? SURFACE : LOW, ni, nj), L.floor[k]);
                            face = bottom < top;
                            int below = L.h[k] - top;
                            if (top - L.floor[k] <= below) {
                                rest = L.bottomColor[k];
                                restIcon = L.bottomIcon[k];
                            } else {
                                rest = below > 3 ? L.deepColor[k] : L.fillColor[k];
                                restIcon = below > 3 ? L.deepIcon[k] : L.fillIcon[k];
                            }
                            col = below == 0 ? L.wallColor[k] : rest;
                            icon = below == 0 ? L.wallIcon[k] : restIcon;
                        }
                    }
                    if (runStart >= 0 && (!face || top != runTop || bottom != runBottom || col != runColor || icon != runIcon
                            || rest != runRest || restIcon != runRestIcon)) {
                        int depthShade = Math.max(110, shade - Math.min(runTop - runBottom, 16) * 4);
                        int info = (xFace ? 1 : 2) << 16 | (dir % 2 == 0 ? 1 << 19 : 0) | lightBits(15);
                        int split = runRest != runColor || runRestIcon != runIcon ? runTop - 1 : runTop;
                        if (split < runTop)
                            emitSide(dir, line, runStart, pos, split, runTop + eps, rgba(shadeColor(runColor, shade)),
                                    rgba(shadeColor(runColor, shade)), 0, runIcon | info, ox, oz, c);
                        if (runBottom < split)
                            emitSide(dir, line, runStart, pos, runBottom, split == runTop ? runTop + eps : split,
                                    rgba(shadeColor(runRest, shade)), rgba(shadeColor(runRest, depthShade)), 0, runRestIcon | info, ox, oz, c);
                        runStart = -1;
                    }
                    if (face && runStart < 0) {
                        runStart = pos;
                        runTop = top;
                        runBottom = bottom;
                        runColor = col;
                        runIcon = icon;
                        runRest = rest;
                        runRestIcon = restIcon;
                    }
                }
            }
        }
    }

    private void emitTrunks(Input in, int c, float ox, float oz) {
        Layer mid = midLayer, cr = crownLayer;
        for (int k = 0; k < CELL_COUNT; k++) {
            if (!cr.present[k] || (in.flags[k] & LodTile.TRUNK) == 0)
                continue;
            float y0 = mid.h[k], y1 = cr.floor[k];
            if (y1 <= y0)
                continue;
            int i = k & 15, j = k >> 4;
            float x0 = ox + i * c, z0 = oz + j * c, x1 = x0 + 1, z1 = z0 + 1;
            if (c == 2) {
                int box = in.flags[k] >> LodTile.TRUNK_BOX_SHIFT;
                x1 = x0 + (box >> 1 & 1) + 1;
                x0 += box & 1;
                z1 = z0 + (box >> 3 & 1) + 1;
                z0 += box >> 2 & 1;
            }
            int lightBits = lightBits((mid.present[k] ? crownLight[k] : skyLight[k]) + 1);
            int log = LodColors.logState(in.topState[k] & 0xFFFF, in.sideState[k] & 0xFFFF), icon = LodColors.sideIcon(log);
            int col = LodColors.trunkColor(log, LodColors.sideColor(log >> 4, log & 15, 0), in.color[k]);
            int cx = rgba(shadeColor(col, 153)), cxb = rgba(shadeColor(col, 110));
            int cz = rgba(shadeColor(col, 204)), czb = rgba(shadeColor(col, 140));
            int ix = icon | 1 << 16 | lightBits, iz = icon | 2 << 16 | lightBits;
            wall(x0, y0, z1, x0, y1, z1, x0, y1, z0, x0, y0, z0, cx, cxb, 0, ix);
            wall(x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1, cx, cxb, 0, ix);
            wall(x0, y0, z0, x0, y1, z0, x1, y1, z0, x1, y0, z0, cz, czb, 0, iz);
            wall(x1, y0, z1, x1, y1, z1, x0, y1, z1, x0, y0, z1, cz, czb, 0, iz);
        }
    }

    private void computeAo(Input in, Layer L) {
        int maxIndex = in.level <= 2 ? 3 : 2;
        for (int j = 0; j < CELLS; j++) {
            for (int i = 0; i < CELLS; i++) {
                int k = j * CELLS + i;
                cornerAo[k] = 0;
                if (!L.present[k])
                    continue;
                int h = L.h[k];
                int packed = 0;
                // corners: 0 = (-x,-z), 1 = (-x,+z), 2 = (+x,+z), 3 = (+x,-z)
                for (int corner = 0; corner < 4; corner++) {
                    int dx = corner >= 2 ? 1 : -1;
                    int dz = corner == 1 || corner == 2 ? 1 : -1;
                    boolean s1 = heightAt(in, L, i + dx, j) > h;
                    boolean s2 = heightAt(in, L, i, j + dz) > h;
                    boolean dg = heightAt(in, L, i + dx, j + dz) > h;
                    int occ = s1 && s2 ? 3 : (s1 ? 1 : 0) + (s2 ? 1 : 0) + (dg ? 1 : 0);
                    packed |= Math.min(occ, maxIndex) << (corner * 2);
                }
                cornerAo[k] = packed;
            }
        }
    }

    private static int aoShade(int packed, int corner) {
        return AO[(packed >> (corner * 2)) & 3];
    }

    private static int heightAt(Input in, Layer L, int i, int j) {
        if (i >= 0 && i < CELLS && j >= 0 && j < CELLS)
            return L.nh[j * CELLS + i];
        if ((i < 0 || i >= CELLS) && (j < 0 || j >= CELLS))
            return UNKNOWN;
        return edge(in, L.edgeBase, i, j);
    }

    /** Whether the neighbor that is seen at this height is open water. */
    private boolean besideWater(Input in, Layer L, int height, int i, int j) {
        if (L.floating && neighbor(in, SURFACE, i, j) != height)
            return false;
        if (i < 0 || j < 0 || i >= CELLS || j >= CELLS)
            return (edge(in, WATER, i, j) & (L.floating ? 2 : 1)) != 0;
        int k = j * CELLS + i;
        return L.floating && midLayer.present[k] ? midLayer.water[k] : groundLayer.present[k] && groundLayer.water[k];
    }

    /** Where the ground is, if this cell shows trees as solid; (i, j) is its neighbor cell in another tile. */
    private int treeFoot(Input in, Layer L, int k, int i, int j) {
        if (L == crownLayer)
            return restsOnMid(L, k) ? L.floor[k] : Integer.MAX_VALUE;
        LodLower lower = in.lower;
        if (L != groundLayer || lower.groundColor[k] == 0 || lower.slab[k] != 0 || lower.groundSlab(k) != 0 || L.h[k] <= lower.ground[k])
            return Integer.MAX_VALUE;
        return Math.min(lower.ground[k], edge(in, GROUND, i, j));
    }

    /** A column value (TOP, LOW, ...) of the cell (i, j) in this tile or directly beside it. */
    private int neighbor(Input in, int what, int i, int j) {
        if (i < 0 || j < 0 || i >= CELLS || j >= CELLS)
            return edge(in, what, i, j);
        int k = j * CELLS + i;
        switch (what) {
            case TOP: return crownLayer.nh[k];
            case LOW: return groundLayer.nh[k];
            case SURFACE: return midLayer.nh[k];
            case MID_FLOOR: return midLayer.floor[k];
            default: return crownLayer.floor[k];
        }
    }

    /** Neighbor tile value at the out-of-tile cell (i, j), which must not be a corner. */
    private static int edge(Input in, int base, int i, int j) {
        if (i < 0) return in.edges[base][j];
        if (i >= CELLS) return in.edges[base + 1][j];
        if (j < 0) return in.edges[base + 2][i];
        return in.edges[base + 3][i];
    }

    /** Whether none of the n cells from (i, j) in steps of (di, dj) is lower than h. */
    private static boolean sealed(Input in, Layer L, int h, int i, int j, int di, int dj, int n) {
        for (int a = 0; a < n; a++) {
            int nh = heightAt(in, L, i + a * di, j + a * dj);
            if (nh == UNKNOWN || nh < h)
                return false;
        }
        return true;
    }

    private boolean mergeable(Input in, Layer L, int k, int other) {
        return !used[other] && L.present[other] && cornerAo[other] == 0 && L.h[other] == L.h[k]
                && L.topColor[other] == L.topColor[k] && L.topIcon[other] == L.topIcon[k]
                && L.floor[other] == L.floor[k] && L.fillColor[other] == L.fillColor[k] && L.fillIcon[other] == L.fillIcon[k]
                && (!L.floating || L.bottomColor[other] == L.bottomColor[k] && L.bottomIcon[other] == L.bottomIcon[k]
                        && restsOnMid(L, other) == restsOnMid(L, k))
                && L.water[other] == L.water[k] && L.ice[other] == L.ice[k] && L.aux[other] == L.aux[k];
    }

    private void emitSide(int dir, int line, int from, int to, int bottomI, float top, int rgba, int rgbaBottom, int aux, int info,
                          float ox, float oz, int c) {
        float bottom = bottomI - eps;
        switch (dir) {
            case 0: { // -x face of column `line`
                float x = ox + line * c, z0 = oz + from * c - eps, z1 = oz + to * c + eps;
                wall(x, bottom, z1, x, top, z1, x, top, z0, x, bottom, z0, rgba, rgbaBottom, aux, info);
                break;
            }
            case 1: { // +x face
                float x = ox + (line + 1) * c, z0 = oz + from * c - eps, z1 = oz + to * c + eps;
                wall(x, bottom, z0, x, top, z0, x, top, z1, x, bottom, z1, rgba, rgbaBottom, aux, info);
                break;
            }
            case 2: { // -z face of row `line`
                float z = oz + line * c, x0 = ox + from * c - eps, x1 = ox + to * c + eps;
                wall(x0, bottom, z, x0, top, z, x1, top, z, x1, bottom, z, rgba, rgbaBottom, aux, info);
                break;
            }
            default: { // +z face
                float z = oz + (line + 1) * c, x0 = ox + from * c - eps, x1 = ox + to * c + eps;
                wall(x1, bottom, z, x1, top, z, x0, top, z, x0, bottom, z, rgba, rgbaBottom, aux, info);
                break;
            }
        }
    }

    /** Chunk borders near, where real chunks may begin; tile borders. */
    private static boolean onSeam(Input in, int i, int j, int dir) {
        int perChunk = in.level < TREE_LEVEL ? 16 >> in.level : CELLS;
        int g = dir < 2 ? in.tx * CELLS + i : in.tz * CELLS + j;
        return (dir & 1) == 0 ? Math.floorMod(g, perChunk) == 0 : Math.floorMod(g + 1, perChunk) == 0;
    }

    private static boolean known(Input in, int k) {
        return (in.flags[k] & LodTile.KNOWN) != 0;
    }

    private static int shadeColor(int argb, int shade) {
        int r = ((argb >> 16) & 255) * shade / 255;
        int g = ((argb >> 8) & 255) * shade / 255;
        int b = (argb & 255) * shade / 255;
        return r << 16 | g << 8 | b;
    }

    /** RGB -> little-endian RGBA int (bytes R, G, B, A in memory). */
    private static int rgba(int argb) {
        int r = (argb >> 16) & 255, g = (argb >> 8) & 255, b = argb & 255;
        return 255 << 24 | b << 16 | g << 8 | r;
    }

    private void top(float x0, float z0, float x1, float z1, float y, int c0, int c1, int c2, int c3, int aux, int info) {
        ensure(6 * VERTEX_BYTES);
        // Split along the diagonal with the smaller brightness difference (like vanilla), so AO doesn't crease.
        if (lum(c0) + lum(c2) >= lum(c1) + lum(c3)) {
            vertex(x0, y, z0, c0, aux, info);
            vertex(x0, y, z1, c1, aux, info);
            vertex(x1, y, z1, c2, aux, info);
            vertex(x0, y, z0, c0, aux, info);
            vertex(x1, y, z1, c2, aux, info);
            vertex(x1, y, z0, c3, aux, info);
        } else {
            vertex(x0, y, z1, c1, aux, info);
            vertex(x1, y, z1, c2, aux, info);
            vertex(x1, y, z0, c3, aux, info);
            vertex(x0, y, z1, c1, aux, info);
            vertex(x1, y, z0, c3, aux, info);
            vertex(x0, y, z0, c0, aux, info);
        }
        minY = Math.min(minY, (int) Math.floor(y));
        maxY = Math.max(maxY, (int) Math.ceil(y));
    }

    private void bottom(float x0, float z0, float x1, float z1, float y, int col, int info) {
        ensure(6 * VERTEX_BYTES);
        vertex(x0, y, z0, col, 0, info);
        vertex(x1, y, z0, col, 0, info);
        vertex(x1, y, z1, col, 0, info);
        vertex(x0, y, z0, col, 0, info);
        vertex(x1, y, z1, col, 0, info);
        vertex(x0, y, z1, col, 0, info);
        minY = Math.min(minY, (int) Math.floor(y));
    }

    private static int lum(int rgba) {
        return (rgba & 255) + ((rgba >> 8) & 255) + ((rgba >> 16) & 255);
    }

    /** A wall quad: v0 and v3 are the bottom vertices, v1 and v2 the top ones. */
    private void wall(float x0, float y0, float z0, float x1, float y1, float z1,
                      float x2, float y2, float z2, float x3, float y3, float z3, int top, int bottom, int aux, int info) {
        ensure(6 * VERTEX_BYTES);
        vertex(x0, y0, z0, bottom, aux, info);
        vertex(x1, y1, z1, top, aux, info);
        vertex(x2, y2, z2, top, aux, info);
        vertex(x0, y0, z0, bottom, aux, info);
        vertex(x2, y2, z2, top, aux, info);
        vertex(x3, y3, z3, bottom, aux, info);
        minY = Math.min(minY, (int) Math.floor(Math.min(y0, y3)));
        maxY = Math.max(maxY, (int) Math.ceil(Math.max(y1, y2)));
    }

    private void vertex(float x, float y, float z, int rgba, int aux, int info) {
        buf.putFloat(x).putFloat(y).putFloat(z).putInt(rgba).putInt(aux).putInt(info);
    }

    private void ensure(int extra) {
        if (buf.remaining() < extra) {
            ByteBuffer n = ByteBuffer.allocate(buf.capacity() * 2).order(ByteOrder.LITTLE_ENDIAN);
            buf.flip();
            n.put(buf);
            buf = n;
        }
    }
}
