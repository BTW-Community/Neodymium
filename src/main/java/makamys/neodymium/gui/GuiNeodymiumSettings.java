package makamys.neodymium.gui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;

import org.lwjgl.opengl.GL11;

import makamys.neodymium.config.Config;
import makamys.neodymium.lod.LodGenerator;
import makamys.neodymium.lod.LodManager;
import net.minecraft.src.Minecraft;
import net.minecraft.src.GuiButton;
import net.minecraft.src.GuiScreen;
import net.minecraft.src.I18n;

/**
 * In-game settings (Video Settings -> "Neodymium..."). Changes take effect right away where possible; those that
 * need the LOD or the renderer to start over are applied when the screen is left. Changed values are written to
 * the config file, which stays the place where all settings live.
 */
public class GuiNeodymiumSettings extends GuiScreen {
    private static final int ID_DONE = 200, ID_RENDERER_PAGE = 300, ID_CLEAR_CACHE = 301, ID_OPTION = 1000;

    private final GuiScreen parent;
    private final boolean rendererPage;
    private final Changes changes;
    private boolean openingChild;
    private final List<Option> options = new ArrayList<>();
    private GuiButton clearButton;
    private int clearConfirmTicks;
    private String hoverText;

    public GuiNeodymiumSettings(GuiScreen parent) {
        this(parent, false, new Changes());
    }

    private GuiNeodymiumSettings(GuiScreen parent, boolean rendererPage, Changes changes) {
        this.parent = parent;
        this.rendererPage = rendererPage;
        this.changes = changes;
    }

    // ------------------------------------------------------------------------------------------------
    // Options
    // ------------------------------------------------------------------------------------------------

    /** What a change needs to take effect. */
    private enum Effect { LIVE, RESTART_LOD, RELOAD_RENDERER, WORKERS, GAME_RESTART }

    private static final int[] LOD_DISTANCES = {16, 24, 32, 48, 64, 96, 128, 192, 256, 384, 512, 768, 1024, 1536, 2048};
    private static final int[] LOD_QUALITIES = {16, 24, 32, 48, 64, 96, 128, 192, 256};
    private static final int[] GPU_MEMORY = {0, 128, 192, 256, 384, 512, 768, 1024, 1536, 2048, 3072, 4096, 6144, 8192};
    private static final int[] SORT_FREQUENCIES = {1, 2, 3, 5, 10, 20};
    private static final int[] BUFFER_SIZES_0 = {32, 64, 128, 256, 384, 512, 768, 1024};
    private static final int[] BUFFER_SIZES_1 = {16, 32, 64, 128, 256, 512};
    private static final String[] LOADING_SPEEDS = {"Smooth", "Balanced", "Fast"};

    private List<Option> mainOptions() {
        List<Option> o = new ArrayList<>();
        o.add(bool("lodEnabled", "LOD Terrain", Effect.RESTART_LOD, () -> Config.lodEnabled, v -> Config.lodEnabled = v,
                "Simplified terrain beyond the render distance."));
        o.add(slider("lodDistance", "LOD Distance", Effect.LIVE, LOD_DISTANCES, () -> Config.lodDistance, v -> Config.lodDistance = v,
                v -> v + " chunks", "How far LOD terrain reaches (256 chunks = 4096 blocks). Further needs more GPU memory and generation time."));
        o.add(slider("lodQuality", "LOD Detail", Effect.LIVE, LOD_QUALITIES, () -> Config.lodQuality, v -> Config.lodQuality = v,
                String::valueOf, "How fine distant terrain is. Higher needs more GPU memory and work."));
        o.add(cycle("lodLoadingSpeed", "LOD Loading", Effect.LIVE, new int[]{0, 1, 2}, () -> Config.lodLoadingSpeed,
                v -> Config.lodLoadingSpeed = v, v -> LOADING_SPEEDS[v],
                "How much of each frame LOD loading may use. Smooth keeps the framerate steadiest, Fast fills in quickest."));
        o.add(bool("lodGenerate", "Generate Terrain", Effect.LIVE, () -> Config.lodGenerate, v -> Config.lodGenerate = v,
                "Singleplayer: create LOD terrain for areas not explored yet, in the background."));
        o.add(cycle("lodThreads", "LOD Threads", Effect.WORKERS, new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8}, () -> Config.lodThreads,
                v -> Config.lodThreads = v, v -> v == 0 ? "Auto (" + LodGenerator.autoWorkerCount() + ")" : String.valueOf(v),
                "Background threads creating LOD terrain. Auto: one per CPU thread beyond the first three, at most 4."));
        o.add(slider("lodGpuMemoryMb", "LOD GPU Memory", Effect.RESTART_LOD, GPU_MEMORY, () -> Config.lodGpuMemoryMb,
                v -> Config.lodGpuMemoryMb = v, v -> v == 0 ? "Auto" : megabytes(v),
                "Most graphics card memory LOD terrain may use. Auto: 30% of the card's memory where it can be detected, else 512 MB."));
        o.add(bool("lodDiskCache", "LOD Disk Cache", Effect.RESTART_LOD, () -> Config.lodDiskCache, v -> Config.lodDiskCache = v,
                "Keep LOD terrain on disk, so it loads quickly next time."));
        // Switched when the settings are left (switching right away would start the renderer over twice)
        o.add(bool("enabled", "Neodymium Renderer", Effect.RELOAD_RENDERER,
                () -> changes.enabled != null ? changes.enabled : Config.enabled, v -> changes.enabled = v,
                "Neodymium's chunk renderer. Off: vanilla rendering, and no LOD terrain."));
        return o;
    }

    private List<Option> rendererOptions() {
        List<Option> o = new ArrayList<>();
        o.add(bool("cullFaces", "Back-face Culling", Effect.LIVE, () -> Config.cullFaces, v -> Config.cullFaces = v,
                "Skip faces turned away from the camera. Usually faster."));
        o.add(bool("fogOcclusion", "Fog Occlusion", Effect.LIVE, () -> Config.fogOcclusion, v -> Config.fogOcclusion = v,
                "Skip chunks hidden in fog."));
        o.add(cycle("sortFrequency", "Sorting", Effect.LIVE, SORT_FREQUENCIES, () -> Config.sortFrequency, v -> Config.sortFrequency = v,
                v -> v == 1 ? "Every frame" : "Every " + v + " frames",
                "How often transparent blocks (water, ice) are re-sorted. Less often saves CPU time, but may show artifacts."));
        o.add(bool("showDebugInfo", "F3 Info", Effect.LIVE, () -> Config.showDebugInfo, v -> Config.showDebugInfo = v,
                "Show Neodymium's lines on the F3 screen."));
        o.add(slider("bufferSizePass0", "Opaque Buffer", Effect.GAME_RESTART, BUFFER_SIZES_0, () -> Config.bufferSizePass0,
                v -> Config.bufferSizePass0 = v, GuiNeodymiumSettings::megabytes,
                "Size of each graphics card buffer for solid chunk geometry. Applies after restarting the game."));
        o.add(slider("bufferSizePass1", "Transparent Buffer", Effect.GAME_RESTART, BUFFER_SIZES_1, () -> Config.bufferSizePass1,
                v -> Config.bufferSizePass1 = v, GuiNeodymiumSettings::megabytes,
                "Size of each graphics card buffer for transparent chunk geometry. Applies after restarting the game."));
        return o;
    }

    private static String megabytes(int mb) {
        if (mb < 1024)
            return mb + " MB";
        return mb % 1024 == 0 ? mb / 1024 + " GB" : String.format(java.util.Locale.ROOT, "%.1f GB", mb / 1024.0);
    }

    // ------------------------------------------------------------------------------------------------
    // Screen
    // ------------------------------------------------------------------------------------------------

    @Override
    public void initGui() {
        buttonList.clear();
        options.clear();
        openingChild = false;
        options.addAll(rendererPage ? rendererOptions() : mainOptions());
        int top = height / 6 - 12;
        int cell = 0;
        for (int i = 0; i < options.size(); i++) {
            Option o = options.get(i);
            int x = width / 2 - 155 + cell % 2 * 160, y = top + 24 * (cell / 2);
            buttonList.add(o.slider ? new OptionSlider(ID_OPTION + i, x, y, o) : new GuiButton(ID_OPTION + i, x, y, 150, 20, o.label()));
            cell++;
        }
        if (!rendererPage) {
            int x = width / 2 - 155 + cell % 2 * 160, y = top + 24 * (cell / 2);
            buttonList.add(new GuiButton(ID_RENDERER_PAGE, x, y, 150, 20, "Renderer Settings..."));
            cell += 2 - cell % 2;
            clearButton = new GuiButton(ID_CLEAR_CACHE, width / 2 - 100, top + 24 * (cell / 2), "Clear LOD Cache");
            buttonList.add(clearButton);
            clearConfirmTicks = 0;
        }
        buttonList.add(new GuiButton(ID_DONE, width / 2 - 100, height / 6 + 174, I18n.getString("gui.done")));
    }

    @Override
    protected void actionPerformed(GuiButton button) {
        if (!button.enabled)
            return;
        if (button.id == ID_DONE) {
            mc.displayGuiScreen(parent);
        } else if (button.id == ID_RENDERER_PAGE) {
            openingChild = true;
            mc.displayGuiScreen(new GuiNeodymiumSettings(this, true, changes));
        } else if (button.id == ID_CLEAR_CACHE) {
            if (clearConfirmTicks <= 0) {
                clearConfirmTicks = 60;
                button.displayString = "Click again to clear";
            } else {
                clearConfirmTicks = 0;
                LodManager.clearCache();
                button.displayString = "LOD Cache Cleared";
                button.enabled = false;
            }
        } else if (button.id >= ID_OPTION && button.id < ID_OPTION + options.size() && !(button instanceof OptionSlider)) {
            Option o = options.get(button.id - ID_OPTION);
            o.step(isShiftKeyDown() ? -1 : 1);
            changed(o);
            button.displayString = o.label();
        }
    }

    private void changed(Option o) {
        changes.save.put(o.key, o.saveValue());
        switch (o.effect) {
            case RESTART_LOD -> changes.restartLod = true;
            case WORKERS -> changes.workers = true;
            // RELOAD_RENDERER: decided when applying (only if the setting ends up different)
            default -> {
            }
        }
    }

    @Override
    public void updateScreen() {
        if (clearConfirmTicks > 0 && --clearConfirmTicks == 0 && clearButton != null && clearButton.enabled)
            clearButton.displayString = "Clear LOD Cache";
    }

    @Override
    public void onGuiClosed() {
        // Leaving for the renderer page keeps the changes pending; they are applied when the settings are left.
        if (!openingChild)
            changes.apply();
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        drawDefaultBackground();
        drawCenteredString(fontRenderer, rendererPage ? "Neodymium Renderer Settings" : "Neodymium Settings", width / 2, 15, 0xFFFFFF);
        super.drawScreen(mouseX, mouseY, partialTicks);

        hoverText = null;
        for (Object b : buttonList) {
            GuiButton button = (GuiButton) b;
            if (button.drawButton && button.func_82252_a()) // hovered (as of drawing it)
                hoverText = description(button);
        }
        String text = hoverText != null ? hoverText : status();
        if (text != null) {
            int y = height / 6 + 168 - 4 - 10 * 2;
            for (Object line : fontRenderer.listFormattedStringToWidth(text, 300)) {
                drawCenteredString(fontRenderer, (String) line, width / 2, y, 0xA0A0A0);
                y += 10;
            }
        }
    }

    private String description(GuiButton button) {
        if (button.id >= ID_OPTION && button.id < ID_OPTION + options.size())
            return options.get(button.id - ID_OPTION).description;
        if (button.id == ID_RENDERER_PAGE)
            return "Options of Neodymium's chunk renderer.";
        if (button.id == ID_CLEAR_CACHE)
            return LodManager.get() != null ? "Deletes this world's stored LOD terrain. It is created again."
                    : "Deletes the stored LOD terrain of all worlds.";
        return null;
    }

    private String status() {
        if (rendererPage)
            return null;
        long limit = LodManager.gpuLimitMb();
        if (limit <= 0)
            return null;
        return "LOD terrain: " + LodManager.gpuUsedMb() + " of " + limit + " MB graphics memory in use";
    }

    // ------------------------------------------------------------------------------------------------
    // Applying changes
    // ------------------------------------------------------------------------------------------------

    private static final class Changes {
        final Map<String, String> save = new LinkedHashMap<>();
        boolean restartLod, reloadRenderer, workers;
        /** The renderer setting chosen, until applied (null: unchanged). */
        Boolean enabled;

        void apply() {
            Config.save(save);
            save.clear();
            Minecraft mc = Minecraft.getMinecraft();
            if (enabled != null) {
                reloadRenderer |= enabled != Config.enabled;
                Config.enabled = enabled;
                enabled = null;
            }
            if (reloadRenderer) {
                if (!Config.enabled)
                    LodManager.onWorldChanged(null); // the LOD is drawn by the renderer
                if (mc.theWorld != null && mc.renderGlobal != null)
                    mc.renderGlobal.loadRenderers(); // starts the renderer (and the LOD) over, or switches to vanilla
            } else if (restartLod) {
                LodManager.restart();
            }
            if (workers)
                LodGenerator.applyWorkerCount();
            restartLod = reloadRenderer = workers = false;
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Option types and buttons
    // ------------------------------------------------------------------------------------------------

    private static Option bool(String key, String name, Effect effect, java.util.function.BooleanSupplier get,
                               java.util.function.Consumer<Boolean> set, String description) {
        return new Option(key, name, effect, new int[]{0, 1}, () -> get.getAsBoolean() ? 1 : 0, v -> set.accept(v == 1),
                v -> v == 1 ? "ON" : "OFF", false, description) {
            @Override
            String saveValue() {
                return get.getAsInt() == 1 ? "true" : "false";
            }
        };
    }

    private static Option cycle(String key, String name, Effect effect, int[] values, IntSupplier get, IntConsumer set,
                                IntFunction<String> format, String description) {
        return new Option(key, name, effect, values, get, set, format, false, description);
    }

    private static Option slider(String key, String name, Effect effect, int[] values, IntSupplier get, IntConsumer set,
                                 IntFunction<String> format, String description) {
        return new Option(key, name, effect, values, get, set, format, true, description);
    }

    /** A setting with a list of values (a value set by hand in the config file is added to the list). */
    private static class Option {
        final String key, name, description;
        final Effect effect;
        final int[] values;
        final IntSupplier get;
        final IntConsumer set;
        final IntFunction<String> format;
        final boolean slider;

        Option(String key, String name, Effect effect, int[] values, IntSupplier get, IntConsumer set,
               IntFunction<String> format, boolean slider, String description) {
            this.key = key;
            this.name = name;
            this.effect = effect;
            this.get = get;
            this.set = set;
            this.format = format;
            this.slider = slider;
            this.description = description;
            int current = get.getAsInt();
            if (java.util.Arrays.stream(values).noneMatch(v -> v == current)) {
                values = java.util.Arrays.copyOf(values, values.length + 1);
                values[values.length - 1] = current;
                java.util.Arrays.sort(values);
            }
            this.values = values;
        }

        int index() {
            int current = get.getAsInt();
            for (int i = 0; i < values.length; i++)
                if (values[i] == current)
                    return i;
            return 0;
        }

        void setIndex(int i) {
            set.accept(values[Math.max(0, Math.min(values.length - 1, i))]);
        }

        void step(int dir) {
            setIndex(Math.floorMod(index() + dir, values.length));
        }

        String label() {
            return name + ": " + format.apply(get.getAsInt());
        }

        String saveValue() {
            return String.valueOf(get.getAsInt());
        }
    }

    /** A slider over an option's values, drawn like the vanilla ones. */
    private final class OptionSlider extends GuiButton {
        private final Option option;
        private boolean dragging;

        OptionSlider(int id, int x, int y, Option option) {
            super(id, x, y, 150, 20, option.label());
            this.option = option;
        }

        private float position() {
            return option.values.length < 2 ? 0 : option.index() / (float) (option.values.length - 1);
        }

        @Override
        protected int getHoverState(boolean hovered) {
            return 0;
        }

        @Override
        protected void mouseDragged(Minecraft mc, int mouseX, int mouseY) {
            if (!drawButton)
                return;
            if (dragging)
                setFromMouse(mouseX);
            GL11.glColor4f(1.0F, 1.0F, 1.0F, 1.0F);
            int knob = xPosition + (int) (position() * (width - 8));
            drawTexturedModalRect(knob, yPosition, 0, 66, 4, 20);
            drawTexturedModalRect(knob + 4, yPosition, 196, 66, 4, 20);
        }

        @Override
        public boolean mousePressed(Minecraft mc, int mouseX, int mouseY) {
            if (!super.mousePressed(mc, mouseX, mouseY))
                return false;
            setFromMouse(mouseX);
            dragging = true;
            return true;
        }

        @Override
        public void mouseReleased(int mouseX, int mouseY) {
            dragging = false;
        }

        private void setFromMouse(int mouseX) {
            float f = Math.max(0, Math.min(1, (mouseX - (xPosition + 4)) / (float) (width - 8)));
            int i = Math.round(f * (option.values.length - 1));
            if (i != option.index()) {
                option.setIndex(i);
                changed(option);
            }
            displayString = option.label();
        }
    }
}
