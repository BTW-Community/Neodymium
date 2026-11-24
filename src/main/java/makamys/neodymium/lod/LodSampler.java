package makamys.neodymium.lod;

import net.minecraft.src.Block;
import net.minecraft.src.BlockLog;
import net.minecraft.src.Chunk;
import net.minecraft.src.EnumSkyBlock;
import net.minecraft.src.ExtendedBlockStorage;
import net.minecraft.src.Material;
import net.minecraft.src.NBTTagCompound;
import net.minecraft.src.NBTTagList;
import net.minecraft.src.NibbleArray;

import java.util.Arrays;

public final class LodSampler {
    private LodSampler() {}

    /** The blocks of one chunk, i = z << 4 | x. */
    abstract static class Blocks {
        private static final int MAX_LAYERS = 8;

        /** Lowest layer without any surface block */
        int airLayer;
        /** Per layer above airLayer: 0 = not checked yet, 1 = without any surface block, 2 = not. */
        private final byte[] air = new byte[256];
        /** No column has sky light below this height, so a gap down there can't be a sky-lit one. */
        int darkBelow;
        /** Result of layers(): y of the top and lowest block of each layer; the last one's lowest block isn't set. */
        final int[] layerTop = new int[MAX_LAYERS], layerBottom = new int[MAX_LAYERS];
        private final boolean[] layerTree = new boolean[MAX_LAYERS];

        abstract int id(int i, int y);

        abstract int meta(int i, int y);

        /** Sky light, -1 = unknown */
        abstract int sky(int i, int y);

        void init(int top, int darkBelow) {
            this.darkBelow = darkBelow;
            int y = 0;
            while (y <= top && !isAir(y))
                y++;
            airLayer = y;
        }

        private int solid;

        private boolean isAir(int y) {
            if (air[y] == 0) {
                // The layer above a solid block is mostly solid there, too.
                int n = 0;
                while (n < 256 && !isSurface(id(solid, y))) {
                    solid = (solid + 1) & 255;
                    n++;
                }
                air[y] = (byte) (n == 256 ? 1 : 2);
            }
            return air[y] == 1;
        }

        /** Whether a layer from y0 to y1 has no surface block in the whole chunk: what is above it floats. */
        boolean hasAirLayer(int y0, int y1) {
            for (int y = Math.max(y0, airLayer); y <= y1; y++)
                if (isAir(y))
                    return true;
            return false;
        }

        /** Splits the column from y down at its open gaps. Dark ones (caves, rooms) count as solid. */
        int layers(int i, int y, int max) {
            int n = 0, t = y, stop = Math.min(darkBelow, airLayer);
            layerTop[0] = y;
            layerTree[0] = false;
            if (!isSurface(id(i, y)))
                return 1;
            while (t >= stop && n < MAX_LAYERS - 1) {
                if (isSurface(id(i, t))) {
                    t--;
                    continue;
                }
                int gapTop = t, light = 0;
                while (t >= 0 && !isSurface(id(i, t))) {
                    if (light <= 0)
                        light = sky(i, t);
                    t--;
                }
                if (t < 0)
                    break;
                boolean underTree = n > 0 && isTree(id(i, gapTop + 1));
                if (gapTop - t < 3 || light <= 0 && !underTree && !hasAirLayer(t + 1, gapTop))
                    continue;
                layerBottom[n] = gapTop + 1;
                layerTree[n] = underTree && isTree(id(i, layerTop[n]));
                n++;
                layerTop[n] = t;
                layerTree[n] = false;
            }
            n++;
            while (n > max) {
                int drop = 0, gap = Integer.MAX_VALUE;
                for (int a = 1; a < n - 1 && drop == 0; a++)
                    if (layerTree[a])
                        drop = a;
                if (drop == 0) {
                    for (int a = 1; a < n; a++) {
                        if (layerBottom[a - 1] - layerTop[a] < gap) {
                            gap = layerBottom[a - 1] - layerTop[a];
                            drop = a;
                        }
                    }
                    layerBottom[drop - 1] = layerBottom[drop];
                }
                n--;
                for (int a = drop; a < n; a++) {
                    layerTop[a] = layerTop[a + 1];
                    layerBottom[a] = layerBottom[a + 1];
                    layerTree[a] = layerTree[a + 1];
                }
            }
            return n;
        }

        int state(int i, int y) {
            return id(i, y) << 4 | meta(i, y) & 15;
        }
    }

    private static final boolean[] SURFACE = new boolean[Block.blocksList.length];

    static {
        for (int id = 1; id < SURFACE.length; id++)
            SURFACE[id] = computeSurface(id);
    }

    static boolean isSurface(int id) {
        return id > 0 && id < SURFACE.length && SURFACE[id];
    }

    private static boolean computeSurface(int id) {
        Block b = Block.blocksList[id];
        if (b == null)
            return false;
        if (b.blockMaterial == Material.plants || b.blockMaterial == Material.vine)
            return false;
        if (Block.lightOpacity[id] > 0 || b.blockMaterial == Material.cactus)
            return true;
        if (Block.snow != null && id == Block.snow.blockID)
            return true;
        return b.blockMaterial != null && b.blockMaterial.isLiquid();
    }

    static boolean isTree(int id) {
        if (id <= 0 || id >= Block.blocksList.length)
            return false;
        Block b = Block.blocksList[id];
        return b != null && (b.blockMaterial == Material.leaves || b instanceof BlockLog);
    }

    static boolean isLeaves(int id) {
        if (id <= 0 || id >= Block.blocksList.length)
            return false;
        Block b = Block.blocksList[id];
        return b != null && b.blockMaterial == Material.leaves;
    }

    static boolean isLog(int id) {
        return id > 0 && id < Block.blocksList.length && Block.blocksList[id] instanceof BlockLog;
    }

    static boolean isWater(int id) {
        if (id <= 0 || id >= Block.blocksList.length)
            return false;
        Block b = Block.blocksList[id];
        return b != null && b.blockMaterial == Material.water;
    }

    static boolean isIce(int id) {
        return Block.ice != null && id == Block.ice.blockID;
    }

    private static boolean isSnow(int id) {
        return Block.snow != null && id == Block.snow.blockID;
    }

    private static boolean isLiquid(int id) {
        Block b = id > 0 && id < Block.blocksList.length ? Block.blocksList[id] : null;
        return b != null && b.blockMaterial != null && b.blockMaterial.isLiquid();
    }

    /** BTW lets snow settle on top of grass tufts and flowers: from afar that is snowy ground. */
    private static int skipTuft(Blocks col, int i, int id, int y) {
        if (isSnow(id) && y > 1) {
            int below = col.id(i, y - 1);
            if (below > 0 && !isSurface(below) && !isTree(below))
                return y - 1;
        }
        return y;
    }

    /** A snow layer is (meta + 1) / 8 high: more than half a block counts as a full block. */
    private static int surfaceHeight(int id, int meta, int y) {
        return isSnow(id) ? y + ((meta & 7) >= 4 ? 1 : 0) : y + 1;
    }

    private static void setLayer(LodSample.Layer l, int i, Blocks col, int y) {
        int id = col.id(i, y), meta = col.meta(i, y);
        y = skipTuft(col, i, id, y);
        l.height[i] = (short) surfaceHeight(id, meta, y);
        l.block[i] = (short) id;
        l.meta[i] = (byte) meta;
        int sy = isSnow(id) && y > 0 && col.id(i, y - 1) > 0 ? y - 1 : y;
        l.sideBlock[i] = (short) col.id(i, sy);
        l.sideMeta[i] = (byte) col.meta(i, sy);
        l.depth[i] = 0;
        if (isWater(id) || isIce(id))
            scanWater(l.depth, l.floorBlock, l.floorMeta, i, col, isIce(id) ? y - 1 : y);
    }

    /** Water column from fy down: depth and the block under it. */
    private static void scanWater(byte[] depth, short[] floorBlock, byte[] floorMeta, int i, Blocks col, int fy) {
        int d = 0;
        while (fy >= 0 && isWater(col.id(i, fy))) {
            fy--;
            d++;
        }
        depth[i] = (byte) Math.min(127, d);
        if (fy >= 0) {
            floorBlock[i] = (short) col.id(i, fy);
            floorMeta[i] = (byte) col.meta(i, fy);
        }
    }

    static void scan(LodSample s, int i, Blocks col, int top) {
        for (int y = top; y >= 0; y--) {
            int id = col.id(i, y);
            if (!isSurface(id))
                continue;
            int meta = col.meta(i, y);
            boolean snowLayer = isSnow(id);
            y = skipTuft(col, i, id, y);
            s.height[i] = (short) surfaceHeight(id, meta, y);
            s.block[i] = (short) id;
            s.meta[i] = (byte) meta;
            s.sideBlock[i] = (short) id;
            s.sideMeta[i] = s.meta[i];
            if (snowLayer && y > 0 && col.id(i, y - 1) > 0) {
                s.sideBlock[i] = (short) col.id(i, y - 1);
                s.sideMeta[i] = (byte) col.meta(i, y - 1);
            } else if (isWater(id)) {
                scanWater(s.depth, s.floorBlock, s.floorMeta, i, col, y);
            } else if (isIce(id)) {
                // Real ice is translucent: the water under it shows through.
                scanWater(s.depth, s.floorBlock, s.floorMeta, i, col, y - 1);
            }
            LodSample.Layer ground = s.ground;
            ground.height[i] = s.height[i];
            ground.block[i] = s.block[i];
            ground.meta[i] = s.meta[i];
            ground.sideBlock[i] = s.sideBlock[i];
            ground.sideMeta[i] = s.sideMeta[i];
            int crown = isTree(id) ? y : (snowLayer && y > 0 && isTree(col.id(i, y - 1)) ? y - 1 : -1);
            if (crown >= 0) {
                // Ground under the top crown: the next surface (often a lower crown or bush); logs don't count.
                int gy = crown;
                while (gy >= 0 && isLeaves(col.id(i, gy)))
                    gy--;
                for (; gy >= 0; gy--) {
                    int gid = col.id(i, gy);
                    if (gid <= 0 || isLog(gid) || !isSurface(gid))
                        continue;
                    setLayer(ground, i, col, gy);
                    break;
                }
                // A trunk is a log standing on the soil; logs only higher up are branches.
                for (int sy = gy; sy >= 0; sy--) {
                    int sid = col.id(i, sy);
                    if (sid <= 0 || isTree(sid) || !isSurface(sid))
                        continue;
                    if (isLog(col.id(i, sy + 1)))
                        s.trunk[i] = 1;
                    // A high lower crown would become a pillar of leaves: show the soil instead.
                    if (gy - sy > 3)
                        setLayer(ground, i, col, sy);
                    int t = crown;
                    while (t >= 0 && isTree(col.id(i, t)))
                        t--;
                    if (t - sy >= 16 && col.hasAirLayer(sy + 1, t)) {
                        // Beyond the edge of a floating island
                        s.slab[i] = (short) (s.height[i] - (t + 1));
                        s.slabBottom[i] = (short) col.state(i, t + 1);
                    } else if (col.layers(i, sy, 2) > 1) {
                        setLayer(s.base(), i, col, col.layerTop[1]);
                        s.groundSlab[i] = (short) (ground.height[i] - col.layerBottom[0]);
                        s.groundBottom[i] = (short) col.state(i, col.layerBottom[0]);
                    }
                    break;
                }
            } else if (!isLiquid(id) && !isIce(id) || y > col.airLayer) {
                // A top over an open gap (overhang, bridge, floating island) floats above the ground instead of being a pillar.
                int n = col.layers(i, snowLayer ? y - 1 : y, 3);
                if (n > 1) {
                    setLayer(ground, i, col, col.layerTop[1]);
                    s.slab[i] = (short) (s.height[i] - col.layerBottom[0]);
                    s.slabBottom[i] = (short) col.state(i, col.layerBottom[0]);
                }
                if (n > 2) {
                    setLayer(s.base(), i, col, col.layerTop[2]);
                    s.groundSlab[i] = (short) (ground.height[i] - col.layerBottom[1]);
                    s.groundBottom[i] = (short) col.state(i, col.layerBottom[1]);
                }
            }
            return;
        }
    }

    private static final byte[] NO_LIGHT = new byte[2048];

    /** Must be called on the thread that owns the chunk. */
    public static LodSample sample(Chunk chunk, int source) {
        LodSample s = new LodSample(chunk.xPosition, chunk.zPosition, source);
        int top = chunk.getTopFilledSegment() + 15;
        ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        int dark = 0;
        while (dark < sections.length && sections[dark] != null && noLight(sections[dark].getSkylightArray()))
            dark++;
        byte[] biomes = chunk.getBiomeArray();
        Blocks col = new Blocks() {
            int id(int i, int y) { return chunk.getBlockID(i & 15, y, i >> 4); }
            int meta(int i, int y) { return chunk.getBlockMetadata(i & 15, y, i >> 4); }
            int sky(int i, int y) { return chunk.getSavedLightValue(EnumSkyBlock.Sky, i & 15, y, i >> 4); }
        };
        col.init(top, dark << 4);
        for (int i = 0; i < 256; i++) {
            scan(s, i, col, top);
            s.biome[i] = biomes != null && biomes.length == 256 ? biomes[i] : 0;
        }
        return s;
    }

    private static boolean noLight(NibbleArray light) {
        return light == null || Arrays.equals(light.data, NO_LIGHT);
    }

    /** Raw generator layout: x << 11 | z << 7 | y, 128 high. */
    public static LodSample sampleRaw(int cx, int cz, short[] blocks, byte[] metas, byte[] biomeIds, int source) {
        LodSample s = new LodSample(cx, cz, source);
        int top = blocks.length / 256 - 1;
        Blocks col = new Blocks() {
            int index(int i, int y) { return (i & 15) << 11 | i >> 4 << 7 | y; }
            int id(int i, int y) { return blocks[index(i, y)]; }
            int meta(int i, int y) { return metas != null ? metas[index(i, y)] : 0; }
            int sky(int i, int y) { return -1; }
        };
        col.init(top, Integer.MAX_VALUE);
        for (int i = 0; i < 256; i++) {
            scan(s, i, col, top);
            s.biome[i] = biomeIds[i];
        }
        return s;
    }

    public static LodSample sampleNBT(NBTTagCompound level, int cx, int cz, int source) {
        NBTTagList sections = level.getTagList("Sections");
        byte[][] blocks = new byte[16][];
        byte[][] add = new byte[16][];
        byte[][] data = new byte[16][];
        byte[][] sky = new byte[16][];
        int maxSection = -1;
        for (int k = 0; k < sections.tagCount(); k++) {
            NBTTagCompound sec = (NBTTagCompound) sections.tagAt(k);
            int y = sec.getByte("Y") & 255;
            if (y >= 16)
                continue;
            blocks[y] = sec.getByteArray("Blocks");
            if (sec.hasKey("Add"))
                add[y] = sec.getByteArray("Add");
            data[y] = sec.getByteArray("Data");
            if (sec.hasKey("SkyLight"))
                sky[y] = sec.getByteArray("SkyLight");
            if (blocks[y] != null && blocks[y].length == 4096)
                maxSection = Math.max(maxSection, y);
        }
        byte[] biomes = level.hasKey("Biomes") ? level.getByteArray("Biomes") : null;
        int dark = 0;
        while (dark < 16 && blocks[dark] != null
                && (sky[dark] == null || sky[dark].length != 2048 || Arrays.equals(sky[dark], NO_LIGHT)))
            dark++;

        LodSample s = new LodSample(cx, cz, source);
        Blocks col = new Blocks() {
            int id(int i, int y) {
                byte[] b = blocks[y >> 4];
                if (b == null || b.length != 4096)
                    return 0;
                int idx = (y & 15) << 8 | i;
                int id = b[idx] & 255;
                if (add[y >> 4] != null)
                    id |= nibble(add[y >> 4], idx) << 8;
                return id;
            }

            int meta(int i, int y) {
                byte[] d = data[y >> 4];
                return d != null ? nibble(d, (y & 15) << 8 | i) : 0;
            }

            // Sections that are all air aren't saved: open sky.
            int sky(int i, int y) {
                byte[] l = sky[y >> 4];
                return blocks[y >> 4] == null ? 15 : l != null && l.length == 2048 ? nibble(l, (y & 15) << 8 | i) : -1;
            }
        };
        int top = maxSection * 16 + 15;
        col.init(top, dark << 4);
        for (int i = 0; i < 256; i++) {
            scan(s, i, col, top);
            s.biome[i] = biomes != null && biomes.length == 256 ? biomes[i] : 0;
        }
        return s;
    }

    private static int nibble(byte[] arr, int idx) {
        int v = arr[idx >> 1];
        return (idx & 1) == 0 ? v & 15 : (v >> 4) & 15;
    }
}
