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
    private static final int UNKNOWN = -1;
    private static final int[] AO = {255, 212, 178, 145};

    public static final class Input {
        public final long key;
        public final int version;
        public final int level, tx, tz;
        public final short[] height, ground;
        public final int[] color, aux, groundColor;
        public final byte[] flags;
        private final short[] topState, sideState, groundState, groundSideState;
        // Derived from the states by resolve(), on the mesher thread.
        char[] topIcon, sideIcon, fillIcon;
        int[] fillColor;
        int[] deepColor, trunkColor;
        char[] deepIcon, trunkIcon;
        boolean[] water, ice;
        /** Under crowns and floating tops; side icon 0 = unknown. */
        char[] groundTopIcon, groundSideIcon;
        char[] groundFillIcon, groundDeepIcon;
        int[] groundSideColor, groundFillColor, groundDeepColor;
        public final byte[] slab;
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
            this.ground = t.ground.clone();
            this.groundColor = t.groundColor.clone();
            this.flags = t.flags.clone();
            this.slab = t.slab.clone();
            this.topState = t.topState.clone();
            this.sideState = t.sideState.clone();
            this.groundState = t.groundState.clone();
            this.groundSideState = t.groundSideState.clone();
            this.edges = edges;
            this.anchorX = anchorX;
            this.anchorZ = anchorZ;
        }

        void resolve() {
            topIcon = new char[CELL_COUNT];
            sideIcon = new char[CELL_COUNT];
            fillIcon = new char[CELL_COUNT];
            fillColor = new int[CELL_COUNT];
            deepColor = new int[CELL_COUNT];
            trunkColor = new int[CELL_COUNT];
            deepIcon = new char[CELL_COUNT];
            trunkIcon = new char[CELL_COUNT];
            water = new boolean[CELL_COUNT];
            ice = new boolean[CELL_COUNT];
            groundTopIcon = new char[CELL_COUNT];
            groundSideIcon = new char[CELL_COUNT];
            groundFillIcon = new char[CELL_COUNT];
            groundDeepIcon = new char[CELL_COUNT];
            groundSideColor = new int[CELL_COUNT];
            groundFillColor = new int[CELL_COUNT];
            groundDeepColor = new int[CELL_COUNT];
            for (int i = 0; i < CELL_COUNT; i++) {
                int ts = topState[i] & 0xFFFF, ss = sideState[i] & 0xFFFF;
                topIcon[i] = (char) LodColors.topIcon(ts);
                sideIcon[i] = (char) LodColors.wallIcon(ts, ss);
                water[i] = LodColors.isWaterState(ts);
                ice[i] = LodColors.isIceState(ts);
                int fs = LodColors.fillState(ss);
                if (fs != ss) {
                    fillIcon[i] = (char) LodColors.sideIcon(fs);
                    fillColor[i] = LodColors.sideColor(fs >> 4, fs & 15, 0);
                } else {
                    fillIcon[i] = sideIcon[i];
                    fillColor[i] = aux[i];
                }
                int ds = LodColors.deepState(fs);
                if (ds != fs && !water[i]) {
                    deepIcon[i] = (char) LodColors.sideIcon(ds);
                    deepColor[i] = LodColors.sideColor(ds >> 4, ds & 15, 0);
                } else {
                    deepIcon[i] = fillIcon[i];
                    deepColor[i] = fillColor[i];
                }
                int gt = groundState[i] & 0xFFFF, gs = groundSideState[i] & 0xFFFF;
                if (gs != 0) {
                    groundTopIcon[i] = (char) LodColors.topIcon(gt);
                    groundSideIcon[i] = (char) LodColors.wallIcon(gt, gs);
                    groundSideColor[i] = LodColors.wallColor(gt, gs, 0);
                    int gf = LodColors.fillState(gs), gd = LodColors.deepState(gf);
                    groundFillIcon[i] = (char) LodColors.sideIcon(gf);
                    groundFillColor[i] = LodColors.sideColor(gf >> 4, gf & 15, 0);
                    groundDeepIcon[i] = (char) LodColors.sideIcon(gd);
                    groundDeepColor[i] = LodColors.sideColor(gd >> 4, gd & 15, 0);
                }
                if ((flags[i] & LodTile.TRUNK) != 0) {
                    int ls = LodColors.logState(ts, ss);
                    trunkIcon[i] = (char) LodColors.sideIcon(ls);
                    trunkColor[i] = LodColors.trunkColor(ls, LodColors.sideColor(ls >> 4, ls & 15, 0), color[i]);
                }
            }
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

    /** Per side (-x, +x, -z, +z): top heights, then ground layer heights, then floors of floating tops (MIN_VALUE = none). */
    public static int[][] gatherEdges(LodStore store, LodTile t) {
        int[][] e = new int[12][CELLS];
        int gx = t.tx * CELLS, gz = t.tz * CELLS;
        gatherEdge(store, t.level, gx - 1, gz, 0, 1, e, 0);
        gatherEdge(store, t.level, gx + CELLS, gz, 0, 1, e, 1);
        gatherEdge(store, t.level, gx, gz - 1, 1, 0, e, 2);
        gatherEdge(store, t.level, gx, gz + CELLS, 1, 0, e, 3);
        return e;
    }

    /** The 16 cells from (x, z) in steps of (dx, dz): they are in one neighbor tile. */
    private static void gatherEdge(LodStore store, int level, int x, int z, int dx, int dz, int[][] e, int side) {
        LodTile n = store.get(level, x >> 4, z >> 4);
        for (int k = 0; k < CELLS; k++, x += dx, z += dz) {
            int ci = (z & 15) * CELLS + (x & 15);
            boolean known = n != null && (n.flags[ci] & LodTile.KNOWN) != 0;
            e[side][k] = e[4 + side][k] = known ? n.height[ci] : store.heightAt(level, x, z);
            e[8 + side][k] = Integer.MIN_VALUE;
            if (known && isCrown(level, true, n.groundColor[ci], n.ground[ci], n.height[ci], n.slab[ci],
                    LodColors.isWaterState(n.topState[ci] & 0xFFFF))) {
                e[4 + side][k] = n.ground[ci];
                e[8 + side][k] = crownFloor(n.ground[ci], n.height[ci], n.slab[ci]);
            }
        }
    }

    // Tree crowns only near; floating tops (slab > 0) at every level.
    private static boolean isCrown(int level, boolean known, int groundColor, int ground, int height, byte slab, boolean water) {
        return known && (level <= 2 || slab > 0) && groundColor != 0 && ground < height - 1 && !water;
    }

    private static int crownFloor(int ground, int height, byte slab) {
        return Math.max(ground + 1, height - (slab > 0 ? slab : 4));
    }

    private static final class Layer {
        final boolean[] present = new boolean[CELL_COUNT];
        final int[] h = new int[CELL_COUNT];
        /** Height this cell presents to neighbors */
        final int[] nh = new int[CELL_COUNT];
        final int[] topColor = new int[CELL_COUNT], wallColor = new int[CELL_COUNT], fillColor = new int[CELL_COUNT];
        final char[] topIcon = new char[CELL_COUNT], wallIcon = new char[CELL_COUNT], fillIcon = new char[CELL_COUNT];
        final int[] deepColor = new int[CELL_COUNT];
        final char[] deepIcon = new char[CELL_COUNT];
        /** Walls never go below this (bottom of a floating crown) */
        final int[] floor = new int[CELL_COUNT];
        boolean chunkBorderWalls;
        boolean underside;
        /** Which neighbor tile heights this layer sees (see gatherEdges) */
        int edgeBase;
    }

    private final Layer groundLayer = new Layer(), crownLayer = new Layer();

    private void setupLayers(Input in) {
        Layer g = groundLayer, cr = crownLayer;
        g.chunkBorderWalls = true;
        g.underside = false;
        cr.chunkBorderWalls = false;
        cr.underside = true;
        g.edgeBase = 4;
        cr.edgeBase = 0;
        for (int k = 0; k < CELL_COUNT; k++) {
            boolean known = known(in, k);
            boolean crown = isCrown(in.level, known, in.groundColor[k], in.ground[k], in.height[k], in.slab[k], in.water[k]);
            g.present[k] = known;
            g.h[k] = crown ? in.ground[k] : in.height[k];
            g.nh[k] = known ? g.h[k] : UNKNOWN;
            g.floor[k] = Integer.MIN_VALUE;
            if (crown && in.groundSideIcon[k] != 0) {
                g.topColor[k] = in.groundColor[k];
                g.topIcon[k] = in.groundTopIcon[k];
                g.wallColor[k] = in.groundSideColor[k];
                g.wallIcon[k] = in.groundSideIcon[k];
                g.fillColor[k] = in.groundFillColor[k];
                g.fillIcon[k] = in.groundFillIcon[k];
                g.deepColor[k] = in.groundDeepColor[k];
                g.deepIcon[k] = in.groundDeepIcon[k];
            } else {
                // Water and ice keep the floor in aux (the shader shows it under real water and ice), not their side color.
                boolean floorAux = in.water[k] || in.ice[k];
                g.topColor[k] = crown ? in.groundColor[k] : in.color[k];
                g.topIcon[k] = crown ? 0 : in.topIcon[k];
                g.wallColor[k] = crown ? in.fillColor[k] : in.water[k] ? in.color[k]
                        : in.ice[k] ? LodColors.underIceColor(in.color[k]) : in.aux[k];
                g.wallIcon[k] = crown ? in.fillIcon[k] : in.sideIcon[k];
                g.fillColor[k] = floorAux ? g.wallColor[k] : in.fillColor[k];
                g.fillIcon[k] = floorAux ? g.wallIcon[k] : in.fillIcon[k];
                g.deepColor[k] = floorAux ? g.fillColor[k] : in.deepColor[k];
                g.deepIcon[k] = floorAux ? g.fillIcon[k] : in.deepIcon[k];
            }

            cr.present[k] = crown;
            cr.h[k] = in.height[k];
            cr.nh[k] = !known ? UNKNOWN : crown ? in.height[k] : g.h[k];
            cr.topColor[k] = in.color[k];
            cr.topIcon[k] = in.topIcon[k];
            cr.wallColor[k] = in.aux[k];
            cr.wallIcon[k] = in.sideIcon[k];
            cr.fillColor[k] = in.fillColor[k];
            cr.fillIcon[k] = in.fillIcon[k];
            cr.deepColor[k] = in.deepColor[k];
            cr.deepIcon[k] = in.deepIcon[k];
            cr.floor[k] = crown ? crownFloor(in.ground[k], in.height[k], in.slab[k]) : 0;
            skyLight[k] = crown ? 15 - Math.min(4, cr.h[k] - cr.floor[k]) : 15;
        }
        // Under crowns, sky light seeps in sideways (one level per block); only half of that is applied.
        int c = 1 << in.level;
        for (int pass = 0; pass < 2; pass++) {
            for (int k = 0; k < CELL_COUNT; k++) {
                if (!cr.present[k])
                    continue;
                int i = k & 15, j = k >> 4, best = skyLight[k];
                if (i > 0) best = Math.max(best, skyLight[k - 1] - c);
                if (i < CELLS - 1) best = Math.max(best, skyLight[k + 1] - c);
                if (j > 0) best = Math.max(best, skyLight[k - CELLS] - c);
                if (j < CELLS - 1) best = Math.max(best, skyLight[k + CELLS] - c);
                skyLight[k] = best;
            }
        }
        for (int k = 0; k < CELL_COUNT; k++) {
            groundLight[k] = !cr.present[k] ? 15 : 15 - (15 - Math.max(0, skyLight[k]) + 1) / 2;
            if (in.water[k] || in.ice[k])
                groundLight[k] = LodColors.floorLight(in.aux[k]);
        }
    }

    private final int[] skyLight = new int[CELL_COUNT];
    private final int[] groundLight = new int[CELL_COUNT];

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

        in.resolve();
        setupLayers(in);
        emitLayer(in, groundLayer, c, ox, oz);
        emitLayer(in, crownLayer, c, ox, oz);
        emitGapWalls(in, c, ox, oz);
        if (in.level <= 1)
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
                boolean water = L == groundLayer && in.water[k], ice = L == groundLayer && in.ice[k];
                int info = L.topIcon[k] | (water ? 1 << 18 : 0) | (ice ? 1 << 24 : 0) | lightBits(L == groundLayer ? groundLight[k] : 15);
                if (ice && LodColors.iceOverWater(in.aux[k]))
                    info |= 1 << 25;
                int aux = water || ice ? rgba(in.aux[k]) : 0;
                int ao = cornerAo[k];
                int col = L.topColor[k];
                // Real water surfaces are 8/9 of a block high (a source block's fluid height).
                top(x0, z0, x1, z1, water ? h - 1f / 9f : h,
                        rgba(shadeColor(col, aoShade(ao, 0))), rgba(shadeColor(col, aoShade(ao, 1))),
                        rgba(shadeColor(col, aoShade(ao, 2))), rgba(shadeColor(col, aoShade(ao, 3))), aux, info);
                if (L.underside) {
                    int under = rgba(shadeColor(L.fillColor[k], 150));
                    int underInfo = L.fillIcon[k] | lightBits(15);
                    bottom(x0, z0, x1, z1, L.floor[k], under, underInfo);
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
                    boolean face = false, water = false, ice = false, borderWall = false;
                    int light = 15;
                    if (pos < CELLS) {
                        int i = xFace ? line : pos;
                        int j = xFace ? pos : line;
                        int k = j * CELLS + i;
                        if (L.present[k]) {
                            top = L.h[k];
                            int nh = neighborHeight(in, L, i, j, dir);
                            bottom = nh == UNKNOWN ? top - skirt : nh;
                            if (L.chunkBorderWalls && bottom >= top && !in.water[k] && !in.ice[k] && onChunkBorder(in, i, j, dir)) {
                                // A real neighbor chunk can be lower than its coarse LOD height: close the gap with a skirt wall.
                                // Not for water and ice: it would show through the real water or ice.
                                bottom = Math.max(0, top - 4 * c);
                                borderWall = true;
                            }
                            // Facing the gap under a floating top: the part beside it is hidden, and its top edge would poke out.
                            int ni = i + (dir == 0 ? -1 : dir == 1 ? 1 : 0), nj = j + (dir == 2 ? -1 : dir == 3 ? 1 : 0);
                            int nk = ni >= 0 && ni < CELLS && nj >= 0 && nj < CELLS ? nj * CELLS + ni : -1;
                            int nTop = nk >= 0 ? crownLayer.h[nk] : edge(in, 0, ni, nj);
                            int nFloor = nk >= 0 ? (crownLayer.present[nk] ? crownLayer.floor[nk] : Integer.MIN_VALUE) : edge(in, 8, ni, nj);
                            boolean clipped = L == groundLayer && nFloor != Integer.MIN_VALUE && nTop >= top && nFloor < top;
                            if (clipped)
                                top = nFloor;
                            bottom = Math.max(bottom, L.floor[k]);
                            if (bottom < top) {
                                face = true;
                                water = L == groundLayer && in.water[k];
                                ice = L == groundLayer && in.ice[k];
                                col = clipped ? L.fillColor[k] : L.wallColor[k];
                                icon = clipped ? L.fillIcon[k] : L.wallIcon[k];
                                aux = water || ice ? in.aux[k] : 0;
                                light = L == groundLayer ? groundLight[k] : 15;
                                fill = L.fillColor[k];
                                fillIcon = L.fillIcon[k];
                                deep = L.deepColor[k];
                                deepIcon = L.deepIcon[k];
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

    /** Crown layer walls only reach down to a neighbor's top: the part beside the open gap under a crown neighbor is added here. */
    private void emitGapWalls(Input in, int c, float ox, float oz) {
        Layer g = groundLayer, cr = crownLayer;
        for (int dir = 0; dir < 4; dir++) {
            boolean xFace = dir < 2;
            int shade = xFace ? 153 : 204;
            for (int line = 0; line < CELLS; line++) {
                int runStart = -1, runTop = 0, runBottom = 0, runColor = 0, runIcon = 0;
                for (int pos = 0; pos <= CELLS; pos++) {
                    int top = 0, bottom = 0, col = 0, icon = 0;
                    boolean face = false;
                    int i = xFace ? line : pos, j = xFace ? pos : line, k = j * CELLS + i;
                    if (pos < CELLS && cr.present[k]) {
                        int ni = i + (dir == 0 ? -1 : dir == 1 ? 1 : 0), nj = j + (dir == 2 ? -1 : dir == 3 ? 1 : 0);
                        boolean inside = ni >= 0 && ni < CELLS && nj >= 0 && nj < CELLS;
                        int nk = inside ? nj * CELLS + ni : -1;
                        int nFloor = inside ? (cr.present[nk] ? cr.floor[nk] : Integer.MIN_VALUE) : edge(in, 8, ni, nj);
                        if (nFloor != Integer.MIN_VALUE) {
                            top = Math.min(cr.h[k], nFloor);
                            bottom = Math.max(inside ? g.nh[nk] : edge(in, 4, ni, nj), cr.floor[k]);
                            face = bottom < top;
                            col = cr.fillColor[k];
                            icon = cr.fillIcon[k];
                        }
                    }
                    if (runStart >= 0 && (!face || top != runTop || bottom != runBottom || col != runColor || icon != runIcon)) {
                        int depthShade = Math.max(110, shade - Math.min(runTop - runBottom, 16) * 4);
                        int info = runIcon | (xFace ? 1 : 2) << 16 | (dir % 2 == 0 ? 1 << 19 : 0) | lightBits(15);
                        emitSide(dir, line, runStart, pos, runBottom, runTop + eps, rgba(shadeColor(runColor, shade)),
                                rgba(shadeColor(runColor, depthShade)), 0, info, ox, oz, c);
                        runStart = -1;
                    }
                    if (face && runStart < 0) {
                        runStart = pos;
                        runTop = top;
                        runBottom = bottom;
                        runColor = col;
                        runIcon = icon;
                    }
                }
            }
        }
    }

    private void emitTrunks(Input in, int c, float ox, float oz) {
        Layer g = groundLayer, cr = crownLayer;
        for (int k = 0; k < CELL_COUNT; k++) {
            if (!cr.present[k] || (in.flags[k] & LodTile.TRUNK) == 0 || in.trunkColor[k] == 0)
                continue;
            float y0 = g.h[k], y1 = cr.floor[k];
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
            int lightBits = lightBits(skyLight[k] + 1);
            int col = in.trunkColor[k], icon = in.trunkIcon[k];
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
                && in.water[other] == in.water[k] && in.ice[other] == in.ice[k]
                && (!in.water[k] && !in.ice[k] || in.aux[other] == in.aux[k]);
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

    private static int neighborHeight(Input in, Layer L, int i, int j, int dir) {
        switch (dir) {
            case 0: return heightAt(in, L, i - 1, j);
            case 1: return heightAt(in, L, i + 1, j);
            case 2: return heightAt(in, L, i, j - 1);
            default: return heightAt(in, L, i, j + 1);
        }
    }

    private static boolean onChunkBorder(Input in, int i, int j, int dir) {
        if (in.level > 2)
            return false;
        int perChunk = 16 >> in.level;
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
