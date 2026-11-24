package makamys.neodymium.util;

import com.sun.management.OperatingSystemMXBean;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import makamys.neodymium.Neodymium;
import makamys.neodymium.config.Config;
import makamys.neodymium.lod.LodColors;
import makamys.neodymium.lod.LodGenerator;
import makamys.neodymium.lod.LodManager;
import makamys.neodymium.lod.LodProf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.src.Block;
import net.minecraft.src.EnumGameType;
import net.minecraft.src.EnumSkyBlock;
import net.minecraft.src.Material;
import net.minecraft.src.Minecraft;
import net.minecraft.src.ResourcePackRepositoryEntry;
import net.minecraft.src.WorldChunkManager;
import net.minecraft.src.WorldSettings;
import net.minecraft.src.WorldType;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GLContext;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Dev-only automated client test, enabled with -Dneodymium.autotest=true. */
public class AutoTest {
    public static final boolean ENABLED = Boolean.getBoolean("neodymium.autotest");

    private static final int HOP_DISTANCE = Integer.getInteger("neodymium.autotest.hopDistance", 3000);
    private static final int RENDER_DISTANCE = Integer.getInteger("neodymium.autotest.renderDistance", -1);
    private static final int[] DWELL = {
            Integer.getInteger("neodymium.autotest.dwell0", 800),
            Integer.getInteger("neodymium.autotest.dwell1", 600),
            Integer.getInteger("neodymium.autotest.dwell2", 300)};
    private static final int LOCATIONS = Math.min(3, Integer.getInteger("neodymium.autotest.locations", 3));
    private static final boolean KEEP_WORLD = Boolean.getBoolean("neodymium.autotest.keepWorld");
    private static final String LOD = System.getProperty("neodymium.autotest.lod");
    private static final int VIEW_Y = Integer.getInteger("neodymium.autotest.viewY", 120);
    private static final String TIME = System.getProperty("neodymium.autotest.time");
    private static final float PITCH = Float.parseFloat(System.getProperty("neodymium.autotest.pitch", "12"));
    /** View and flight direction; -90 = east. */
    private static final float YAW = Float.parseFloat(System.getProperty("neodymium.autotest.yaw", "-90"));
    private static final int SAMPLE_TICKS = 100;
    private static final int SHOT_EVERY = Integer.getInteger("neodymium.autotest.shotEvery", 0);
    private static final float MOVE_SPEED = Float.parseFloat(System.getProperty("neodymium.autotest.moveSpeed", "0"));
    private static final String WORLD = "ndautotest", SECOND_WORLD = "ndautotestb";
    private static final long SEED = Long.getLong("neodymium.autotest.seed", 12345L);
    /** Afterwards, switches to a second world with this seed without restarting the game. */
    private static final Long SECOND_SEED = Long.getLong("neodymium.autotest.secondSeed");
    private static boolean inSecondWorld;
    private static final boolean WIGGLE = Boolean.getBoolean("neodymium.autotest.wiggle");
    private static final String TREE_STATS = System.getProperty("neodymium.autotest.treeStats");
    private static final String SWITCH_PACK = System.getProperty("neodymium.autotest.switchPack");
    private static final int SWITCH_PACK_TICK = Integer.getInteger("neodymium.autotest.switchPackTick", 300);
    /** Writes the changed settings to the config file. */
    private static final boolean GUI_TEST = Boolean.getBoolean("neodymium.autotest.gui");
    /** Test only: {@code -Dneodymium.autotest.vanillaViewDistance=true} disables the view distance fix, for comparison. */
    /** Test only: {@code -Dneodymium.autotest.renderDistanceSwitch=TICK:DISTANCE,...} at the first location. */
    private static final String RD_SWITCH = System.getProperty("neodymium.autotest.renderDistanceSwitch", "");
    public static final boolean VANILLA_VIEW_DISTANCE = ENABLED && Boolean.getBoolean("neodymium.autotest.vanillaViewDistance");
    private static final int GUI_TICK = Integer.getInteger("neodymium.autotest.guiTick", 200);
    private static boolean guiTestRunning;

    private static final int GPU_MEMORY_INFO_TOTAL_AVAILABLE_MEMORY_NVX = 0x9048;
    private static final int GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX = 0x9049;

    private enum State { MENU, WAIT_PLAYER, AT_LOCATION, DONE }

    private static State state = State.MENU;
    private static int ticks = 0;
    private static int stateTicks = 0;
    private static int location = 0;
    private static int spawnX, spawnZ;
    private static boolean finished = false;
    private static PrintWriter out;
    private static long startNanos;

    private static long lastFrameNanos, maxFrameNanos;
    private static int frames, slowFrames;

    public static void onFrame() {
        long now = System.nanoTime();
        if (lastFrameNanos != 0) {
            long dt = now - lastFrameNanos;
            maxFrameNanos = Math.max(maxFrameNanos, dt);
            frames++;
            if (dt > 50_000_000L)
                slowFrames++;
        }
        lastFrameNanos = now;
    }

    public static void onTick(Minecraft mc) {
        if (finished)
            return;
        ticks++;
        stateTicks++;
        try {
            tick(mc);
        } catch (Throwable t) {
            log("EXCEPTION " + t);
            t.printStackTrace();
            finish(mc, "exception");
        }
    }

    private static void tick(Minecraft mc) {
        switch (state) {
            case MENU:
                if (mc.theWorld == null && ticks > 40) {
                    open(mc);
                    if (LOD != null)
                        Config.lodEnabled = Boolean.parseBoolean(LOD);
                    if (Boolean.getBoolean("neodymium.autotest.hideGui"))
                        mc.gameSettings.hideGUI = true;
                    if (Boolean.getBoolean("neodymium.autotest.ndOff"))
                        Config.enabled = false;
                    if (System.getProperty("neodymium.autotest.cullFaces") != null)
                        Config.cullFaces = Boolean.getBoolean("neodymium.autotest.cullFaces");
                    if (System.getProperty("neodymium.autotest.indirectDraw") != null)
                        Config.indirectDraw = Boolean.getBoolean("neodymium.autotest.indirectDraw");
                    if (System.getProperty("neodymium.autotest.bufferStorage") != null)
                        Config.bufferStorage = Boolean.getBoolean("neodymium.autotest.bufferStorage");
                    if (Integer.getInteger("neodymium.autotest.lodDistance") != null)
                        Config.lodDistance = Integer.getInteger("neodymium.autotest.lodDistance");
                    if (Integer.getInteger("neodymium.autotest.lodQuality") != null)
                        Config.lodQuality = Integer.getInteger("neodymium.autotest.lodQuality");
                    mc.gameSettings.pauseOnLostFocus = false;
                    mc.gameSettings.clouds = Boolean.getBoolean("neodymium.autotest.clouds");
                    mc.gameSettings.limitFramerate = 0;
                    mc.gameSettings.enableVsync = false;
                    Display.setVSyncEnabled(false);
                    if (RENDER_DISTANCE >= 0)
                        mc.gameSettings.renderDistance = RENDER_DISTANCE;
                    if (!KEEP_WORLD)
                        deleteWorld(mc, WORLD);
                    if (SECOND_SEED != null)
                        deleteWorld(mc, SECOND_WORLD);
                    log("launching world, renderDistance=" + mc.gameSettings.renderDistance + ", lod=" + Config.lodEnabled
                            + " (distance " + Config.lodDistance + " chunks, quality " + Config.lodQuality + ")");
                    var settings = new WorldSettings(SEED, EnumGameType.CREATIVE, true, false, WorldType.DEFAULT).enableCommands();
                    mc.launchIntegratedServer(WORLD, WORLD, settings);
                    go(State.WAIT_PLAYER);
                }
                break;
            case WAIT_PLAYER:
                if (mc.thePlayer != null && mc.theWorld != null) {
                    // BTW randomizes the join position.
                    spawnX = Integer.getInteger("neodymium.autotest.originX", (int) Math.floor(mc.thePlayer.posX));
                    spawnZ = Integer.getInteger("neodymium.autotest.originZ", (int) Math.floor(mc.thePlayer.posZ));
                    sample(mc, "joined");
                    if (Boolean.getBoolean("neodymium.autotest.biomeMap"))
                        biomeMap(mc, spawnX, spawnZ);
                    teleport(mc, spawnX, spawnZ);
                    if (TIME != null) {
                        mc.thePlayer.sendChatMessage("/time set " + TIME);
                        mc.thePlayer.sendChatMessage("/gamerule doDaylightCycle false");
                    }
                    if (Boolean.getBoolean("neodymium.autotest.clearWeather"))
                        mc.thePlayer.sendChatMessage("/weather clear 1000000");
                    go(State.AT_LOCATION);
                } else if (stateTicks > 20 * 180) {
                    finish(mc, "timeout waiting for player");
                }
                break;
            case AT_LOCATION:
                if (stateTicks == 60 && TREE_STATS != null) {
                    for (String p : TREE_STATS.split(";")) {
                        String[] xz = p.split(",");
                        LodGenerator.treeStatsRequests.add(new int[]{
                                Integer.parseInt(xz[0].trim()) >> 4, Integer.parseInt(xz[1].trim()) >> 4, 16});
                    }
                }
                if (SWITCH_PACK != null && location == 0 && stateTicks == SWITCH_PACK_TICK)
                    switchPack(mc, SWITCH_PACK);
                for (String sw : RD_SWITCH.split(","))
                    if (location == 0 && sw.contains(":") && stateTicks == Integer.parseInt(sw.split(":")[0].trim())) {
                        mc.gameSettings.renderDistance = Integer.parseInt(sw.split(":")[1].trim());
                        mc.renderGlobal.loadRenderers();
                        log("render distance -> " + mc.gameSettings.renderDistance);
                    }
                if (GUI_TEST && location == 0 && stateTicks >= GUI_TICK)
                    guiTest(mc, stateTicks - GUI_TICK);
                if (!guiTestRunning)
                    dismissScreens(mc);
                keepFlying(mc);
                if (SHOT_EVERY > 0 && stateTicks % SHOT_EVERY == 0)
                    screenshot(mc, "ndautotest-" + location + "-" + stateTicks / SHOT_EVERY + ".png");
                if (MOVE_SPEED > 0 && stateTicks > 40 && mc.thePlayer != null) {
                    double y = mc.thePlayer.posY;
                    if (WIGGLE)
                        y = 150 + 70 * Math.sin(stateTicks / 20.0 * 2 * Math.PI / 12.0);
                    double step = MOVE_SPEED / 20.0, heading = Math.toRadians(YAW);
                    mc.thePlayer.setPosition(mc.thePlayer.posX - Math.sin(heading) * step, y, mc.thePlayer.posZ + Math.cos(heading) * step);
                }
                if (stateTicks >= DWELL[location]) {
                    sample(mc, "loc" + location + "-end");
                    screenshot(mc, "ndautotest-" + (inSecondWorld ? "b" : "") + location + ".png");
                    location++;
                    if (location >= LOCATIONS) {
                        go(State.DONE);
                    } else {
                        if (location == 1)
                            teleport(mc, spawnX + HOP_DISTANCE, spawnZ);
                        else
                            teleport(mc, spawnX, spawnZ);
                        go(State.AT_LOCATION);
                    }
                }
                break;
            case DONE:
                if (SECOND_SEED != null && !inSecondWorld) {
                    inSecondWorld = true;
                    location = 0;
                    log("leaving the world");
                    mc.theWorld.sendQuittingDisconnectingPacket();
                    mc.loadWorld(null);
                    log("launching the second world, seed " + SECOND_SEED);
                    mc.launchIntegratedServer(SECOND_WORLD, SECOND_WORLD,
                            new WorldSettings(SECOND_SEED, EnumGameType.CREATIVE, true, false, WorldType.DEFAULT).enableCommands());
                    go(State.WAIT_PLAYER);
                    return;
                }
                finish(mc, "complete");
                return;
        }

        if (state == State.AT_LOCATION && ticks % SAMPLE_TICKS == 0)
            sample(mc, "loc" + location);
    }

    private static void biomeMap(Minecraft mc, int ox, int oz) {
        var server = MinecraftServer.getServer();
        var wcm = new WorldChunkManager(server.worldServerForDimension(0));
        int n = 512, step = 32;
        BufferedImage img = new BufferedImage(n, n, BufferedImage.TYPE_INT_RGB);
        Map<String, long[]> nearest = new TreeMap<>();
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < n; i++) {
                int x = ox + (i - n / 2) * step, z = oz + (j - n / 2) * step;
                var b = wcm.getBiomeGenAt(x, z);
                int id = b == null ? 0 : b.biomeID;
                int rgb = b == null ? 0 : (b.color & 0xFFFFFF);
                if (rgb == 0)
                    rgb = (id * 0x9E3779B1) & 0xFFFFFF;
                img.setRGB(i, j, rgb);
                String name = b == null ? "null" : b.biomeName + "#" + id;
                long d = (long) (x - ox) * (x - ox) + (long) (z - oz) * (z - oz);
                long[] e = nearest.get(name);
                if (e == null)
                    nearest.put(name, new long[]{d, x, z, 1});
                else {
                    e[3]++;
                    if (d < e[0]) { e[0] = d; e[1] = x; e[2] = z; }
                }
            }
        }
        try {
            ImageIO.write(img, "png", new File(mc.mcDataDir, "biomemap.png"));
        } catch (IOException e) {
            log("biome map failed: " + e);
        }
        for (var e : nearest.entrySet())
            log(String.format("BIOME %-28s nearest (%d, %d) dist %.0f, area %d", e.getKey(), e.getValue()[1], e.getValue()[2],
                    Math.sqrt(e.getValue()[0]), e.getValue()[3]));
    }

    private static void waterDebug(Minecraft mc) {
        var w = mc.theWorld;
        int x = (int) Math.floor(mc.thePlayer.posX), z = (int) Math.floor(mc.thePlayer.posZ);
        int y = w.getHeightValue(x, z) - 1;
        int top = y;
        while (y > 0 && w.getBlockMaterial(x, y, z) == Material.water)
            y--;
        int depth = top - y;
        int floorId = w.getBlockId(x, y, z), floorMeta = w.getBlockMetadata(x, y, z);
        int sky = w.getSavedLightValue(EnumSkyBlock.Sky, x, y + 1, z);
        int skyTop = w.getSavedLightValue(EnumSkyBlock.Sky, x, top + 1, z);
        int[] lm = mc.entityRenderer.lightmapColors;
        int biome = w.getBiomeGenForCoords(x, z).biomeID;
        int floor = LodColors.floorColor(depth, floorId, floorMeta, biome);
        int water = LodColors.waterSurfaceColor(biome);
        log(String.format("WATER at (%d,%d): top y %d, depth %d, floor %d:%d, opacity %d, sky light at floor %d, above water %d, "
                        + "lightmap[floor] %06X lightmap[240] %06X gamma %.2f | lod floor %06X water %06X | %s",
                x, z, top, depth, floorId, floorMeta, Block.lightOpacity[floorId == 0 ? 9 : 9], sky, skyTop,
                lm[sky * 16] & 0xFFFFFF, lm[240] & 0xFFFFFF, mc.gameSettings.gammaSetting, floor & 0xFFFFFF, water & 0xFFFFFF,
                LodColors.debugWater(biome)));
        for (int k = 0; k <= 15; k += 3)
            log(String.format("WATER sky %2d -> lightmap %06X", k, lm[k * 16] & 0xFFFFFF));
    }

    private static void switchPack(Minecraft mc, String which) {
        var repo = mc.getResourcePackRepository();
        repo.updateRepositoryEntriesAll();
        if (which.equalsIgnoreCase("default")) {
            repo.setRepositoryEntries();
        } else {
            for (Object o : repo.getRepositoryEntriesAll()) {
                var e = (ResourcePackRepositoryEntry) o;
                if (e.getResourcePackName().toLowerCase().contains(which.toLowerCase())) {
                    repo.setRepositoryEntries(e);
                    break;
                }
            }
        }
        mc.gameSettings.skin = repo.getResourcePackName();
        log("switching resource pack to '" + mc.gameSettings.skin + "'");
        mc.refreshResources();
    }

    private static void go(State s) {
        state = s;
        stateTicks = 0;
    }

    private static void teleport(Minecraft mc, int x, int z) {
        log("teleport -> " + x + ", " + VIEW_Y + ", " + z);
        mc.thePlayer.sendChatMessage("/tp " + x + " " + VIEW_Y + " " + z);
    }

    private static void keepFlying(Minecraft mc) {
        if (mc.thePlayer != null) {
            mc.thePlayer.capabilities.allowFlying = true;
            mc.thePlayer.capabilities.isFlying = true;
            if (WIGGLE && state == State.AT_LOCATION && stateTicks > 40) {
                double s = stateTicks / 20.0;
                mc.thePlayer.prevRotationYaw = mc.thePlayer.rotationYaw;
                mc.thePlayer.prevRotationPitch = mc.thePlayer.rotationPitch;
                mc.thePlayer.rotationYaw = mc.thePlayer.rotationYawHead = (float) (-90 + 150 * s);
                mc.thePlayer.rotationPitch = (float) (10 + 60 * Math.sin(s * 2 * Math.PI / 3.0));
                return;
            }
            mc.thePlayer.rotationYaw = mc.thePlayer.prevRotationYaw = mc.thePlayer.rotationYawHead = YAW;
            mc.thePlayer.rotationPitch = mc.thePlayer.prevRotationPitch = PITCH;
        }
    }

    private static void guiTest(Minecraft mc, int t) {
        switch (t) {
            case 0 -> {
                guiTestRunning = true;
                mc.displayGuiScreen(new net.minecraft.src.GuiVideoSettings(null, mc.gameSettings));
            }
            case 10 -> {
                screenshot(mc, "ndgui-video.png");
                logButtons(mc);
                press(mc, "Neodymium...");
            }
            case 20 -> {
                screenshot(mc, "ndgui-main.png");
                logButtons(mc);
                press(mc, "LOD Loading");
                press(mc, "LOD Threads");
                slide(mc, "LOD GPU Memory", 0.36f);
            }
            case 25 -> {
                screenshot(mc, "ndgui-main-changed.png");
                logButtons(mc);
                press(mc, "Renderer Settings...");
            }
            case 35 -> {
                screenshot(mc, "ndgui-renderer.png");
                logButtons(mc);
                press(mc, "Sorting");
                press(mc, "Done");
            }
            case 45 -> {
                log("after renderer page: lodLoadingSpeed=" + Config.lodLoadingSpeed + " lodThreads=" + Config.lodThreads
                        + " workers=" + LodGenerator.workerCount() + " lodGpuMemoryMb=" + Config.lodGpuMemoryMb
                        + " sortFrequency=" + Config.sortFrequency + " lod limit " + LodManager.gpuLimitMb() + " MB");
                logButtons(mc);
                press(mc, "Done");
            }
            case 60 -> {
                log("after leaving: screen=" + (mc.currentScreen == null ? null : mc.currentScreen.getClass().getSimpleName())
                        + " lod limit " + LodManager.gpuLimitMb() + " MB, used " + LodManager.gpuUsedMb() + " MB");
                logConfigFile();
                mc.displayGuiScreen(null);
            }
            case 200 -> {
                log("lod limit " + LodManager.gpuLimitMb() + " MB, used " + LodManager.gpuUsedMb() + " MB");
                mc.displayGuiScreen(new makamys.neodymium.gui.GuiNeodymiumSettings(null));
            }
            case 205 -> press(mc, "Neodymium Renderer");
            case 210 -> press(mc, "Done");
            case 400 -> {
                screenshot(mc, "ndgui-vanilla.png");
                log("renderer off: neodymium active=" + Neodymium.isActive() + " lod=" + (LodManager.get() != null));
                mc.displayGuiScreen(new makamys.neodymium.gui.GuiNeodymiumSettings(null));
            }
            case 405 -> press(mc, "Neodymium Renderer");
            case 410 -> press(mc, "Done");
            case 700 -> {
                screenshot(mc, "ndgui-back.png");
                log("renderer on: neodymium active=" + Neodymium.isActive() + " lod=" + (LodManager.get() != null)
                        + " limit " + LodManager.gpuLimitMb() + " MB");
                mc.displayGuiScreen(new makamys.neodymium.gui.GuiNeodymiumSettings(null));
            }
            case 705 -> press(mc, "Clear LOD Cache");
            case 708 -> {
                logButtons(mc);
                press(mc, "Click again");
            }
            case 712 -> {
                screenshot(mc, "ndgui-cleared.png");
                logButtons(mc);
                press(mc, "Done");
            }
            case 1000 -> {
                screenshot(mc, "ndgui-after-clear.png");
                log("after clearing: lod=" + (LodManager.get() != null) + " used " + LodManager.gpuUsedMb() + " MB");
                guiTestRunning = false;
            }
            default -> {
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<net.minecraft.src.GuiButton> buttons(Minecraft mc) throws ReflectiveOperationException {
        var f = net.minecraft.src.GuiScreen.class.getDeclaredField("buttonList");
        f.setAccessible(true);
        return (java.util.List<net.minecraft.src.GuiButton>) f.get(mc.currentScreen);
    }

    private static void logButtons(Minecraft mc) {
        try {
            StringBuilder sb = new StringBuilder("buttons of " + mc.currentScreen.getClass().getSimpleName() + ":");
            for (var b : buttons(mc))
                sb.append("\n    ").append(b.id).append(" '").append(b.displayString).append("' at ").append(b.xPosition).append(',')
                        .append(b.yPosition).append(" w ").append(((makamys.neodymium.mixin.GuiButtonAccessor) b).nd$getWidth())
                        .append(b.enabled ? "" : " (disabled)");
            log(sb.toString());
        } catch (Throwable e) {
            log("logButtons failed: " + e);
        }
    }

    private static void press(Minecraft mc, String label) {
        try {
            for (var b : buttons(mc)) {
                if (b.displayString.startsWith(label)) {
                    var m = net.minecraft.src.GuiScreen.class.getDeclaredMethod("actionPerformed", net.minecraft.src.GuiButton.class);
                    m.setAccessible(true);
                    log("pressing '" + b.displayString + "'");
                    m.invoke(mc.currentScreen, b);
                    return;
                }
            }
            log("no button '" + label + "'");
        } catch (Throwable e) {
            log("press failed: " + e);
        }
    }

    private static void slide(Minecraft mc, String label, float pos) {
        try {
            for (var b : buttons(mc)) {
                if (b.displayString.startsWith(label)) {
                    int w = ((makamys.neodymium.mixin.GuiButtonAccessor) b).nd$getWidth();
                    int x = b.xPosition + 4 + Math.round(pos * (w - 8));
                    b.mousePressed(mc, x, b.yPosition + 5);
                    b.mouseReleased(x, b.yPosition + 5);
                    log("slid '" + label + "' to '" + b.displayString + "'");
                    return;
                }
            }
            log("no slider '" + label + "'");
        } catch (Throwable e) {
            log("slide failed: " + e);
        }
    }

    private static void logConfigFile() {
        try {
            File f = new File(Minecraft.getMinecraft().mcDataDir, "config/neodymium.conf");
            StringBuilder sb = new StringBuilder("config file " + f + ":");
            for (String line : Files.readAllLines(f.toPath()))
                if (line.matches("(lodLoadingSpeed|lodThreads|lodGpuMemoryMb|sortFrequency|enabled|lodDistance)=.*"))
                    sb.append(' ').append(line);
            log(sb.toString());
        } catch (Throwable e) {
            log("reading config failed: " + e);
        }
    }

    private static void dismissScreens(Minecraft mc) {
        if (mc.currentScreen != null && mc.theWorld != null) {
            log("dismissing screen " + mc.currentScreen.getClass().getName());
            mc.displayGuiScreen(null);
        }
    }

    private static void screenshot(Minecraft mc, String name) {
        try {
            int w = mc.displayWidth, h = mc.displayHeight;
            IntBuffer buf = BufferUtils.createIntBuffer(w * h);
            GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
            GL11.glReadBuffer(GL11.GL_BACK);
            GL11.glReadPixels(0, 0, w, h, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, buf);
            int[] px = new int[w * h];
            buf.get(px);
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < h; y++)
                img.setRGB(0, h - 1 - y, w, 1, px, y * w, w);
            File f = new File(mc.mcDataDir, name);
            ImageIO.write(img, "png", f);
            log("screenshot " + f.getAbsolutePath());
        } catch (Throwable t) {
            log("screenshot failed: " + t);
        }
    }

    private static void sample(Minecraft mc, String label) {
        log(LodProf.takeWindow());
        if (Boolean.getBoolean("neodymium.autotest.waterDebug") && mc.theWorld != null && mc.thePlayer != null)
            waterDebug(mc);
        if (MOVE_SPEED <= 0)
            System.gc();
        var rt = Runtime.getRuntime();
        long heap = rt.totalMemory() - rt.freeMemory();
        long direct = 0;
        for (var pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
            if (pool.getName().equals("direct"))
                direct = pool.getMemoryUsed();
        }
        long commit = -1;
        var os = ManagementFactory.getOperatingSystemMXBean();
        if (os instanceof OperatingSystemMXBean) {
            commit = ((OperatingSystemMXBean) os).getCommittedVirtualMemorySize();
        }
        long vramUsed = -1;
        if (GLContext.getCapabilities().GL_NVX_gpu_memory_info) {
            int total = GL11.glGetInteger(GPU_MEMORY_INFO_TOTAL_AVAILABLE_MEMORY_NVX);
            int avail = GL11.glGetInteger(GPU_MEMORY_INFO_CURRENT_AVAILABLE_VIDMEM_NVX);
            vramUsed = (long) (total - avail) * 1024;
        }

        var sb = new StringBuilder();
        sb.append(String.format("SAMPLE %-9s t=%4.0fs fps=%d heap=%dMB direct=%dMB commit=%dMB vram=%dMB",
                label, (System.nanoTime() - startNanos) / 1e9, Minecraft.debugFPS,
                heap >> 20, direct >> 20, commit >> 20, vramUsed >> 20));
        if (mc.thePlayer != null)
            sb.append(String.format(" pos=(%.0f,%.0f,%.0f)", mc.thePlayer.posX, mc.thePlayer.posY, mc.thePlayer.posZ));
        sb.append(String.format(" frames=%d maxFrame=%.0fms slow=%d", frames, maxFrameNanos / 1e6, slowFrames));
        frames = slowFrames = 0;
        maxFrameNanos = 0;
        if (Neodymium.renderer != null) {
            for (String line : Neodymium.renderer.getDebugText(false)) {
                line = line.replaceAll("§.", "");
                if (line.startsWith("Meshes") || line.startsWith("Rendered"))
                    sb.append(" | ").append(line);
            }
        } else {
            sb.append(" renderer=null");
        }
        for (String line : LodManager.debugText())
            sb.append("\n        ").append(line);
        if (mc.thePlayer != null && mc.theWorld != null) {
            int pcx = (int) Math.floor(mc.thePlayer.posX / 16), pcz = (int) Math.floor(mc.thePlayer.posZ / 16);
            sb.append("\n        client chunks per ring:");
            for (int d : new int[]{8, 10, 11, 13, 16, 17}) {
                int have = 0, n = 0;
                for (int dx = -d; dx <= d; dx++)
                    for (int dz = -d; dz <= d; dz++)
                        if (Math.max(Math.abs(dx), Math.abs(dz)) == d) {
                            n++;
                            if (!mc.theWorld.getChunkFromChunkCoords(pcx + dx, pcz + dz).isEmpty())
                                have++;
                        }
                sb.append(' ').append(d).append(':').append(have).append('/').append(n);
            }
        }
        log(sb.toString());
    }

    private static int serverTicks;

    /** Server thread: tracker radius, ticking area and spawn cap counts. */
    public static void onServerTick(net.minecraft.server.MinecraftServer server) {
        if (++serverTicks == 5 && Boolean.getBoolean("neodymium.autotest.floating") && server.worldServers != null)
            buildFloating(server.worldServers[0]);
        if (serverTicks == 5 && Boolean.getBoolean("neodymium.autotest.skyIslands") && server.worldServers != null)
            buildSkyIslands(server.worldServers[0]);
        if (serverTicks % 100 != 0 || server.worldServers == null || server.worldServers[0] == null)
            return;
        var world = server.worldServers[0];
        int loaded = 0, extension = 0, capAll = 0;
        for (Object o : world.loadedEntityList) {
            var e = (net.minecraft.src.Entity) o;
            loaded++;
            if (IntegratedViewDistance.isExtension(world, (int) Math.floor(e.posX / 16), (int) Math.floor(e.posZ / 16)))
                extension++;
            if (e.doesEntityApplyToSpawnCap() && e instanceof net.minecraft.src.EntityAnimal)
                capAll++;
        }
        log(String.format("SERVER radius=%d active chunks=%d loaded chunks=%d entities=%d (extension %d) animal cap count=%d (all loaded: %d) tick=%.1fms",
                ((ViewDistanceTracker) world.getChunkTracker()).nd$getViewDistance(), world.getActiveChunksCoordsList().size(),
                world.theChunkProviderServer.getLoadedChunkCount(), loaded, extension,
                world.countEntitiesThatApplyToSpawnCap(net.minecraft.src.EntityAnimal.class), capAll,
                java.util.Arrays.stream(server.tickTimeArray).average().orElse(0) / 1e6));
    }

    /** East of the origin (the view direction): pillars under each corner of a platform, mid-chunk, and a thick island. */
    private static void buildFloating(net.minecraft.src.WorldServer w) {
        int ox = Integer.getInteger("neodymium.autotest.originX", 0), oz = Integer.getInteger("neodymium.autotest.originZ", 0);
        int dist = Integer.getInteger("neodymium.autotest.floatingDist", 50), rowStep = Integer.getInteger("neodymium.autotest.floatingRowStep", 16);
        for (int v = 0; v < 8; v++) {
            int sx = v % 4 < 2 ? -1 : 1, sz = v % 2 == 0 ? -1 : 1;
            int px = ((ox + dist + (v / 4) * rowStep) & ~15) + 8, pz = (oz & ~15) + 8 + (v % 4 - 2) * 16;
            w.getBlockId(px, 64, pz);
            int g = w.getHeightValue(px, pz);
            for (int y = g; y < g + 30; y++)
                w.setBlock(px, y, pz, Block.dirt.blockID);
            // A 2 high block beside the pillar's foot, under the platform
            w.setBlock(px + sx, w.getHeightValue(px + sx, pz), pz, Block.dirt.blockID);
            w.setBlock(px + sx, w.getHeightValue(px + sx, pz), pz, Block.grass.blockID);
            for (int dx = 0; dx <= 5; dx++)
                for (int dz = 0; dz <= 5; dz++)
                    w.setBlock(px + sx * dx, g + 30, pz + sz * dz, Block.grass.blockID);
            log("FLOATING pillar " + v + " at " + px + "," + pz + " ground " + g + " platform towards " + sx + "," + sz);
        }
        int ix = ox + 90, iz = oz + 18;
        w.getBlockId(ix, 64, iz);
        int base = w.getHeightValue(ix, iz) + 30;
        for (int dx = -5; dx <= 5; dx++)
            for (int dz = -5; dz <= 5; dz++)
                for (int y = 0; y < 7; y++)
                    w.setBlock(ix + dx, base + y, iz + dz, y == 6 ? Block.grass.blockID : y >= 4 ? Block.dirt.blockID : Block.stone.blockID);
        log("FLOATING island at " + ix + "," + iz + " y " + base);
        // Far chunks get their LOD from disk: save them with the structures.
        try {
            w.saveAllChunks(true, null);
        } catch (Exception e) {
            log("FLOATING save failed: " + e);
        }
    }

    /** East of the origin: a hollow pyramid, an island with trees and a pond, one with a dark underside and one above that. */
    private static void buildSkyIslands(net.minecraft.src.WorldServer w) {
        int ox = Integer.getInteger("neodymium.autotest.originX", 0), oz = Integer.getInteger("neodymium.autotest.originZ", 0);
        int dist = Integer.getInteger("neodymium.autotest.islandDist", 180), base = Integer.getInteger("neodymium.autotest.islandY", 125);
        int px = ox + dist, pz = oz - 40;
        for (int dy = 1; dy <= 6; dy++)
            fill(w, px - 16 + dy * 2, base - dy, pz - 16 + dy * 2, px + 16 - dy * 2, base - dy, pz + 16 - dy * 2, Block.stone.blockID);
        fill(w, px - 16, base, pz - 16, px + 16, base, pz + 16, Block.planks.blockID);
        for (int dy = 1; dy <= 13; dy++) {
            fill(w, px - 14 + dy, base + dy, pz - 14 + dy, px + 14 - dy, base + dy, pz + 14 - dy, Block.netherBrick.blockID);
            if (dy <= 8)
                fill(w, px - 11 + dy, base + dy, pz - 11 + dy, px + 11 - dy, base + dy, pz + 11 - dy, 0);
        }
        int gx = ox + dist, gz = oz + 30;
        island(w, gx, base, gz, 20, 6);
        fill(w, gx - 3, base, gz - 3, gx + 3, base, gz + 3, Block.waterStill.blockID);
        for (int[] t : new int[][]{{-12, -10}, {-12, 8}, {9, -11}, {11, 10}, {0, 14}, {-16, 0}})
            tree(w, gx + t[0], base + 1, gz + t[1]);
        int bx = ox + dist + 190, bz = oz - 10;
        island(w, bx, base, bz, 60, 10);
        island(w, bx, base + 40, bz, 14, 5);
        for (int t = 0; t < 14; t++)
            tree(w, bx - 50 + (t * 37) % 100, base + 1, bz - 30 + (t * 53) % 60);
        for (int[] c : new int[][]{{px, pz}, {gx, gz}, {bx, bz}})
            log("SKYISLAND at " + c[0] + "," + c[1] + " y " + base + " ground " + groundBelow(w, c[0], base - 14, c[1]));
        try {
            w.saveAllChunks(true, null);
        } catch (Exception e) {
            log("SKYISLAND save failed: " + e);
        }
    }

    private static String groundBelow(net.minecraft.src.WorldServer w, int x, int y, int z) {
        int light = w.getSavedLightValue(EnumSkyBlock.Sky, x, y, z);
        while (y > 0 && w.getBlockId(x, y, z) == 0)
            y--;
        return y + " block " + w.getBlockId(x, y, z) + ", sky light under the island " + light;
    }

    private static void island(net.minecraft.src.WorldServer w, int x, int y, int z, int r, int depth) {
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                double d = Math.sqrt(dx * dx + dz * dz) / r;
                int thick = d > 1 ? 0 : 1 + (int) (depth * (1 - d * d));
                for (int k = 0; k < thick; k++)
                    w.setBlock(x + dx, y - k, z + dz, k == 0 ? Block.grass.blockID : k < 3 ? Block.dirt.blockID : Block.stone.blockID, 0, 2);
            }
        }
    }

    private static void tree(net.minecraft.src.WorldServer w, int x, int y, int z) {
        if (w.getBlockId(x, y - 1, z) != Block.grass.blockID)
            return;
        fill(w, x - 2, y + 3, z - 2, x + 2, y + 4, z + 2, Block.leaves.blockID);
        fill(w, x - 1, y + 5, z - 1, x + 1, y + 6, z + 1, Block.leaves.blockID);
        fill(w, x, y, z, x, y + 5, z, Block.wood.blockID);
    }

    private static void fill(net.minecraft.src.WorldServer w, int x0, int y0, int z0, int x1, int y1, int z1, int id) {
        for (int x = x0; x <= x1; x++)
            for (int z = z0; z <= z1; z++)
                for (int y = y0; y <= y1; y++)
                    w.setBlock(x, y, z, id, 0, 2);
    }

    private static void finish(Minecraft mc, String reason) {
        finished = true;
        log("FINISHED: " + reason);
        if (recording != null) {
            try {
                Path path = new File(JFR).toPath();
                recording.dump(path);
                log("JFR recording written to " + path);
            } catch (Exception e) {
                log("JFR dump failed: " + e);
            }
            recording.close();
            recording = null;
        }
        if (out != null) {
            out.close();
            out = null;
        }
        mc.shutdown();
    }

    private static final String JFR = System.getProperty("neodymium.autotest.jfr");
    private static Recording recording;

    private static void open(Minecraft mc) {
        startNanos = System.nanoTime();
        if (JFR != null) {
            try {
                recording = new Recording(Configuration.getConfiguration("profile"));
                recording.enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(2));
                recording.start();
                log("JFR recording started");
            } catch (Exception e) {
                log("JFR start failed: " + e);
            }
        }
        try {
            out = new PrintWriter(new FileWriter(new File(mc.mcDataDir, "ndautotest.log")), true);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private static void deleteWorld(Minecraft mc, String world) {
        deleteDir(new File(new File(mc.mcDataDir, "saves"), world).toPath());
        File[] caches = new File(mc.mcDataDir, "neodymium-lod" + File.separator + "sp").listFiles();
        if (caches != null)
            for (File c : caches)
                if (c.getName().equals(world) || c.getName().startsWith(world + "-"))
                    deleteDir(c.toPath());
    }

    private static void deleteDir(Path dir) {
        if (!Files.exists(dir))
            return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private static void log(String msg) {
        String line = "[ND-AUTOTEST] " + msg;
        System.out.println(line);
        if (out != null)
            out.println(line);
    }
}
