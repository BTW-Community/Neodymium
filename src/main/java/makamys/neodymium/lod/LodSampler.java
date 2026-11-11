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

    interface Column {
        int id(int y);

        int meta(int y);

        /** Sky light, -1 = unknown */
        int sky(int y);
    }

    static boolean isSurface(int id) {
        if (id <= 0 || id >= Block.blocksList.length)
            return false;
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
    private static int skipTuft(Column col, int id, int y) {
        if (isSnow(id) && y > 1) {
            int below = col.id(y - 1);
            if (below > 0 && !isSurface(below) && !isTree(below))
                return y - 1;
        }
        return y;
    }

    /** A snow layer is (meta + 1) / 8 high: more than half a block counts as a full block. */
    private static int surfaceHeight(int id, int meta, int y) {
        return isSnow(id) ? y + ((meta & 7) >= 4 ? 1 : 0) : y + 1;
    }

    private static void setGround(LodSample s, int i, Column col, int y) {
        int id = col.id(y), meta = col.meta(y);
        y = skipTuft(col, id, y);
        s.groundHeight[i] = (short) surfaceHeight(id, meta, y);
        s.groundBlock[i] = (short) id;
        s.groundMeta[i] = (byte) meta;
        int sy = isSnow(id) && y > 0 && col.id(y - 1) > 0 ? y - 1 : y;
        s.groundSideBlock[i] = (short) col.id(sy);
        s.groundSideMeta[i] = (byte) col.meta(sy);
    }

    /** Water column from fy down: depth and the block under it. */
    private static void scanWater(LodSample s, int i, Column col, int fy) {
        int d = 0;
        while (fy >= 0 && isWater(col.id(fy))) {
            fy--;
            d++;
        }
        s.depth[i] = (byte) Math.min(127, d);
        if (fy >= 0) {
            s.floorBlock[i] = (short) col.id(fy);
            s.floorMeta[i] = (byte) col.meta(fy);
        }
    }

    /** darkBelow: no column has sky light below this height, so a gap down there can't be a sky-lit one. */
    static void scan(LodSample s, int i, Column col, int top, int darkBelow) {
        for (int y = top; y >= 0; y--) {
            int id = col.id(y);
            if (!isSurface(id))
                continue;
            int meta = col.meta(y);
            boolean snowLayer = isSnow(id);
            y = skipTuft(col, id, y);
            s.height[i] = (short) surfaceHeight(id, meta, y);
            s.block[i] = (short) id;
            s.meta[i] = (byte) meta;
            s.sideBlock[i] = (short) id;
            s.sideMeta[i] = s.meta[i];
            if (snowLayer && y > 0 && col.id(y - 1) > 0) {
                s.sideBlock[i] = (short) col.id(y - 1);
                s.sideMeta[i] = (byte) col.meta(y - 1);
            } else if (isWater(id)) {
                scanWater(s, i, col, y);
            } else if (isIce(id)) {
                // Real ice is translucent: the water under it shows through.
                scanWater(s, i, col, y - 1);
            }
            s.groundHeight[i] = s.height[i];
            s.groundBlock[i] = s.block[i];
            s.groundMeta[i] = s.meta[i];
            s.groundSideBlock[i] = s.sideBlock[i];
            s.groundSideMeta[i] = s.sideMeta[i];
            int crown = isTree(id) ? y : (snowLayer && y > 0 && isTree(col.id(y - 1)) ? y - 1 : -1);
            if (crown >= 0) {
                // Ground under the top crown: the next surface (often a lower crown or bush); logs don't count.
                int gy = crown;
                while (gy >= 0 && isLeaves(col.id(gy)))
                    gy--;
                for (; gy >= 0; gy--) {
                    int gid = col.id(gy);
                    if (gid <= 0 || isLog(gid) || !isSurface(gid))
                        continue;
                    setGround(s, i, col, gy);
                    break;
                }
                // A trunk is a log standing on the soil; logs only higher up are branches.
                for (int sy = gy; sy >= 0; sy--) {
                    int sid = col.id(sy);
                    if (sid <= 0 || isTree(sid) || !isSurface(sid))
                        continue;
                    if (isLog(col.id(sy + 1)))
                        s.trunk[i] = 1;
                    // A high lower crown would become a pillar of leaves: show the soil instead.
                    if (gy - sy > 3)
                        setGround(s, i, col, sy);
                    break;
                }
            } else if (!isLiquid(id) && !isIce(id)) {
                // A top over a sky-lit gap (overhang, bridge, floating island) floats above the ground instead of being a
                // pillar. Caves are dark.
                int b = snowLayer ? y - 1 : y, t = b;
                while (t >= darkBelow && isSurface(col.id(t)))
                    t--;
                if (t >= darkBelow) {
                    int gy = t, light = 0;
                    while (gy >= 0 && !isSurface(col.id(gy)))
                        light = Math.max(light, col.sky(gy--));
                    if (gy >= 0 && b > t && t - gy >= 3 && light > 0 && !isLiquid(col.id(gy))) {
                        setGround(s, i, col, gy);
                        s.slab[i] = (byte) Math.min(127, s.height[i] - (t + 1));
                    }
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
        int darkBelow = dark << 4;
        byte[] biomes = chunk.getBiomeArray();
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int i = z << 4 | x;
                final int fx = x, fz = z;
                scan(s, i, new Column() {
                    public int id(int y) { return chunk.getBlockID(fx, y, fz); }
                    public int meta(int y) { return chunk.getBlockMetadata(fx, y, fz); }
                    public int sky(int y) { return chunk.getSavedLightValue(EnumSkyBlock.Sky, fx, y, fz); }
                }, top, darkBelow);
                s.biome[i] = biomes != null && biomes.length == 256 ? biomes[i] : 0;
            }
        }
        return s;
    }

    private static boolean noLight(NibbleArray light) {
        return light == null || Arrays.equals(light.data, NO_LIGHT);
    }

    /** Raw generator layout: x << 11 | z << 7 | y, 128 high. */
    public static LodSample sampleRaw(int cx, int cz, short[] blocks, byte[] metas, byte[] biomeIds, int source) {
        LodSample s = new LodSample(cx, cz, source);
        int height = blocks.length / 256;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int i = z << 4 | x;
                final int base = x << 11 | z << 7;
                scan(s, i, new Column() {
                    public int id(int y) { return blocks[base | y]; }
                    public int meta(int y) { return metas != null ? metas[base | y] : 0; }
                    public int sky(int y) { return -1; }
                }, height - 1, Integer.MAX_VALUE);
                s.biome[i] = biomeIds[i];
            }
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
        int darkBelow = dark << 4;

        LodSample s = new LodSample(cx, cz, source);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int i = z << 4 | x;
                final int col = z << 4 | x;
                scan(s, i, new Column() {
                    public int id(int y) {
                        byte[] b = blocks[y >> 4];
                        if (b == null || b.length != 4096)
                            return 0;
                        int idx = (y & 15) << 8 | col;
                        int id = b[idx] & 255;
                        if (add[y >> 4] != null)
                            id |= nibble(add[y >> 4], idx) << 8;
                        return id;
                    }

                    public int meta(int y) {
                        byte[] d = data[y >> 4];
                        return d != null ? nibble(d, (y & 15) << 8 | col) : 0;
                    }

                    // Sections that are all air aren't saved: open sky.
                    public int sky(int y) {
                        byte[] l = sky[y >> 4];
                        return blocks[y >> 4] == null ? 15 : l != null && l.length == 2048 ? nibble(l, (y & 15) << 8 | col) : -1;
                    }
                }, maxSection * 16 + 15, darkBelow);
                s.biome[i] = biomes != null && biomes.length == 256 ? biomes[i] : 0;
            }
        }
        return s;
    }

    private static int nibble(byte[] arr, int idx) {
        int v = arr[idx >> 1];
        return (idx & 1) == 0 ? v & 15 : (v >> 4) & 15;
    }
}
