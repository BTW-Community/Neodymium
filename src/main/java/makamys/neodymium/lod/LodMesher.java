package makamys.neodymium.lod;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static makamys.neodymium.lod.LodMath.CELLS;
import static makamys.neodymium.lod.LodMath.CELL_COUNT;

// Vertex (24 bytes): position, color, aux color (water: sea floor), info: bits 0-15 icon, 16-17 axis
// (top, x, z), 18 water, 19 wall faces -x/-z, 20-23 sky light. Colors are unlit: the shader applies the lightmap.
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
        public final char[] topIcon = new char[CELL_COUNT], sideIcon = new char[CELL_COUNT], fillIcon = new char[CELL_COUNT];
        public final int[] fillColor = new int[CELL_COUNT];
        public final int[] deepColor = new int[CELL_COUNT], trunkColor = new int[CELL_COUNT];
        public final char[] deepIcon = new char[CELL_COUNT], trunkIcon = new char[CELL_COUNT];
        public final boolean[] water = new boolean[CELL_COUNT];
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
            for (int i = 0; i < CELL_COUNT; i++) {
                int ts = t.topState[i] & 0xFFFF, ss = t.sideState[i] & 0xFFFF;
                topIcon[i] = (char) LodColors.topIcon(ts);
                sideIcon[i] = (char) LodColors.wallIcon(ts, ss);
                water[i] = LodColors.isWaterState(ts);
                int fs = LodColors.fillState(ss);
                if (fs != ss) {
                    fillIcon[i] = (char) LodColors.sideIcon(fs);
                    fillColor[i] = LodColors.sideColor(fs >> 4, fs & 15, 0);
                } else {
                    fillIcon[i] = sideIcon[i];
                    fillColor[i] = t.aux[i];
                }
                int ds = LodColors.deepState(fs);
                if (ds != fs && !water[i]) {
                    deepIcon[i] = (char) LodColors.sideIcon(ds);
                    deepColor[i] = LodColors.sideColor(ds >> 4, ds & 15, 0);
                } else {
                    deepIcon[i] = fillIcon[i];
                    deepColor[i] = fillColor[i];
                }
                if ((flags[i] & LodTile.TRUNK) != 0) {
                    int ls = LodColors.logState(ts, ss);
                    trunkIcon[i] = (char) LodColors.sideIcon(ls);
                    trunkColor[i] = LodColors.trunkColor(ls, LodColors.sideColor(ls >> 4, ls & 15, 0), t.color[i]);
                }
            }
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
        int[][] e = new int[4][CELLS];
        int gx = t.tx * CELLS, gz = t.tz * CELLS;
        for (int k = 0; k < CELLS; k++) {
            e[0][k] = store.heightAt(t.level, gx - 1, gz + k);
            e[1][k] = store.heightAt(t.level, gx + CELLS, gz + k);
            e[2][k] = store.heightAt(t.level, gx + k, gz - 1);
            e[3][k] = store.heightAt(t.level, gx + k, gz + CELLS);
        }
        return e;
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
    }

    private final Layer groundLayer = new Layer(), crownLayer = new Layer();

    private void setupLayers(Input in) {
        Layer g = groundLayer, cr = crownLayer;
        g.chunkBorderWalls = true;
        g.underside = false;
        cr.chunkBorderWalls = false;
        cr.underside = true;
        for (int k = 0; k < CELL_COUNT; k++) {
            boolean known = known(in, k);
            boolean crown = known && in.level <= 2 && in.groundColor[k] != 0 && in.ground[k] < in.height[k] - 1 && !in.water[k];
            g.present[k] = known;
            g.h[k] = crown ? in.ground[k] : in.height[k];
            g.nh[k] = known ? g.h[k] : UNKNOWN;
            g.floor[k] = Integer.MIN_VALUE;
            if (crown) {
                g.topColor[k] = in.groundColor[k];
                g.topIcon[k] = 0;
                g.wallColor[k] = in.fillColor[k];
                g.wallIcon[k] = in.fillIcon[k];
            } else {
                g.topColor[k] = in.color[k];
                g.topIcon[k] = in.topIcon[k];
                g.wallColor[k] = in.water[k] ? in.color[k] : in.aux[k];
                g.wallIcon[k] = in.sideIcon[k];
            }
            g.fillColor[k] = in.water[k] ? g.wallColor[k] : in.fillColor[k];
            g.fillIcon[k] = in.water[k] ? g.wallIcon[k] : in.fillIcon[k];
            g.deepColor[k] = in.water[k] ? g.fillColor[k] : in.deepColor[k];
            g.deepIcon[k] = in.water[k] ? g.fillIcon[k] : in.deepIcon[k];

            cr.present[k] = crown;
            cr.h[k] = in.height[k];
            cr.nh[k] = !known ? UNKNOWN : crown ? in.height[k] : g.h[k];
            cr.topColor[k] = in.color[k];
            cr.topIcon[k] = in.topIcon[k];
            cr.wallColor[k] = in.aux[k];
            cr.wallIcon[k] = in.sideIcon[k];
            cr.fillColor[k] = in.aux[k];
            cr.fillIcon[k] = in.sideIcon[k];
            cr.deepColor[k] = cr.fillColor[k];
            cr.deepIcon[k] = cr.fillIcon[k];
            cr.floor[k] = crown ? Math.max(in.ground[k] + 1, in.height[k] - 4) : 0;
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
            if (in.water[k])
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

        setupLayers(in);
        emitLayer(in, groundLayer, c, ox, oz);
        emitLayer(in, crownLayer, c, ox, oz);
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
                boolean water = L == groundLayer && in.water[k];
                int info = L.topIcon[k] | (water ? 1 << 18 : 0) | lightBits(L == groundLayer ? groundLight[k] : 15);
                int aux = water ? rgba(in.aux[k]) : 0;
                int ao = cornerAo[k];
                int col = L.topColor[k];
                // Real water surfaces are 8/9 of a block high (a source block's fluid height).
                top(x0, z0, x1, z1, water ? h - 1f / 9f : h,
                        rgba(shadeColor(col, aoShade(ao, 0))), rgba(shadeColor(col, aoShade(ao, 1))),
                        rgba(shadeColor(col, aoShade(ao, 2))), rgba(shadeColor(col, aoShade(ao, 3))), aux, info);
                if (L.underside) {
                    int under = rgba(shadeColor(col, 150));
                    float y = L.floor[k];
                    bottom(x0, z0, x1, z1, y, under, info);
                }
            }
        }

        for (int dir = 0; dir < 4; dir++) {
            boolean xFace = dir < 2;
            int shade = xFace ? 153 : 204;
            for (int line = 0; line < CELLS; line++) {
                int runStart = -1, runTop = 0, runBottom = 0, runColor = 0, runIcon = 0, runAux = 0, runFill = 0, runFillIcon = 0;
                int runDeep = 0, runDeepIcon = 0;
                boolean runWater = false, runBorderWall = false;
                int runLight = 15;
                for (int pos = 0; pos <= CELLS; pos++) {
                    int top = 0, bottom = 0, col = 0, icon = 0, aux = 0, fill = 0, fillIcon = 0, deep = 0, deepIcon = 0;
                    boolean face = false, water = false, borderWall = false;
                    int light = 15;
                    if (pos < CELLS) {
                        int i = xFace ? line : pos;
                        int j = xFace ? pos : line;
                        int k = j * CELLS + i;
                        if (L.present[k]) {
                            top = L.h[k];
                            int nh = neighborHeight(in, L, i, j, dir);
                            bottom = nh == UNKNOWN ? top - skirt : nh;
                            if (L.chunkBorderWalls && bottom >= top && !in.water[k] && onChunkBorder(in, i, j, dir)) {
                                // A real neighbor chunk can be lower than its coarse LOD height: close the gap with a skirt wall.
                                // Not for water: it would show through the real water.
                                bottom = Math.max(0, top - 4 * c);
                                borderWall = true;
                            }
                            bottom = Math.max(bottom, L.floor[k]);
                            if (bottom < top) {
                                face = true;
                                water = L == groundLayer && in.water[k];
                                col = L.wallColor[k];
                                icon = L.wallIcon[k];
                                aux = water ? in.aux[k] : 0;
                                light = L == groundLayer ? groundLight[k] : 15;
                                fill = L.fillColor[k];
                                fillIcon = L.fillIcon[k];
                                deep = L.deepColor[k];
                                deepIcon = L.deepIcon[k];
                            }
                        }
                    }
                    if (runStart >= 0 && (!face || top != runTop || bottom != runBottom || col != runColor || icon != runIcon || water != runWater
                            || light != runLight || borderWall != runBorderWall
                            || fill != runFill || fillIcon != runFillIcon || deep != runDeep || deepIcon != runDeepIcon)) {
                        int depthShade = Math.max(110, shade - Math.min(runTop - runBottom, 16) * 4);
                        int axisBits = (xFace ? 1 : 2) << 16 | (dir % 2 == 0 ? 1 << 19 : 0) | (runWater ? 1 << 18 : 0) | lightBits(runLight);
                        int auxRgba = runWater ? rgba(runAux) : 0;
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
        if (i < 0) return in.edges[0][j];
        if (i >= CELLS) return in.edges[1][j];
        if (j < 0) return in.edges[2][i];
        return in.edges[3][i];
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
                && L.floor[other] == L.floor[k]
                && in.water[other] == in.water[k] && (!in.water[k] || in.aux[other] == in.aux[k]);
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
