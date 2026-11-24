package makamys.neodymium.lod;

import net.minecraft.src.*;
import org.lwjgl.BufferUtils;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL11.*;

public final class LodColors {
    private static final int TINT_NONE = 0, TINT_GRASS = 1, TINT_FOLIAGE = 2, TINT_WATER = 3, TINT_GRASS_SIDE = 4;
    private static final int UNKNOWN = 0xFF7F7F7F;
    public static final float HOLE_BRIGHTNESS = 0.55f;

    private static final class Table {
        int[] topBase, sideBase;
        byte[] topTint, sideTint;
        char[] topIcon, sideIcon;
        boolean[] water;
        float[] iconRect;             // 4 per icon: minU, minV, maxU, maxV
        float[] iconAvg;              // 4 per icon: effective average rgb, coverage
        float[] iconOpaque;           // 4 per icon: average rgb of opaque texels, average alpha
        int iconCount;
        int[] biomeGrass = new int[256], biomeFoliage = new int[256], biomeWater = new int[256];
        int waterIcon;
        float[] grassOverlay;  // r, g, b, coverage
        int snowSideColor = 0xFFD8D8D8, snowSideIcon;
        int dirtState;
        float waterAlpha;
        float[] waterPremul = {0.13f, 0.18f, 0.66f};
        float iceAlpha = 1f;
        float[] icePremul;

        int signature() {
            int h = Arrays.hashCode(topBase);
            h = h * 31 + Arrays.hashCode(sideBase);
            h = h * 31 + Arrays.hashCode(topTint);
            h = h * 31 + Arrays.hashCode(sideTint);
            h = h * 31 + Arrays.hashCode(biomeGrass);
            h = h * 31 + Arrays.hashCode(biomeFoliage);
            h = h * 31 + Arrays.hashCode(biomeWater);
            h = h * 31 + Arrays.hashCode(grassOverlay);
            h = h * 31 + snowSideColor;
            h = h * 31 + Float.floatToIntBits(waterAlpha);
            h = h * 31 + Arrays.hashCode(waterPremul);
            h = h * 31 + Arrays.hashCode(icePremul);
            return h == 0 ? 1 : h;
        }
    }

    private static volatile Table table;
    private static int builtForTexture = -1;
    private static Icon builtForIcon;
    private static volatile int signature;
    public static volatile int version;

    private LodColors() {}

    public static boolean isReady() {
        return table != null;
    }

    public static int signature() {
        return signature;
    }

    private static Icon referenceIcon() {
        try {
            return Block.stone != null ? Block.stone.getIcon(1, 0) : null;
        } catch (Throwable e) {
            return null;
        }
    }

    public static void ensureBuilt() {
        Minecraft mc = Minecraft.getMinecraft();
        TextureObject tex = mc.renderEngine.getTexture(TextureMap.locationBlocksTexture);
        if (tex == null)
            return;
        int texId = tex.getGlTextureId();
        // A pack change re-stitches the atlas into the same texture, but with new icon objects.
        Icon reference = referenceIcon();
        if (table != null && texId == builtForTexture && reference == builtForIcon)
            return;
        long t0 = System.nanoTime();
        table = build(texId);
        builtForTexture = texId;
        builtForIcon = reference;
        signature = table.signature();
        System.out.println(String.format("[Neodymium LOD] Built block colors for atlas %d in %.1f ms", texId, (System.nanoTime() - t0) / 1e6));
        version++;
    }

    public static int atlasTexture() {
        return builtForTexture;
    }

    private static Table build(int texId) {
        int prevTex = glGetInteger(GL_TEXTURE_BINDING_2D);
        glBindTexture(GL_TEXTURE_2D, texId);
        int w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
        int h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
        ByteBuffer atlas = BufferUtils.createByteBuffer(w * h * 4);
        glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, atlas);
        glBindTexture(GL_TEXTURE_2D, prevTex);

        Table t = new Table();
        int states = Block.blocksList.length << 4;
        t.topBase = new int[states];
        t.sideBase = new int[states];
        t.topTint = new byte[states];
        t.sideTint = new byte[states];
        t.topIcon = new char[states];
        t.sideIcon = new char[states];
        t.water = new boolean[states];

        List<float[]> icons = new ArrayList<>();
        icons.add(null); // index 0 = no icon
        Map<Icon, Integer> iconIds = new IdentityHashMap<>();

        for (int id = 1; id < Block.blocksList.length; id++) {
            Block b = Block.blocksList[id];
            if (b == null)
                continue;
            boolean cutout = b instanceof BlockLeaves;
            for (int meta = 0; meta < 16; meta++) {
                int st = id << 4 | meta;
                for (int face = 0; face < 2; face++) {
                    int c = UNKNOWN;
                    int iconId = 0;
                    try {
                        Icon icon = b.getIcon(face == 0 ? 1 : 2, meta);
                        if (icon != null) {
                            Integer known = iconIds.get(icon);
                            if (known == null) {
                                float[] data = analyzeIcon(atlas, w, h, icon, cutout);
                                known = data == null ? 0 : icons.size();
                                if (data != null)
                                    icons.add(data);
                                iconIds.put(icon, known);
                            }
                            iconId = known;
                            if (iconId > 0) {
                                float[] d = icons.get(iconId);
                                c = rgb(d[4], d[5], d[6]);
                            }
                        } else if (b.blockMaterial != null && b.blockMaterial.materialMapColor != null) {
                            c = 0xFF000000 | b.blockMaterial.materialMapColor.colorValue;
                        }
                    } catch (Throwable ignored) {
                    }
                    int tint = tintOf(b, meta, face == 1);
                    if (tint == TINT_NONE) {
                        int rc = 0xFFFFFF;
                        try {
                            rc = b.getRenderColor(meta);
                        } catch (Throwable ignored) {
                        }
                        c = multiply(c, rc);
                    }
                    if (face == 0) {
                        t.topBase[st] = c;
                        t.topTint[st] = (byte) tint;
                        t.topIcon[st] = (char) iconId;
                    } else {
                        t.sideBase[st] = c;
                        t.sideTint[st] = (byte) tint;
                        t.sideIcon[st] = (char) iconId;
                    }
                }
                t.water[st] = b.blockMaterial == Material.water;
            }
        }

        // Not any block's side icon, so not in the table yet
        try {
            Icon snowSide = Block.grass.iconSnowSide;
            float[] d = snowSide == null || iconIds.containsKey(snowSide) ? null : analyzeIcon(atlas, w, h, snowSide, false);
            if (d != null) {
                iconIds.put(snowSide, icons.size());
                icons.add(d);
            }
            Integer id = snowSide == null ? null : iconIds.get(snowSide);
            t.snowSideIcon = id == null ? 0 : id;
        } catch (Throwable ignored) {
        }
        t.iconCount = icons.size();
        t.iconRect = new float[t.iconCount * 4];
        t.iconAvg = new float[t.iconCount * 4];
        t.iconOpaque = new float[t.iconCount * 4];
        for (int i = 1; i < t.iconCount; i++) {
            float[] d = icons.get(i);
            System.arraycopy(d, 0, t.iconRect, i * 4, 4);
            t.iconAvg[i * 4] = d[4];
            t.iconAvg[i * 4 + 1] = d[5];
            t.iconAvg[i * 4 + 2] = d[6];
            t.iconAvg[i * 4 + 3] = d[7];
            t.iconOpaque[i * 4] = d[8];
            t.iconOpaque[i * 4 + 1] = d[9];
            t.iconOpaque[i * 4 + 2] = d[10];
            t.iconOpaque[i * 4 + 3] = d[11];
        }

        for (int i = 0; i < 256; i++) {
            BiomeGenBase biome = i < BiomeGenBase.biomeList.length ? BiomeGenBase.biomeList[i] : null;
            t.biomeGrass[i] = 0x7FB238;
            t.biomeFoliage[i] = ColorizerFoliage.getFoliageColorBasic();
            t.biomeWater[i] = 0xFFFFFF;
            if (biome == null)
                continue;
            try {
                t.biomeGrass[i] = biome.getBiomeGrassColor();
                t.biomeFoliage[i] = biome.getBiomeFoliageColor();
            } catch (Throwable ignored) {
            }
            t.biomeWater[i] = biome.waterColorMultiplier;
        }

        try {
            Icon overlay = Block.grass.iconGrassSideOverlay;
            if (overlay != null) {
                float[] d = analyzeIcon(atlas, w, h, overlay, false);
                if (d != null)
                    t.grassOverlay = new float[]{d[8], d[9], d[10], d[11]};
            }
            Icon snowSide = Block.grass.iconSnowSide;
            if (snowSide != null) {
                float[] d = analyzeIcon(atlas, w, h, snowSide, false);
                if (d != null)
                    t.snowSideColor = rgb(d[4], d[5], d[6]);
            }
        } catch (Throwable ignored) {
        }
        t.dirtState = Block.dirt != null ? Block.dirt.blockID << 4 : 0;

        int waterState = Block.waterStill != null ? Block.waterStill.blockID << 4 : 0;
        t.waterIcon = t.topIcon[waterState];
        if (t.waterIcon > 0) {
            float[] d = icons.get(t.waterIcon);
            t.waterAlpha = d[11];
            t.waterPremul = new float[]{d[12], d[13], d[14]};
        } else {
            t.waterAlpha = 0.7f;
        }
        int iceIcon = Block.ice != null ? t.topIcon[Block.ice.blockID << 4] : 0;
        if (iceIcon > 0) {
            float[] d = icons.get(iceIcon);
            t.iceAlpha = d[11];
            t.icePremul = new float[]{d[12], d[13], d[14]};
        }
        return t;
    }

    private static int tintOf(Block b, int meta, boolean side) {
        if (b instanceof BlockGrass)
            return side ? TINT_GRASS_SIDE : TINT_GRASS;
        if (b instanceof BlockTallGrass)
            return TINT_GRASS;
        if (b instanceof BlockLeaves) {
            int type = meta & 3;
            return (type == 1 || type == 2) ? TINT_NONE : TINT_FOLIAGE;
        }
        if (b instanceof BlockVine)
            return TINT_FOLIAGE;
        if (b.blockMaterial == Material.water)
            return TINT_WATER;
        return TINT_NONE;
    }

    /** @return {minU, minV, maxU, maxV, effR, effG, effB, coverage, opaqueR, opaqueG, opaqueB, avgAlpha}, null if empty */
    private static float[] analyzeIcon(ByteBuffer atlas, int w, int h, Icon icon, boolean cutout) {
        int x0 = Math.max(0, (int) Math.floor(icon.getMinU() * w + 0.001));
        int x1 = Math.min(w, (int) Math.ceil(icon.getMaxU() * w - 0.001));
        int y0 = Math.max(0, (int) Math.floor(icon.getMinV() * h + 0.001));
        int y1 = Math.min(h, (int) Math.ceil(icon.getMaxV() * h - 0.001));
        long r = 0, g = 0, b = 0, opaque = 0, total = 0, alpha = 0, pr = 0, pg = 0, pb = 0;
        List<int[]> frames = animationFrames(icon, x0, y0, x1, y1);
        for (int f = 0; f < Math.max(1, frames.size()); f++) {
            int[] frame = frames.isEmpty() ? null : frames.get(f);
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    int cr, cg, cb, a;
                    if (frame != null) {
                        int c = frame[(y - icon.getOriginY()) * icon.getIconWidth() + x - icon.getOriginX()];
                        a = c >>> 24;
                        cr = c >> 16 & 255;
                        cg = c >> 8 & 255;
                        cb = c & 255;
                    } else {
                        int p = (y * w + x) * 4;
                        a = atlas.get(p + 3) & 255;
                        cr = atlas.get(p) & 255;
                        cg = atlas.get(p + 1) & 255;
                        cb = atlas.get(p + 2) & 255;
                    }
                    total++;
                    alpha += a;
                    pr += cr * a;
                    pg += cg * a;
                    pb += cb * a;
                    if (a < 32)
                        continue;
                    r += cr;
                    g += cg;
                    b += cb;
                    opaque++;
                }
            }
        }
        if (total == 0 || opaque == 0)
            return null;
        float or = r / (255f * opaque), og = g / (255f * opaque), ob = b / (255f * opaque);
        float coverage = opaque / (float) total;
        float eff = cutout ? coverage + (1 - coverage) * HOLE_BRIGHTNESS : 1f;
        return new float[]{icon.getMinU(), icon.getMinV(), icon.getMaxU(), icon.getMaxV(),
                or * eff, og * eff, ob * eff, cutout ? coverage : 1f,
                or, og, ob, alpha / (255f * total),
                pr / (255f * 255f * total), pg / (255f * 255f * total), pb / (255f * 255f * total)};
    }

    /** The atlas holds whichever frame is showing: its colors (and the cache signature) would differ with every start. */
    private static List<int[]> animationFrames(Icon icon, int x0, int y0, int x1, int y1) {
        List<int[]> out = new ArrayList<>();
        if (!(icon instanceof TextureAtlasSprite))
            return out;
        TextureAtlasSprite s = (TextureAtlasSprite) icon;
        if (!s.hasAnimationMetadata() && !s.isProcedurallyAnimated() || s.framesTextureData == null)
            return out;
        int fw = s.getIconWidth(), fh = s.getIconHeight(), ox = s.getOriginX(), oy = s.getOriginY();
        if (x0 < ox || y0 < oy || x1 > ox + fw || y1 > oy + fh)
            return out;
        for (Object o : s.framesTextureData)
            if (o instanceof int[] && ((int[]) o).length >= fw * fh)
                out.add((int[]) o);
        return out;
    }

    private static int rgb(float r, float g, float b) {
        return 0xFF000000 | clamp(r) << 16 | clamp(g) << 8 | clamp(b);
    }

    private static int clamp(float v) {
        return Math.max(0, Math.min(255, Math.round(v * 255)));
    }

    private static int tinted(Table t, int base, byte tint, int biome) {
        switch (tint) {
            case TINT_GRASS: return multiply(base, t.biomeGrass[biome & 255]);
            case TINT_FOLIAGE: return multiply(base, t.biomeFoliage[biome & 255]);
            case TINT_WATER: return multiply(base, t.biomeWater[biome & 255]);
            case TINT_GRASS_SIDE: {
                if (t.grassOverlay == null)
                    return base;
                float[] o = t.grassOverlay;
                int g = t.biomeGrass[biome & 255];
                int overlay = rgb(o[0] * ((g >> 16) & 255) / 255f, o[1] * ((g >> 8) & 255) / 255f, o[2] * (g & 255) / 255f);
                return lerp(base, overlay, o[3]);
            }
            default: return base;
        }
    }

    private static boolean valid(Table t, int st) {
        return t != null && st > 0 && st < t.topBase.length;
    }

    public static int topColor(int id, int meta, int biome) {
        Table t = table;
        int st = id << 4 | (meta & 15);
        return valid(t, st) ? tinted(t, t.topBase[st], t.topTint[st], biome) : UNKNOWN;
    }

    public static int sideColor(int id, int meta, int biome) {
        Table t = table;
        int st = id << 4 | (meta & 15);
        return valid(t, st) ? tinted(t, t.sideBase[st], t.sideTint[st], biome) : UNKNOWN;
    }

    private static float brightness(int light) {
        float f = 1f - light / 15f;
        return (1f - f) / (f * 3f + 1f);
    }

    /** Unlit; the alpha byte is 0xF0 | the sky light level left at its depth. */
    public static int floorColor(int depth, int floorId, int floorMeta, int biome) {
        int c = floorId > 0 ? topColor(floorId, floorMeta, biome) : 0xFF303030;
        int opacity = Block.waterStill != null ? Block.lightOpacity[Block.waterStill.blockID] : 3;
        int light = Math.max(0, Math.min(15, 15 - opacity * depth));
        return (0xF0 | light) << 24 | (c & 0xFFFFFF);
    }

    public static int floorLight(int floorColor) {
        int a = floorColor >>> 24;
        return a >= 0xF0 ? a & 15 : 15;
    }

    /** Premultiplied water texture; the shader adds the floor times waterTransmission(). */
    public static int waterSurfaceColor(int biome) {
        Table t = table;
        if (t == null)
            return 0xFF3F51C0;
        int tint = t.biomeWater[biome & 255];
        return rgb(t.waterPremul[0] * ((tint >> 16) & 255) / 255f, t.waterPremul[1] * ((tint >> 8) & 255) / 255f,
                t.waterPremul[2] * (tint & 255) / 255f);
    }

    public static float waterTransmission() {
        Table t = table;
        return t == null ? 0.3f : 1f - t.waterAlpha;
    }

    public static String debugWater(int biome) {
        Table t = table;
        if (t == null)
            return "no table";
        return String.format("waterAlpha %.3f premul (%.3f %.3f %.3f) tint %06X", t.waterAlpha, t.waterPremul[0], t.waterPremul[1],
                t.waterPremul[2], t.biomeWater[biome & 255] & 0xFFFFFF);
    }

    /** Sky light left at the floor under ice and `depth` blocks of water. */
    private static int iceFloorLight(int depth) {
        int iceOpacity = Block.ice != null ? Block.lightOpacity[Block.ice.blockID] : 3;
        int waterOpacity = Block.waterStill != null ? Block.lightOpacity[Block.waterStill.blockID] : 3;
        return Math.max(0, 15 - iceOpacity - waterOpacity * depth);
    }

    /** Real ice is translucent: its texture over the water surface and the floor, lit as seen through the ice. */
    public static int iceColor(int depth, int floorId, int floorMeta, int biome) {
        Table t = table;
        int ice = Block.ice != null ? Block.ice.blockID : 0;
        if (t == null || t.icePremul == null)
            return topColor(ice, 0, biome);
        int floor = floorId > 0 ? topColor(floorId, floorMeta, biome) : 0xFF303030;
        float fb = brightness(iceFloorLight(depth)), wb = brightness(Math.max(0, 15 - Block.lightOpacity[ice]));
        float k = depth > 0 ? waterTransmission() : 1f;
        float[] under = new float[3];
        int water = waterSurfaceColor(biome);
        for (int c = 0; c < 3; c++) {
            int shift = 16 - c * 8;
            under[c] = k * ((floor >> shift) & 255) / 255f * fb + (depth > 0 ? ((water >> shift) & 255) / 255f * wb : 0f);
        }
        float a = 1f - t.iceAlpha;
        return rgb(t.icePremul[0] + a * under[0], t.icePremul[1] + a * under[1], t.icePremul[2] + a * under[2]);
    }

    /** The floor under ice, like floorColor: where real ice is drawn, it and the real water are blended over this. */
    public static int iceFloorColor(int depth, int floorId, int floorMeta, int biome) {
        int c = floorId > 0 ? topColor(floorId, floorMeta, biome) : 0xFF303030;
        return (0xF0 | iceFloorLight(depth)) << 24 | (c & 0xFFFFFF);
    }

    /** Whether there is water between the ice and this iceFloorColor. */
    public static boolean iceOverWater(int iceFloorColor) {
        return floorLight(iceFloorColor) < iceFloorLight(0);
    }

    /** The water surface under ice as iceColor has it, unlit: out = r, g, b. */
    public static void underIceWater(float[] out) {
        int water = waterSurfaceColor(0);
        float wb = brightness(iceFloorLight(0));
        for (int c = 0; c < 3; c++)
            out[c] = ((water >> (16 - c * 8)) & 255) / 255f * wb;
    }

    /** What is seen through ice of this iceColor (the water surface and the floor): the side of an ice cell. */
    public static int underIceColor(int iceColor) {
        Table t = table;
        if (t == null || t.icePremul == null || t.iceAlpha > 0.95f)
            return iceColor;
        float a = 1f - t.iceAlpha;
        return rgb((((iceColor >> 16) & 255) / 255f - t.icePremul[0]) / a, (((iceColor >> 8) & 255) / 255f - t.icePremul[1]) / a,
                ((iceColor & 255) / 255f - t.icePremul[2]) / a);
    }

    public static int snowySideColor() {
        Table t = table;
        return t != null ? t.snowSideColor : 0xFFD8D8D8;
    }

    private static boolean snowyGrass(int topState, int sideState) {
        int side = sideState >> 4;
        return Block.snow != null && topState >> 4 == Block.snow.blockID && side > 0 && side < Block.blocksList.length
                && Block.blocksList[side] instanceof BlockGrass;
    }

    /** Side color of the top block's wall: grass under snow shows its snowy side. */
    public static int wallColor(int topState, int sideState, int biome) {
        return snowyGrass(topState, sideState) ? snowySideColor() : sideColor(sideState >> 4, sideState & 15, biome);
    }

    public static int fillState(int sideState) {
        Table t = table;
        int id = sideState >> 4;
        if (t == null || id <= 0 || id >= Block.blocksList.length)
            return sideState;
        Block b = Block.blocksList[id];
        return (b instanceof BlockGrass || b instanceof BlockMycelium) && t.dirtState != 0 ? t.dirtState : sideState;
    }

    public static int deepState(int fillState) {
        int id = fillState >> 4;
        if (Block.dirt != null && id == Block.dirt.blockID && Block.stone != null)
            return Block.stone.blockID << 4;
        if (Block.sand != null && id == Block.sand.blockID && Block.sandStone != null)
            return Block.sandStone.blockID << 4;
        return fillState;
    }

    public static int logState(int topState, int sideState) {
        if (Block.wood == null)
            return 0;
        int leaves = Block.leaves != null ? Block.leaves.blockID : -1;
        int meta = (topState >> 4) == leaves ? topState & 3 : (sideState >> 4) == leaves ? sideState & 3 : 0;
        return Block.wood.blockID << 4 | meta;
    }

    static int desaturate(int argb, float amount) {
        if (argb == UNKNOWN)
            return argb;
        int r = (argb >> 16) & 255, g = (argb >> 8) & 255, b = argb & 255;
        float luma = 0.3f * r + 0.59f * g + 0.11f * b;
        return rgb((r + (luma - r) * amount) / 255f, (g + (luma - g) * amount) / 255f, (b + (luma - b) * amount) / 255f);
    }

    /** Jungle trunks are mostly covered in vines: blend the bark with the crown color. */
    public static int trunkColor(int logState, int barkColor, int crownColor) {
        if (Block.wood != null && logState >> 4 == Block.wood.blockID && (logState & 3) == 3 && crownColor != 0)
            return lerp(barkColor, crownColor, 0.55f);
        return barkColor;
    }

    public static boolean isIceState(int state) {
        return Block.ice != null && state >> 4 == Block.ice.blockID;
    }

    public static boolean isWaterState(int state) {
        Table t = table;
        return t != null && state > 0 && state < t.water.length && t.water[state];
    }

    public static int topIcon(int state) {
        Table t = table;
        return t != null && state > 0 && state < t.topIcon.length ? t.topIcon[state] : 0;
    }

    public static int sideIcon(int state) {
        Table t = table;
        return t != null && state > 0 && state < t.sideIcon.length ? t.sideIcon[state] : 0;
    }

    /** Side icon of the top block's wall: grass under snow shows its snowy side. */
    public static int wallIcon(int topState, int sideState) {
        Table t = table;
        if (t != null && t.snowSideIcon != 0 && snowyGrass(topState, sideState))
            return t.snowSideIcon;
        return sideIcon(sideState);
    }

    public static float[][] iconData() {
        Table t = table;
        return t == null ? null : new float[][]{t.iconRect, t.iconAvg, t.iconOpaque};
    }

    static int multiply(int argb, int rgb) {
        int r = ((argb >> 16) & 255) * ((rgb >> 16) & 255) / 255;
        int g = ((argb >> 8) & 255) * ((rgb >> 8) & 255) / 255;
        int b = (argb & 255) * (rgb & 255) / 255;
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    static int scale(int argb, float f) {
        int r = Math.min(255, Math.round(((argb >> 16) & 255) * f));
        int g = Math.min(255, Math.round(((argb >> 8) & 255) * f));
        int b = Math.min(255, Math.round((argb & 255) * f));
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    static int lerp(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
        int g = Math.round(((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        int bl = Math.round((a & 255) * (1 - t) + (b & 255) * t);
        return 0xFF000000 | r << 16 | g << 8 | bl;
    }
}
