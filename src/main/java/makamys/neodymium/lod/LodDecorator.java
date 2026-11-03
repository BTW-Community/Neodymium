package makamys.neodymium.lod;

import net.minecraft.src.*;

/**
 * Cheap stand-in for the world generator's decoration pass, applied to samples of chunks that haven't
 * been decorated (generated for LOD only, or saved but not yet populated). Without it, forests would show
 * up as bare grass and cold biomes without snow and ice, which doesn't match the real terrain next to them.
 * <p>
 * Trees are placed on a jittered 5x5 grid with the density of the biome's {@code treesPerChunk}, using a
 * deterministic hash, so the result is stable (but not identical to where the real trees will grow).
 * Cold biomes get snow on top and ice on water, like vanilla's freezing pass. Thread-safe.
 */
public final class LodDecorator {
    private static final int GRID = 5;

    private LodDecorator() {}

    private static final boolean DEBUG_OFF = Boolean.getBoolean("neodymium.lod.debugNoDecorate");

    public static void decorate(LodSample s) {
        if (DEBUG_OFF)
            return;
        int snowId = Block.snow != null ? Block.snow.blockID : -1;
        int iceId = Block.ice != null ? Block.ice.blockID : -1;
        int leavesId = Block.leaves != null ? Block.leaves.blockID : -1;
        int grassId = Block.grass != null ? Block.grass.blockID : -1;
        int dirtId = Block.dirt != null ? Block.dirt.blockID : -1;
        int baseX = s.chunkX << 4, baseZ = s.chunkZ << 4;

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int i = z << 4 | x;
                int ground = s.height[i];
                if (ground <= 0)
                    continue;
                BiomeGenBase biome = biome(s.biome[i]);
                if (biome == null)
                    continue;
                int id = s.block[i];

                if (leavesId > 0 && (id == grassId || id == dirtId)) {
                    long packed = canopyTop(biome, baseX + x, baseZ + z, ground);
                    int canopy = (int) (packed & 0xFFFF);
                    int under = (int) (packed >>> 32);
                    if (canopy > ground) {
                        s.trunk[i] = (byte) (packed >>> 16 & 1);
                        s.groundHeight[i] = (short) ground;
                        s.groundBlock[i] = (short) id;
                        s.groundMeta[i] = s.meta[i];
                        if (under > ground && under <= ground + 3 && under < canopy - 4) {
                            // A smaller tree's crown under the big one: that is what shows below it.
                            s.groundHeight[i] = (short) under;
                            s.groundBlock[i] = (short) leavesId;
                            s.groundMeta[i] = (byte) leafType(biome, baseX + x, baseZ + z);
                        }
                        s.height[i] = (short) canopy;
                        s.block[i] = (short) leavesId;
                        s.meta[i] = (byte) leafType(biome, baseX + x, baseZ + z);
                        s.sideBlock[i] = s.block[i];
                        s.sideMeta[i] = s.meta[i];
                        id = leavesId;
                    }
                }

                if (biome.getFloatTemperature() < 0.15f) {
                    Block b = id > 0 && id < Block.blocksList.length ? Block.blocksList[id] : null;
                    if (b != null && b.blockMaterial == Material.water) {
                        if (iceId > 0) {
                            s.block[i] = s.sideBlock[i] = (short) iceId;
                            s.meta[i] = s.sideMeta[i] = 0;
                            s.depth[i] = 0;
                        }
                    } else if (snowId > 0 && b != null && b.blockMaterial != Material.lava && id != snowId) {
                        if (s.groundHeight[i] < s.height[i] || s.groundBlock[i] == id) {
                            s.groundBlock[i] = (short) snowId; // snow on the ground under the trees too
                            s.groundMeta[i] = 0;
                        }
                        // Snow layer on top; the block below keeps showing on the sides.
                        s.sideBlock[i] = (short) id;
                        s.sideMeta[i] = s.meta[i];
                        s.block[i] = (short) snowId;
                        s.meta[i] = 0;
                    }
                }
            }
        }
    }

    private static BiomeGenBase biome(byte id) {
        int b = id & 255;
        return b < BiomeGenBase.biomeList.length ? BiomeGenBase.biomeList[b] : null;
    }

    /**
     * Height of the tree canopy over this column ({@code ground} if there is no tree) in the low 16 bits,
     * bit 16 set if the column is a trunk.
     */
    private static long canopyTop(BiomeGenBase biome, int wx, int wz, int ground) {
        if (biome.theBiomeDecorator == null)
            return ground;
        int trees = biome.theBiomeDecorator.treesPerChunk;
        if (trees <= 0)
            return ground;
        double p = Math.min(0.75, trees * (double) (GRID * GRID) / 256.0);
        int threshold = (int) (p * 65536);
        boolean conifer = isConifer(biome);
        boolean jungle = biome instanceof BiomeGenJungle;
        int gx0 = Math.floorDiv(wx, GRID), gz0 = Math.floorDiv(wz, GRID);
        int best = ground, second = ground;
        boolean trunk = false;
        for (int gz = gz0 - 1; gz <= gz0 + 1; gz++) {
            for (int gx = gx0 - 1; gx <= gx0 + 1; gx++) {
                int h = hash(gx, gz);
                if ((h & 0xFFFF) >= threshold)
                    continue;
                int cx = gx * GRID + 1 + ((h >>> 16) & 3) % 3;
                int cz = gz * GRID + 1 + ((h >>> 18) & 3) % 3;
                // Tree type. Jungles mix like vanilla's: about half bushes, a third small jungle trees,
                // a few huge 2x2 jungle trees and big oaks.
                int radius = 2, height = (conifer ? 7 : 5) + ((h >>> 20) & 3);
                boolean shrub = false, huge = false, flat = false;
                if (jungle) {
                    int type = (h >>> 24) & 15;
                    if (type < 7) {
                        shrub = true;
                        height = 1 + ((h >>> 20) & 1);
                    } else if (type < 13) {
                        height = 5 + ((h >>> 20) & 7);
                    } else if (type < 14) {
                        huge = true;
                        radius = 4;
                        height = 12 + ((h >>> 20) & 7);
                        flat = true;
                    } else {
                        radius = 3;
                        height = 8 + ((h >>> 20) & 3);
                    }
                }
                int dx = wx - cx, dz = wz - cz;
                if (huge) {
                    // The 2x2 trunk is at (cx, cz)..(cx + 1, cz + 1): measure from its middle.
                    if (dx > 0) dx--;
                    if (dz > 0) dz--;
                }
                dx = Math.abs(dx);
                dz = Math.abs(dz);
                int d = Math.max(dx, dz);
                if (d > radius)
                    continue;
                // Like real crowns: outermost corners mostly missing, others randomly.
                if (dx == radius && dz == radius)
                    continue;
                if (d == radius && (dx == radius || dz == radius) && ((hash(wx, wz) >>> 7) & 3) == 0)
                    continue;
                int top;
                if (shrub)
                    top = ground + height - (d == 2 ? 1 : 0);
                else if (flat)
                    top = ground + height - (d <= 2 ? 0 : 1);
                else
                    // Conifers are cones; broadleaf crowns have a small top layer and a wider one 2 blocks lower.
                    top = ground + height - (conifer ? d * 2 : (d <= 1 ? 0 : 2))
                            // vanilla leaves out corners of the top layers at random: rounder crowns
                            - (!conifer && dx == 1 && dz == 1 && ((hash(wx, wz) >>> 11) & 1) == 0 ? 1 : 0);
                if (top > best) {
                    second = best;
                    best = top;
                    trunk = !shrub && d == 0;
                } else if (top > second) {
                    second = top;
                }
            }
        }
        return best | (trunk ? 1 << 16 : 0) | (long) second << 32;
    }

    private static boolean isConifer(BiomeGenBase biome) {
        return biome instanceof BiomeGenTaiga || biome instanceof BiomeGenSnow || biome.getFloatTemperature() < 0.3f;
    }

    /** Vanilla leaf metadata: 0 oak, 1 spruce, 2 birch, 3 jungle. */
    private static int leafType(BiomeGenBase biome, int wx, int wz) {
        if (biome instanceof BiomeGenJungle)
            return 3;
        if (isConifer(biome))
            return 1;
        if (biome instanceof BiomeGenForest && (hash(Math.floorDiv(wx, GRID), Math.floorDiv(wz, GRID)) >>> 28) < 3)
            return 2;
        return 0;
    }

    private static int hash(int x, int z) {
        int h = x * 0x27D4EB2D ^ z * 0x165667B1;
        h ^= h >>> 15;
        h *= 0x2C1B3C6D;
        h ^= h >>> 12;
        h *= 0x297A2D39;
        h ^= h >>> 15;
        return h;
    }
}
