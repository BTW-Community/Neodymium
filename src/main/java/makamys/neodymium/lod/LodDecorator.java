package makamys.neodymium.lod;

import makamys.neodymium.mixin.lod.WorldGenHugeTreesAccessor;
import makamys.neodymium.mixin.lod.WorldGenTreesAccessor;
import net.minecraft.src.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Cheap stand-in for the world generator's decoration pass, applied to samples of chunks that haven't
 * been decorated (generated for LOD only, or saved but not yet populated). Without it, forests would show
 * up as bare grass and cold biomes without snow and ice, which doesn't match the real terrain next to them.
 * <p>
 * Trees follow vanilla's decoration statistically (the exact trees depend on the whole population pass,
 * lakes and dungeons included, which would need a real world): each chunk's population places
 * {@code treesPerChunk} (+1 one time in ten) trees at random in the 16x16 area offset by 8 blocks, of the
 * types the biome picks ({@link BiomeGenBase#getRandomWorldGenForTrees}), with their real shapes and height
 * ranges. A tree can't grow where an earlier one's crown already is (vanilla needs grass or dirt under it),
 * which is what limits jungles. Everything is a deterministic function of the populating chunk, so
 * neighboring samples agree. Cold biomes get snow on top and ice on water, like vanilla's freezing pass.
 * Thread-safe.
 */
public final class LodDecorator {
    private LodDecorator() {}

    private static final boolean DEBUG_OFF = Boolean.getBoolean("neodymium.lod.debugNoDecorate");

    private static final int OAK = 0, BIRCH = 1, BIG = 2, SPRUCE = 3, PINE = 4, HUGE = 5, SHRUB = 6, SWAMP = 7;
    /** Furthest a crown reaches from its trunk (huge jungle trees). */
    private static final int MAX_REACH = 6;

    private static final class Tree {
        final int x, z, type, h, r, leaf;
        /** Hangs vines around its trunk and crown (jungle and swamp trees). */
        final boolean vines;
        /** Height of the ground the tree stands on (set when placed into a sample). */
        int base;

        Tree(int x, int z, int type, int h, int r, int leaf, boolean vines) {
            this.x = x;
            this.z = z;
            this.type = type;
            this.h = h;
            this.r = r;
            this.leaf = leaf;
            this.vines = vines;
        }
    }

    public static void decorate(LodSample s) {
        if (DEBUG_OFF)
            return;
        int snowId = Block.snow != null ? Block.snow.blockID : -1;
        int iceId = Block.ice != null ? Block.ice.blockID : -1;
        int leavesId = Block.leaves != null ? Block.leaves.blockID : -1;
        int grassId = Block.grass != null ? Block.grass.blockID : -1;
        int dirtId = Block.dirt != null ? Block.dirt.blockID : -1;
        int baseX = s.chunkX << 4, baseZ = s.chunkZ << 4;

        List<Tree> trees = leavesId > 0 ? treesAround(s, grassId, dirtId) : Collections.emptyList();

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

                if (!trees.isEmpty() && (id == grassId || id == dirtId)) {
                    int wx = baseX + x, wz = baseZ + z;
                    int best = ground, second = ground, bestLeaf = 0, secondLeaf = 0;
                    boolean trunk = false;
                    for (Tree t : trees) {
                        int top = crownTop(t, wx - t.x, wz - t.z, wx, wz);
                        if (top < 0)
                            continue;
                        // Measured from the ground the tree stands on: on slopes, crowns reach out over lower
                        // ground (and into higher ground, where they are hidden).
                        top += t.base;
                        if (top > best) {
                            second = best;
                            secondLeaf = bestLeaf;
                            best = top;
                            bestLeaf = t.leaf;
                            trunk = isTrunk(t, wx - t.x, wz - t.z);
                        } else if (top > second) {
                            second = top;
                            secondLeaf = t.leaf;
                        }
                    }
                    if (best > ground) {
                        s.trunk[i] = (byte) (trunk ? 1 : 0);
                        s.groundHeight[i] = (short) ground;
                        s.groundBlock[i] = (short) id;
                        s.groundMeta[i] = s.meta[i];
                        if (second > ground && second <= ground + 3 && second < best - 4) {
                            // A smaller tree's crown (or bush) under the big one: that is what shows below it.
                            s.groundHeight[i] = (short) second;
                            s.groundBlock[i] = (short) leavesId;
                            s.groundMeta[i] = (byte) secondLeaf;
                        }
                        s.height[i] = (short) best;
                        s.block[i] = (short) leavesId;
                        s.meta[i] = (byte) bestLeaf;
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

    // ------------------------------------------------------------------------------------------------
    // Tree placement
    // ------------------------------------------------------------------------------------------------

    /**
     * The trees whose crowns can reach into the sample's chunk: those of the populations of this chunk and
     * its -x, -z and -x-z neighbors (population places trees offset by 8 blocks), that survive.
     */
    private static List<Tree> treesAround(LodSample s, int grassId, int dirtId) {
        List<Tree> out = new ArrayList<>();
        int x0 = (s.chunkX << 4) - MAX_REACH, x1 = (s.chunkX << 4) + 15 + MAX_REACH;
        int z0 = (s.chunkZ << 4) - MAX_REACH, z1 = (s.chunkZ << 4) + 15 + MAX_REACH;
        for (int pz = s.chunkZ - 1; pz <= s.chunkZ; pz++) {
            for (int px = s.chunkX - 1; px <= s.chunkX; px++) {
                for (Tree t : surviving(s, px, pz)) {
                    if (t.x < x0 || t.x > x1 || t.z < z0 || t.z > z1)
                        continue;
                    // A tree needs grass or dirt: where its trunk is in this chunk, that is known.
                    int lx = t.x - (s.chunkX << 4), lz = t.z - (s.chunkZ << 4);
                    if (lx >= 0 && lx < 16 && lz >= 0 && lz < 16) {
                        int id = s.block[lz << 4 | lx];
                        if (id != grassId && id != dirtId)
                            continue;
                    }
                    // Outside the chunk the ground is unknown: the nearest column stands in.
                    int cl = Math.max(0, Math.min(15, lz)) << 4 | Math.max(0, Math.min(15, lx));
                    Tree placed = new Tree(t.x, t.z, t.type, t.h, t.r, t.leaf, t.vines);
                    placed.base = s.height[cl];
                    out.add(placed);
                }
            }
        }
        return out;
    }

    /**
     * The trees of population {@code (px, pz)} that can grow: not under the crown of an earlier tree of the
     * same population, or of the (unfiltered) trees of the populations before it.
     */
    private static List<Tree> surviving(LodSample s, int px, int pz) {
        List<Tree> before = new ArrayList<>();
        before.addAll(placed(s, px - 1, pz));
        before.addAll(placed(s, px, pz - 1));
        before.addAll(placed(s, px - 1, pz - 1));
        List<Tree> mine = placed(s, px, pz);
        List<Tree> out = new ArrayList<>(mine.size());
        for (Tree t : mine) {
            if (covered(t, before) || covered(t, out) || t.type != SHRUB && (nearVines(t, before) || nearVines(t, out))
                    || (t.type == SPRUCE || t.type == PINE) && (nearTrunk(t, before) || nearTrunk(t, out)))
                continue;
            out.add(t);
        }
        return out;
    }

    /** Spruces and pines need their crown's space free of wood (unlike oaks): other trunks stop them. */
    private static boolean nearTrunk(Tree t, List<Tree> others) {
        for (Tree o : others) {
            if (o.type != SHRUB && Math.max(Math.abs(t.x - o.x), Math.abs(t.z - o.z)) <= t.r)
                return true;
        }
        return false;
    }

    /**
     * Whether vines of an earlier tree are in the space this tree needs: vanilla's tree generators only grow
     * through air, leaves, wood and soil, and jungle (and swamp) trees hang vines around their crowns and
     * trunks. This is what thins out the big trees of real jungles.
     */
    private static boolean nearVines(Tree t, List<Tree> others) {
        for (Tree o : others) {
            if (!o.vines)
                continue;
            // Huge trees need 2 blocks of room all the way up; small ones mostly 1.
            int d = Math.max(Math.abs(t.x - o.x), Math.abs(t.z - o.z));
            if (d <= o.r + (t.type == HUGE ? 2 : 0))
                return true;
        }
        return false;
    }

    private static boolean covered(Tree t, List<Tree> others) {
        for (Tree o : others) {
            int dx = t.x - o.x, dz = t.z - o.z;
            if (Math.abs(dx) <= MAX_REACH && Math.abs(dz) <= MAX_REACH && crownTop(o, dx, dz, t.x, t.z) >= 0)
                return true;
        }
        return false;
    }

    /** The trees a population places, before checking where they can grow. */
    private static List<Tree> placed(LodSample s, int px, int pz) {
        // Vanilla takes the biome at the far corner of the populated area.
        BiomeGenBase biome = biomeNear(s, (px << 4) + 16, (pz << 4) + 16);
        List<Tree> out = new ArrayList<>();
        if (biome == null || biome.theBiomeDecorator == null)
            return out;
        int n = biome.theBiomeDecorator.treesPerChunk;
        Random rand = new Random(seed(px, pz));
        if (rand.nextInt(10) == 0)
            n++;
        for (int k = 0; k < n; k++) {
            int x = (px << 4) + rand.nextInt(16) + 8;
            int z = (pz << 4) + rand.nextInt(16) + 8;
            WorldGenerator gen;
            try {
                gen = biome.getRandomWorldGenForTrees(rand);
            } catch (Throwable e) {
                gen = null;
            }
            out.add(tree(gen, x, z, rand));
        }
        return out;
    }

    /** A tree of the generator's type, with the height (and size) the generator would pick. */
    private static Tree tree(WorldGenerator gen, int x, int z, Random rand) {
        if (gen instanceof WorldGenHugeTrees) {
            WorldGenHugeTreesAccessor a = (WorldGenHugeTreesAccessor) gen;
            return new Tree(x, z, HUGE, a.getBaseHeight() + rand.nextInt(3), 5, a.getLeavesMetadata() & 3, true);
        }
        if (gen instanceof WorldGenShrub)
            return new Tree(x, z, SHRUB, 2, 2, 0, false);
        if (gen instanceof WorldGenBigTree) {
            // Up to 16 high where there is room; among other trees they are cut down to what fits.
            int h = 5 + rand.nextInt(7);
            return new Tree(x, z, BIG, h, h < 8 ? 2 : 3, 0, false);
        }
        if (gen instanceof WorldGenTaiga1)
            return new Tree(x, z, PINE, 7 + rand.nextInt(5), 1, 1, false);
        if (gen instanceof WorldGenTaiga2)
            return new Tree(x, z, SPRUCE, 6 + rand.nextInt(4), 2 + (rand.nextInt(4) == 0 ? 1 : 0), 1, false);
        if (gen instanceof WorldGenForest)
            return new Tree(x, z, BIRCH, 5 + rand.nextInt(3), 2, 2, false);
        if (gen instanceof WorldGenSwamp)
            return new Tree(x, z, SWAMP, 5 + rand.nextInt(4), 3, 0, true);
        if (gen instanceof WorldGenTrees) {
            WorldGenTreesAccessor a = (WorldGenTreesAccessor) gen;
            boolean jungle = (a.getMetaLeaves() & 3) == 3;
            return new Tree(x, z, OAK, a.getMinTreeHeight() + rand.nextInt(3), 2, a.getMetaLeaves() & 3, jungle);
        }
        return new Tree(x, z, OAK, 4 + rand.nextInt(3), 2, 0, false);
    }

    /**
     * Top of the tree's crown over the column at offset (dx, dz) from its trunk, relative to the ground, or -1
     * if the crown doesn't cover it. Shapes follow the vanilla generators; their random corner leaves come
     * from a hash of the column.
     */
    private static int crownTop(Tree t, int dx, int dz, int wx, int wz) {
        int ax = Math.abs(dx), az = Math.abs(dz);
        int d = Math.max(ax, az);
        int h = t.h;
        int rnd = hash(wx, wz);
        switch (t.type) {
            case OAK:
            case BIRCH: {
                // Leaves from h - 3 to h: two layers of radius 2, then two of radius 1; corners at random.
                if (d > 2)
                    return -1;
                if (d == 2)
                    return ax == 2 && az == 2 && (rnd & 3) == 0 ? -1 : h - 1;
                if (d == 1 && ax == 1 && az == 1 && (rnd & 4) == 0)
                    return h;
                return h + 1;
            }
            case SWAMP: {
                if (d > 3)
                    return -1;
                if (d == 3)
                    return ax == 3 && az == 3 && (rnd & 3) == 0 ? -1 : h - 1;
                if (d == 2 && ax == 2 && az == 2 && (rnd & 4) == 0)
                    return h;
                return h + 1;
            }
            case BIG: {
                // Leaf clusters around the branch ends make a rounded crown.
                int r = t.r, d2 = dx * dx + dz * dz;
                if (d2 > r * r + r)
                    return -1;
                return h + 1 - d2 * 3 / Math.max(1, r * r);
            }
            case SPRUCE: {
                // A cone: the radius grows by one every two layers down.
                if (d > t.r || ax == t.r && az == t.r)
                    return -1;
                return h + 1 - 2 * d;
            }
            case PINE: {
                // A small crown at the top of a long bare trunk.
                if (d > 1 || ax == 1 && az == 1 && (rnd & 1) == 0)
                    return d > 1 ? -1 : h;
                return h + 1 - d;
            }
            case HUGE: {
                // Layers of radius 5, 4 and 3 around the middle of the 2x2 trunk, roughly round.
                double fx = dx - 0.5, fz = dz - 0.5, d2 = fx * fx + fz * fz;
                if (d2 <= 3.5 * 3.5)
                    return h + 1;
                if (d2 <= 4.5 * 4.5)
                    return h;
                if (d2 <= 5.3 * 5.3)
                    return (rnd & 3) == 0 ? -1 : h - 1;
                return -1;
            }
            case SHRUB: {
                // A log with leaves of radius 2, 1 and 0 on top of each other.
                if (d > 2 || ax == 2 && az == 2)
                    return -1;
                if (ax == 1 && az == 1 && (rnd & 1) == 0)
                    return 1;
                return 3 - d;
            }
            default:
                return -1;
        }
    }

    private static boolean isTrunk(Tree t, int dx, int dz) {
        if (t.type == SHRUB)
            return false;
        if (t.type == HUGE)
            return (dx == 0 || dx == 1) && (dz == 0 || dz == 1);
        return dx == 0 && dz == 0;
    }

    private static BiomeGenBase biome(byte id) {
        int b = id & 255;
        return b < BiomeGenBase.biomeList.length ? BiomeGenBase.biomeList[b] : null;
    }

    /** The biome of the sample's column nearest to a block position. */
    private static BiomeGenBase biomeNear(LodSample s, int wx, int wz) {
        int lx = Math.max(0, Math.min(15, wx - (s.chunkX << 4)));
        int lz = Math.max(0, Math.min(15, wz - (s.chunkZ << 4)));
        return biome(s.biome[lz << 4 | lx]);
    }

    private static long seed(int px, int pz) {
        long h = px * 341873128712L + pz * 132897987541L;
        h ^= h >>> 29;
        h *= 0xbf58476d1ce4e5b9L;
        return h ^ (h >>> 32);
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
