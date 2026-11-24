package makamys.neodymium.lod;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

import static makamys.neodymium.lod.LodMath.*;

/** Client thread only. */
public final class LodStore {
    public static final int REGION_LOADING = 0;
    public static final int REGION_LOADED = 1;

    public static final class Region {
        public final long key;
        public final int level, rx, rz;
        public int state = REGION_LOADING;
        public boolean dirty;
        public boolean saveQueued;
        public long lastUsedMs;
        public final List<LodTile> tiles = new ArrayList<>();

        Region(long key) {
            this.key = key;
            this.level = keyLevel(key);
            this.rx = keyX(key);
            this.rz = keyZ(key);
        }
    }

    public final LongObjMap<LodTile> tiles = new LongObjMap<>(1 << 16);
    public final HashMap<Long, Region> regions = new HashMap<>();
    private final Consumer<Region> regionLoader;

    private final short[][] pyrH = new short[5][];
    private final int[][] pyrC = new int[5][];
    private final int[][] pyrA = new int[5][];
    private final short[][] pyrT = new short[5][];
    private final short[][] pyrS = new short[5][];
    private final LodLower[] pyrL = new LodLower[5];
    private final byte[][] pyrK = new byte[5][];

    public LodStore(Consumer<Region> regionLoader) {
        this.regionLoader = regionLoader;
        for (int l = 0; l <= 4; l++) {
            int n = 16 >> l;
            pyrH[l] = new short[n * n];
            pyrC[l] = new int[n * n];
            pyrA[l] = new int[n * n];
            pyrT[l] = new short[n * n];
            pyrS[l] = new short[n * n];
            pyrL[l] = new LodLower(n * n);
            pyrL[l].groundAux = new int[n * n];
            pyrL[l].slabBottom = new short[n * n];
            pyrL[l].allocBase();
            pyrK[l] = new byte[n * n];
        }
    }

    public LodTile get(int level, int tx, int tz) {
        return tiles.get(tileKey(level, tx, tz));
    }

    public LodTile getOrCreate(int level, int tx, int tz, long now) {
        long key = tileKey(level, tx, tz);
        LodTile t = tiles.get(key);
        if (t == null) {
            t = new LodTile(level, tx, tz);
            tiles.put(key, t);
            Region r = regionFor(level, tx, tz);
            r.tiles.add(t);
            t.region = r;
        }
        t.lastUsedMs = now;
        return t;
    }

    public boolean seedFromParent(LodTile t, long now) {
        if (t.level >= MAX_LEVEL)
            return false;
        LodTile p = tiles.get(tileKey(t.level + 1, t.tx >> 1, t.tz >> 1));
        if (p == null || p.known == 0)
            return false;
        if (t.seededParent == p && t.seededParentVersion == p.dataVersion)
            return false;
        t.seededParent = p;
        t.seededParentVersion = p.dataVersion;
        int oi = (t.tx & 1) * (CELLS / 2), oj = (t.tz & 1) * (CELLS / 2);
        int changed = 0;
        for (int j = 0; j < CELLS; j++) {
            for (int i = 0; i < CELLS; i++) {
                int ci = j * CELLS + i;
                if ((t.flags[ci] & LodTile.KNOWN) != 0)
                    continue;
                int pi = (oj + j / 2) * CELLS + oi + i / 2;
                if ((p.flags[pi] & LodTile.KNOWN) == 0)
                    continue;
                t.setCell(ci, p.height[pi], p.color[pi], p.aux[pi], p.topState[pi], p.sideState[pi], LodTile.KNOWN, p.lower, pi);
                // An exact parent cell counts as a stride-2 fill, a smeared one (stride s) as stride 2s.
                int ps = p.provStride[pi];
                t.provStride[ci] = (byte) ((p.flags[pi] & LodTile.CENTER) != 0 ? LodTile.STRIDE_FROM_PARENT
                        : ps == 0 ? 126 : Math.min(126, ps * 2));
                changed++;
            }
        }
        if (changed > 0)
            markChanged(t, true, now);
        return changed > 0;
    }

    public Region regionFor(int level, int tx, int tz) {
        long rk = regionKeyOf(level, tx, tz);
        Region r = regions.get(rk);
        if (r == null) {
            r = new Region(rk);
            regions.put(rk, r);
            regionLoader.accept(r);
        }
        return r;
    }

    /** For the caller of applySample to fill in (all 256 columns). */
    LodLower sampleLower() {
        return pyrL[0];
    }

    /** Also fills the not-yet-sampled cells of the grid block the sample stands for (see strideOf). */
    public void applySample(LodSample s, int[] colors, int[] aux, short[] top, short[] side, int minLevel, long now) {
        buildPyramid(s, colors, aux, top, side);
        int cx = s.chunkX, cz = s.chunkZ;
        int h4 = pyrH[4][0], c4 = pyrC[4][0];
        for (int level = Math.max(0, minLevel); level <= MAX_LEVEL; level++) {
            int tx = cx >> level, tz = cz >> level;
            LodTile t = getOrCreate(level, tx, tz, now);
            int changedCells = 0, edgeCells = 0;
            if (level <= 4) {
                int n = 16 >> level;            // cells per chunk side
                int chunks = 1 << level;        // chunks per tile side
                int a = cx - (tx << level), b = cz - (tz << level);
                short[] ph = pyrH[level];
                int[] pc = pyrC[level];
                for (int j = 0; j < n; j++) {
                    for (int i = 0; i < n; i++) {
                        int h = ph[j * n + i];
                        if (h <= 0)
                            continue;
                        int ci = (b * n + j) * CELLS + (a * n + i);
                        if (writeExact(t, ci, level, j * n + i)) {
                            changedCells++;
                            if (isEdge(ci)) edgeCells++;
                        }
                    }
                }
                int stride = strideOf(a, b, chunks);
                if (h4 > 0 && stride > 1) {
                    for (int bb = b; bb < Math.min(chunks, b + stride); bb++) {
                        for (int aa = a; aa < Math.min(chunks, a + stride); aa++) {
                            if (aa == a && bb == b)
                                continue;
                            for (int j = 0; j < n; j++) {
                                for (int i = 0; i < n; i++) {
                                    int ci = (bb * n + j) * CELLS + (aa * n + i);
                                    if (writeProvisional(t, ci, 4, 0, stride)) {
                                        changedCells++;
                                        if (isEdge(ci)) edgeCells++;
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                if (h4 <= 0)
                    continue;
                int sub = level - 4;
                int cj = (cz >> sub) & 15, cI = (cx >> sub) & 15;
                int ci = cj * CELLS + cI;
                int half = 1 << (sub - 1);
                int mask = (1 << sub) - 1;
                boolean center = (cx & mask) == half && (cz & mask) == half;
                if (center) {
                    if (writeExact(t, ci, 4, 0)) {
                        changedCells++;
                        if (isEdge(ci)) edgeCells++;
                    }
                    int stride = strideOf(cI, cj, CELLS);
                    for (int j = cj; j < Math.min(CELLS, cj + stride); j++) {
                        for (int i = cI; i < Math.min(CELLS, cI + stride); i++) {
                            int k = j * CELLS + i;
                            if (k != ci && writeProvisional(t, k, 4, 0, stride)) {
                                changedCells++;
                                if (isEdge(k)) edgeCells++;
                            }
                        }
                    }
                } else if (writeProvisional(t, ci, 4, 0, 1)) {
                    changedCells++;
                    if (isEdge(ci)) edgeCells++;
                }
            }
            if (changedCells > 0)
                markChanged(t, edgeCells > 0, now);
        }
    }

    /** Coarsest power-of-two grid containing (a, b): (0, 0) stands for the whole grid, (max/2, 0) for a quarter, ... */
    public static int strideOf(int a, int b, int max) {
        if (a == 0 && b == 0)
            return max;
        return Math.min(max, Integer.lowestOneBit(a | b));
    }

    private boolean writeExact(LodTile t, int ci, int pl, int k) {
        byte f = (byte) (LodTile.KNOWN | LodTile.CENTER | pyrK[pl][k]);
        int h = pyrH[pl][k], c = pyrC[pl][k], a = pyrA[pl][k];
        if (t.flags[ci] == f && t.height[ci] == h && t.color[ci] == c && t.aux[ci] == a
                && t.topState[ci] == pyrT[pl][k] && t.sideState[ci] == pyrS[pl][k]
                && t.lower.same(ci, pyrL[pl], k))
            return false;
        t.setCell(ci, h, c, a, pyrT[pl][k], pyrS[pl][k], f, pyrL[pl], k);
        t.provStride[ci] = 0;
        return true;
    }

    private boolean writeProvisional(LodTile t, int ci, int pl, int k, int stride) {
        byte f = t.flags[ci];
        if ((f & LodTile.CENTER) != 0)
            return false;
        if ((f & LodTile.KNOWN) != 0) {
            int existing = t.provStride[ci] == 0 ? 127 : t.provStride[ci];
            if (stride >= existing)
                return false;
        }
        t.setCell(ci, pyrH[pl][k], pyrC[pl][k], pyrA[pl][k], pyrT[pl][k], pyrS[pl][k], LodTile.KNOWN, pyrL[pl], k);
        t.provStride[ci] = (byte) Math.min(126, stride);
        return true;
    }

    private static boolean isEdge(int ci) {
        int i = ci & 15, j = ci >> 4;
        return i == 0 || j == 0 || i == 15 || j == 15;
    }

    void markChanged(LodTile t, boolean edgeChanged, long now) {
        t.dataVersion++;
        t.meshInputVersion++;
        t.lastUsedMs = now;
        Region r = regions.get(regionKeyOf(t.level, t.tx, t.tz));
        if (r != null) {
            r.dirty = true;
            r.lastUsedMs = now;
        }
        if (edgeChanged)
            bumpNeighbors(t);
    }

    void bumpNeighbors(LodTile t) {
        int L = t.level;
        bump(L, t.tx - 1, t.tz);
        bump(L, t.tx + 1, t.tz);
        bump(L, t.tx, t.tz - 1);
        bump(L, t.tx, t.tz + 1);
        if (L < MAX_LEVEL) {
            bump(L + 1, (t.tx - 1) >> 1, t.tz >> 1);
            bump(L + 1, (t.tx + 1) >> 1, t.tz >> 1);
            bump(L + 1, t.tx >> 1, (t.tz - 1) >> 1);
            bump(L + 1, t.tx >> 1, (t.tz + 1) >> 1);
        }
        if (L > 0) {
            int fx = t.tx * 2, fz = t.tz * 2;
            for (int k = 0; k < 2; k++) {
                bump(L - 1, fx - 1, fz + k);
                bump(L - 1, fx + 2, fz + k);
                bump(L - 1, fx + k, fz - 1);
                bump(L - 1, fx + k, fz + 2);
            }
        }
    }

    public int heightAt(int level, int gx, int gz) {
        LodTile t = tiles.get(tileKey(level, gx >> 4, gz >> 4));
        if (t != null) {
            int ci = (gz & 15) * CELLS + (gx & 15);
            if ((t.flags[ci] & LodTile.KNOWN) != 0)
                return t.height[ci];
        }
        for (int up = 1; up <= 3 && level + up <= MAX_LEVEL; up++) {
            int cx = gx >> up, cz = gz >> up;
            LodTile c = tiles.get(tileKey(level + up, cx >> 4, cz >> 4));
            if (c != null) {
                int ci = (cz & 15) * CELLS + (cx & 15);
                if ((c.flags[ci] & LodTile.KNOWN) != 0)
                    return c.height[ci];
            }
        }
        if (level > 0) {
            int fx = gx * 2, fz = gz * 2;
            LodTile f = tiles.get(tileKey(level - 1, fx >> 4, fz >> 4));
            if (f != null) {
                int min = Integer.MAX_VALUE;
                for (int b = 0; b < 2; b++) {
                    for (int a = 0; a < 2; a++) {
                        int ci = ((fz + b) & 15) * CELLS + ((fx + a) & 15);
                        if ((f.flags[ci] & LodTile.KNOWN) != 0)
                            min = Math.min(min, f.height[ci]);
                    }
                }
                if (min != Integer.MAX_VALUE)
                    return min;
            }
        }
        return -1;
    }

    private void bump(int level, int tx, int tz) {
        LodTile n = tiles.get(tileKey(level, tx, tz));
        if (n != null)
            n.meshInputVersion++;
    }

    /** Reduces the sample to levels 0..4; height 0 = unknown. */
    private void buildPyramid(LodSample s, int[] colors, int[] aux, short[] top, short[] side) {
        for (int i = 0; i < 256; i++) {
            pyrH[0][i] = s.height[i];
            pyrC[0][i] = quantize(colors[i]);
            pyrA[0][i] = quantize(aux[i]);
            pyrT[0][i] = top[i];
            pyrS[0][i] = side[i];
            pyrK[0][i] = s.trunk[i] != 0 ? LodTile.TRUNK : 0;
        }
        for (int j = 0; j < 8; j++) {
            for (int i = 0; i < 8; i++) {
                int x0 = 2, x1 = -1, z0 = 2, z1 = -1;
                for (int dj = 0; dj < 2; dj++) {
                    for (int di = 0; di < 2; di++) {
                        if (pyrK[0][(j * 2 + dj) * 16 + i * 2 + di] != 0) {
                            x0 = Math.min(x0, di);
                            x1 = Math.max(x1, di);
                            z0 = Math.min(z0, dj);
                            z1 = Math.max(z1, dj);
                        }
                    }
                }
                pyrK[1][j * 8 + i] = (byte) (x1 < 0 ? 0
                        : LodTile.TRUNK | (x0 | x1 << 1 | z0 << 2 | z1 << 3) << LodTile.TRUNK_BOX_SHIFT);
            }
        }
        for (int l = 1; l <= 4; l++) {
            int n = 16 >> l, pn = n << 1;
            short[] ph = pyrH[l - 1], h = pyrH[l];
            int[] pc = pyrC[l - 1], c = pyrC[l], pa = pyrA[l - 1], a = pyrA[l];
            LodLower below = pyrL[l - 1];
            for (int j = 0; j < n; j++) {
                for (int i = 0; i < n; i++) {
                    int cnt = 0;
                    int[] hs = scratchH, ks = scratchK;
                    int r = 0, g = 0, b = 0, ar = 0, ag = 0, ab = 0, aa = 0;
                    boolean floating = false, layered = false;
                    for (int dj = 0; dj < 2; dj++) {
                        for (int di = 0; di < 2; di++) {
                            int k = (j * 2 + dj) * pn + (i * 2 + di);
                            int hv = ph[k];
                            if (hv <= 0)
                                continue;
                            hs[cnt] = hv;
                            ks[cnt] = k;
                            cnt++;
                            layered |= below.groundColor[k] != 0;
                            floating |= (below.slab[k] | below.groundSlab[k]) != 0;
                            int cv = pc[k], av = pa[k];
                            r += (cv >> 16) & 255;
                            g += (cv >> 8) & 255;
                            b += cv & 255;
                            ar += (av >> 16) & 255;
                            ag += (av >> 8) & 255;
                            ab += av & 255;
                            aa += av >>> 24;
                        }
                    }
                    int k = j * n + i;
                    if (cnt == 0) {
                        h[k] = 0;
                        c[k] = 0;
                        a[k] = 0;
                        pyrT[l][k] = 0;
                        pyrS[l][k] = 0;
                        pyrL[l].clear(k, 0);
                    } else {
                        // Upper median: a cell is only raised (e.g. by crowns) if at least half of it is.
                        int sel = upperMedian(hs, cnt);
                        h[k] = (short) hs[sel];
                        int best = ks[sel];
                        if (floating) {
                            // Only what is part of the same layer: not the terrain far below a floating top, or the other way round.
                            int bottom = bottomOf(below, best, h[k]), same = 0;
                            r = g = b = ar = ag = ab = aa = 0;
                            for (int e = 0; e < cnt; e++) {
                                int ck = ks[e];
                                if (hs[e] <= bottom || bottomOf(below, ck, hs[e]) > h[k])
                                    continue;
                                ks[same++] = ck;
                                int cv = pc[ck], av = pa[ck];
                                r += (cv >> 16) & 255;
                                g += (cv >> 8) & 255;
                                b += cv & 255;
                                ar += (av >> 16) & 255;
                                ag += (av >> 8) & 255;
                                ab += av & 255;
                                aa += av >>> 24;
                            }
                            cnt = same;
                        }
                        c[k] = quantize(0xFF000000 | (r / cnt) << 16 | (g / cnt) << 8 | (b / cnt));
                        // The alpha byte of aux colors is the sea floor's light level (see LodColors.floorColor).
                        a[k] = quantize((aa / cnt) << 24 | (ar / cnt) << 16 | (ag / cnt) << 8 | (ab / cnt));
                        // Most common child state, so e.g. a conifer's log tip doesn't make a coarse cell wood.
                        pyrT[l][k] = commonState(pyrT[l - 1], ks, cnt, best);
                        pyrS[l][k] = commonState(pyrS[l - 1], ks, cnt, best);
                        if (layered)
                            reduceLower(l, i, j, n, pn, h[k], best);
                        else
                            pyrL[l].clear(k, h[k]);
                    }
                }
            }
        }
    }

    /** Bottom of the floating part at the top of a column; tree crowns stand on their ground. */
    private static int bottomOf(LodLower lower, int k, int height) {
        return lower.slab(k) > 0 ? height - lower.slab(k) : lower.groundSlab(k) > 0 ? lower.ground[k] - lower.groundSlab(k) : 0;
    }

    private final int[] scratchH = new int[4], scratchK = new int[4];
    private final int[] scratchG = new int[4], scratchGK = new int[4];

    private void reduceLower(int l, int i, int j, int n, int pn, int height, int topChild) {
        LodLower in = pyrL[l - 1], out = pyrL[l];
        int cnt = 0;
        for (int dj = 0; dj < 2; dj++) {
            for (int di = 0; di < 2; di++) {
                int k = (j * 2 + dj) * pn + (i * 2 + di);
                if (pyrH[l - 1][k] <= 0)
                    continue;
                scratchG[cnt] = in.groundSlab(k) != 0 ? in.base[k] : in.ground[k];
                scratchGK[cnt] = k;
                cnt++;
            }
        }
        int k = j * n + i;
        int sel = cnt == 0 ? -1 : upperMedian(scratchG, cnt);
        int g = sel < 0 ? height : Math.min(height, scratchG[sel]);
        if (g >= height) {
            out.clear(k, g);
            return;
        }
        int from = scratchGK[sel], color, aux, state, side;
        if (in.groundColor[from] == 0) {
            // A child without anything above its ground is plain terrain: its top is the ground (else this cell becomes a pillar).
            color = pyrC[l - 1][from];
            state = pyrT[l - 1][from];
            side = pyrS[l - 1][from];
            aux = LodColors.isWaterState(state & 0xFFFF) || LodColors.isIceState(state & 0xFFFF) ? pyrA[l - 1][from] : 0;
        } else if (in.groundSlab(from) != 0) {
            color = in.baseColor[from];
            state = in.baseState[from];
            side = in.baseSideState[from];
            aux = in.baseAux[from];
        } else {
            color = in.groundColor[from];
            state = in.groundState[from];
            side = in.groundSideState[from];
            aux = in.groundAux[from];
        }
        int thickness = in.groundSlab(topChild), mid = in.ground[topChild];
        if (thickness != 0 && g < mid - thickness) {
            out.setGround(k, mid, in.groundColor[topChild], in.groundAux[topChild], in.groundState[topChild], in.groundSideState[topChild]);
            out.setBase(k, thickness, in.groundBottom[topChild], g, color, aux, state, side);
        } else {
            out.setGround(k, g, color, aux, state, side);
        }
        out.setSlab(k, in.slab(topChild), in.slabBottom(topChild));
    }

    private static short commonState(short[] states, int[] ks, int n, int preferred) {
        short best = states[preferred];
        int bestCount = 0;
        for (int a = 0; a < n; a++)
            if (states[ks[a]] == best)
                bestCount++;
        boolean water = LodColors.isWaterState(best & 0xFFFF);
        for (int a = 0; a < n; a++) {
            short v = states[ks[a]];
            if (v == best || LodColors.isWaterState(v & 0xFFFF) != water)
                continue;
            int c = 0;
            for (int b = 0; b < n; b++)
                if (states[ks[b]] == v)
                    c++;
            if (c > bestCount) {
                best = v;
                bestCount = c;
            }
        }
        return best;
    }

    private static int upperMedian(int[] hs, int n) {
        int first = 0;
        for (int i = 1; i < n; i++)
            if (hs[i] > hs[first])
                first = i;
        if (n < 3)
            return first;
        int second = -1;
        for (int i = 0; i < n; i++)
            if (i != first && (second < 0 || hs[i] > hs[second]))
                second = i;
        return second;
    }

    /** Rounds the color channels so similar cells merge; the alpha byte carries data and is kept. */
    static int quantize(int argb) {
        int r = Math.min(252, ((argb >> 16 & 255) + 2) & ~3);
        int g = Math.min(252, ((argb >> 8 & 255) + 2) & ~3);
        int b = Math.min(252, ((argb & 255) + 2) & ~3);
        return argb & 0xFF000000 | r << 16 | g << 8 | b;
    }

    /** Memory wins, except an authoritative (center) disk value over a non-authoritative memory one. */
    public void mergeLoaded(Region r, List<LodRegionIO.TileData> loaded, long now) {
        for (LodRegionIO.TileData d : loaded) {
            LodTile t = tiles.get(tileKey(d.level, d.tx, d.tz));
            boolean fresh = t == null;
            if (fresh) {
                t = new LodTile(d.level, d.tx, d.tz);
                tiles.put(t.key, t);
                r.tiles.add(t);
                t.region = r;
                t.lastUsedMs = now;
            }
            boolean changed = false;
            for (int i = 0; i < CELL_COUNT; i++) {
                byte df = d.flags[i];
                if ((df & LodTile.KNOWN) == 0)
                    continue;
                byte mf = t.flags[i];
                boolean take = (mf & LodTile.KNOWN) == 0 || ((df & LodTile.CENTER) != 0 && (mf & LodTile.CENTER) == 0);
                if (take) {
                    t.setCell(i, d.height[i], d.color[i], d.aux[i], d.topState[i], d.sideState[i], df, d.lower, i);
                    t.provStride[i] = 0;
                    changed = true;
                }
            }
            if (changed) {
                t.dataVersion++;
                t.meshInputVersion++;
                bumpNeighbors(t);
            }
            if (!fresh && changed)
                r.dirty = true;
        }
        r.state = REGION_LOADED;
    }

    public void removeRegion(Region r, Consumer<LodTile> onRemove) {
        for (LodTile t : r.tiles) {
            tiles.remove(t.key);
            onRemove.accept(t);
        }
        r.tiles.clear();
        regions.remove(r.key);
    }

    public void clear(Consumer<LodTile> onRemove) {
        for (LodTile t : tiles.values())
            onRemove.accept(t);
        tiles.clear();
        regions.clear();
    }
}
