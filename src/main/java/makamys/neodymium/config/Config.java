package makamys.neodymium.config;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.FileSystems;
import java.util.*;
import java.nio.file.WatchEvent;

import api.BTWAddon;
import api.config.AddonConfig;
import java.nio.file.WatchKey;
import makamys.neodymium.Constants;
import makamys.neodymium.command.NeodymiumCommand;
import java.nio.file.WatchService;
import org.lwjgl.input.Keyboard;

public class Config extends BTWAddon {
    public static Config instance;

    @ConfigBoolean(cat="_general", def=true, com="Set this to false to fully disable the mod.")
    public static boolean enabled;
    @ConfigBoolean(cat="_general", def=false, com="Apply changes made in the config file immediately without having to manually reload the renderer. Off by default because it could potentially cause poor performance on certain platforms.")
    public static boolean hotswap;
    @ConfigBoolean(cat="_general", def=true, com="Set this to false to disable update checking.")
    public static boolean updateChecker;

    @ConfigBoolean(cat="render", def=true, com="Don't submit faces for rendering if they are facing away from the camera. Reduces GPU workload at the cost of increasing driver overhead. This will improve the framerate most of the time, but may reduce it if you are not fillrate-limited (such as when playing on a small resolution).")
    public static boolean cullFaces;
    @NeedsReload
    @ConfigBoolean(cat="render", def=false, com="Store texture coordinates as shorts instead of floats. Slightly reduces memory usage and might improve performance by small amount. Might affect visuals slightly, but it's only noticable if the texture atlas is huge.\nDoes nothing if OptiFine with shaders or RPLE is present.")
    public static boolean shortUV;
    @ConfigInt(cat="render", def=1, min=1, max=Integer.MAX_VALUE, com="Interval (in frames) between the sorting of transparent meshes. Increasing this will reduce CPU usage, but also increase the likelyhood of graphical artifacts appearing when transparent chunks are loaded.")
    public static int sortFrequency;
    @ConfigBoolean(cat="render", def=true, com="Don't render meshes that are shrouded in fog. OptiFine also does this when fog is turned on, this setting makes Neodymium follow suit.")
    public static boolean fogOcclusion;
    @ConfigBoolean(cat="render", def=false, com="Do fog occlusion even if fog is disabled.")
    public static boolean fogOcclusionWithoutFog;
    @ConfigBoolean(cat="render", def=false, com="Build chunk meshes in parallel on multiple threads. Significantly improves chunk rebuild performance but may cause issues on some systems. Experimental feature.")
    public static boolean parallelMeshBuilding;
    
    @ConfigEnum(cat="render", def="auto", clazz=AutomatableBoolean.class, com="Render fog? Slightly reduces framerate. `auto` means the OpenGL setting will be respected (as set by mods like OptiFine). Valid values: true, false, auto")
    public static AutomatableBoolean renderFog;
    @ConfigInt(cat="render", def=Integer.MAX_VALUE, min=0, max=Integer.MAX_VALUE, com="Chunks further away than this distance (in chunks) will not have unaligned polygons such as tall grass rendered.")
    public static int maxUnalignedPolygonDistance;
    @ConfigInt(cat="render", def=256,min=16,max=1024,com = "The size of the allocation chunks for opaque geometry (in Megabytes). Requires game restart to apply.")
    public static int bufferSizePass0;
    @ConfigInt(cat="render", def=64,min=16,max=1024,com = "The size of the allocation chunks for transparent geometry (in Megabytes). Requires game restart to apply.")
    public static int bufferSizePass1;

    @ConfigBoolean(cat="misc", def=true, com="Replace splash that says 'OpenGL 1.2!' with 'OpenGL 3.3!'. Just for fun.")
    public static boolean replaceOpenGLSplash;
    @ConfigBoolean(cat="misc", def=false, com="Don't warn about incompatibilities in chat, and activate renderer even in spite of critical ones.")
    public static boolean ignoreIncompatibilities;
    @ConfigBoolean(cat="misc", def=false, com="Don't print non-critical rendering errors.")
    public static boolean silenceErrors;
    
    @ConfigInt(cat="debug", def=-1, min=-1, max=Integer.MAX_VALUE)
    public static int maxMeshesPerFrame;
    @ConfigInt(cat="debug", def=Keyboard.KEY_F4, min=-1, max=Integer.MAX_VALUE, com="The LWJGL keycode of the key that has to be held down while pressing the debug keybinds. Setting this to 0 will make the keybinds usable without holding anything else down. Setting this to -1 will disable debug keybinds entirely.")
    public static int debugPrefix;
    @ConfigBoolean(cat="debug", def=true, com="Set this to false to stop showing the debug info in the F3 overlay.")
    public static boolean showDebugInfo;
    @ConfigBoolean(cat="debug", def=false)
    public static boolean wireframe;
    @ConfigBoolean(cat="debug", def=false, com="Enable building of vanilla chunk meshes. Makes it possible to switch to the vanilla renderer on the fly, at the cost of reducing chunk update performance. Also fixes compatibility with Factorization (see issue #49).\nCompatibility note: Not compatible with FalseTweaks, so enabling this will have no effect if FalseTweaks is present.")
    public static boolean enableVanillaChunkMeshes;
    
    public static boolean lodEnabled = true;
    public static int lodDistance = 256;
    public static int lodQuality = 64;
    public static boolean lodGenerate = true;
    public static int lodGenBudgetMs = 20;
    public static boolean lodDiskCache = true;
    public static int lodGpuMemoryMb = 0;
    public static volatile int lodThreads = 0;
    public static int lodLoadingSpeed = 1;
    public static boolean indirectDraw = true;
    public static boolean bufferStorage = true;

    private static AddonConfig addonConfig;

    private static Map<String, Map<String, String>> config;
    private static File configFile = null;//new File(FabricLauncherBase.getLauncher()., "config/" + MODID + ".cfg");
    private static WatchService watcher;

    public Config() {
        //super("Neodymium BTW", Constants.VERSION, "ND");
    }

    /*public static void reloadConfig(ReloadInfo info) {
        try {
            if(configFile.exists() && Files.size(configFile.toPath()) == 0) {
                // Sometimes the watcher fires twice, and the first time the file is empty.
                // I don't know why. This is the workaround.
                return;
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
        
        config = new Configuration(configFile, VERSION);
        
        config.load();
        
        boolean needReload = loadFields(config);
        if(info != null) {
            info.needReload = needReload;
        }
        Map map = new HashMap<>();
        map.put("", "Note: Some debug features are only available in creative mode or dev environments.");
        config.put("debug", map);
        
        if(config.hasChanged() || (!config.getLoadedConfigVersion().equals(config.getDefinedConfigVersion()))) {
            config.save();
        }
        
        if(hotswap && watcher == null) {
            try {
                registerWatchService();
            } catch(IOException e) {
                LOGGER.log(System.Logger.Level.WARNING,  "Failed to register watch service: " + e + " (" + e.getMessage() + "). Changes to the config file will not be reflected");
            }
        }
    }*/
    
    public static void reloadConfig() {
        //reloadConfig(null);
    }

    @Override
    public void registerConfigProperties(AddonConfig config) {
        config.registerBoolean("enabled", true, "Set this to false to fully disable the mod.");
        config.registerBoolean("hotswap", false, "DOESNT WORK: Apply changes made in the config file immediately without having to manually reload the renderer. Off by default because it could potentially cause poor performance on certain platforms.");
        config.registerBoolean("simplifyChunkMeshes", false, "Simplify chunk meshes so they are made of less vertices. Reduces vertex count at the cost of increasing shader complexity. It seems to reduce performance overall.");
        config.registerBoolean("cullFaces", true, "Don't submit faces for rendering if they are facing away from the camera. Reduces GPU workload at the cost of increasing driver overhead. This will improve the framerate most of the time, but may reduce it if you are not fillrate-limited (such as when playing on a small resolution).");
        config.registerBoolean("shortUV", false, "Store texture coordinates as shorts instead of floats. Slightly reduces memory usage and might improve performance by small amount. Might affect visuals slightly, but it's only noticable if the texture atlas is huge.");
        config.registerInt("sortFrequency", 1, "Interval (in frames) between the sorting of transparent meshes. Increasing this will reduce CPU usage, but also increase the likelyhood of graphical artifacts appearing when transparent chunks are loaded.");
        config.registerBoolean("fogOcclusion", true, "Don't render meshes that are shrouded in fog. OptiFine also does this when fog is turned on, this setting makes Neodymium follow suit.");
        config.registerBoolean("fogOcclusionWithoutFog", false, "Do fog occlusion even if fog is disabled.");
        //registerProperty("VRAMSize", "512", "VRAM buffer size (MB). 512 seems to be a good value on Normal render distance. Increase this if you encounter warnings about the VRAM getting full. Does not affect RAM usage.");
        config.registerString("renderFog", "auto", "Render fog? Slightly reduces framerate. `auto` means the OpenGL setting will be respected (as set by mods like OptiFine). Valid values: true, false, auto");
        config.registerInt("maxUnalignedPolygonDistance", 2147483647, "Chunks further away than this distance (in chunks) will not have unaligned polygons such as tall grass rendered.");
        config.registerInt("bufferSizePass0", 256, "The size of the allocation chunks for opaque geometry (in Megabytes). Requires game restart to apply.");
        config.registerInt("bufferSizePass1", 64, "The size of the allocation chunks for transparent geometry (in Megabytes). Requires game restart to apply.");
        config.registerBoolean("replaceOpenGLSplash", true, "DOESNT WORK: Replace splash that says 'OpenGL 1.2!' with 'OpenGL 3.3!'. Just for fun.");
        config.registerBoolean("ignoreIncompatibilities", false, "Don't warn about incompatibilities in chat, and activate renderer even in spite of critical ones.");
        config.registerBoolean("silenceErrors", false, "Don't print non-critical rendering errors.");
        config.registerInt("maxMeshesPerFrame", -1, "");
        config.registerInt("debugPrefix", 61, "The LWJGL keycode of the key that has to be held down while pressing the debug keybinds. Setting this to 0 will make the keybinds usable without holding anything else down. Setting this to -1 will disable debug keybinds entirely.");
        config.registerBoolean("showDebugInfo", true, "Set this to false to stop showing the debug info in the F3 overlay.");
        config.registerBoolean("wireframe", false, "");
        config.registerBoolean("enableVanillaChunkMeshes", false, "Enable building of vanilla chunk meshes. Makes it possible to switch to the vanilla renderer on the fly, at the cost of reducing chunk update performance.");
        config.registerBoolean("indirectDraw", true, "Draw chunks and LOD terrain with indirect multi-draw (OpenGL 4.3) when available. Cuts driver overhead, which is high on AMD. Disable if terrain is missing or flickers. Requires reloading the world.");
        config.registerBoolean("bufferStorage", true, "Use immutable buffer storage and persistently mapped upload buffers (OpenGL 4.4) when available, so terrain stays in video memory. Disable if terrain looks corrupted. Requires reloading the world.");
        config.registerBoolean("parallelMeshBuilding", false, "Build chunk meshes in parallel on multiple threads. Significantly improves chunk rebuild performance but may cause issues on some systems. Experimental feature.");
        config.registerBoolean("lodEnabled", true, "Render simplified level-of-detail terrain beyond the normal render distance.");
        config.registerInt("lodDistance", 256, 16, 16384, "How far LOD terrain is rendered, in chunks (256 = 4096 blocks).");
        config.registerInt("lodQuality", 64, 16, 256, "LOD detail. Terrain cells are never larger than (distance / lodQuality) blocks, so detail falls off gradually with distance. Higher = more detail, more GPU and generation work.");
        config.registerBoolean("lodGenerate", true, "In singleplayer, generate LOD data for terrain that hasn't been explored yet (in the background).");
        config.registerInt("lodGenBudgetMs", 20, 0, 40, "Only for world types other than the default one, whose LOD terrain is generated on the server thread: at most this many milliseconds per server tick (only the idle part of the tick is used).");
        config.registerBoolean("lodDiskCache", true, "Cache LOD data on disk (in the neodymium-lod folder) so it doesn't need to be regenerated.");
        config.registerInt("lodGpuMemoryMb", 0, 0, 16384, "GPU memory for LOD terrain, in MB. 0 = automatic: a share of the graphics card's memory where it can be detected (NVIDIA, AMD), else 512 MB.");
        config.registerInt("lodThreads", 0, 0, 8, "Background threads generating LOD terrain. 0 = automatic: one per CPU thread beyond the first three, at most 4.");
        config.registerInt("lodLoadingSpeed", 1, 0, 2, "How much of each frame LOD loading may use: 0 = smooth (least), 1 = balanced, 2 = fast (most).");
    }

    @Override
    public void handleConfigProperties(AddonConfig config) {
        addonConfig = config;
        enabled = config.getBoolean("enabled");
        hotswap = config.getBoolean("hotswap");
        cullFaces = config.getBoolean("cullFaces");
        shortUV = config.getBoolean("shortUV");
        sortFrequency = config.getInt("sortFrequency");
        fogOcclusion = config.getBoolean("fogOcclusion");
        fogOcclusionWithoutFog = config.getBoolean("fogOcclusionWithoutFog");
        //VRAMSize = Integer.parseInt(propertyValues.get("VRAMSize"));
        renderFog = AutomatableBoolean.valueOf(config.getString("renderFog").toUpperCase());
        maxUnalignedPolygonDistance = config.getInt("maxUnalignedPolygonDistance");
        bufferSizePass0 = config.getInt("bufferSizePass0");
        bufferSizePass1 = config.getInt("bufferSizePass1");
        replaceOpenGLSplash = config.getBoolean("replaceOpenGLSplash");
        ignoreIncompatibilities = config.getBoolean("ignoreIncompatibilities");
        silenceErrors = config.getBoolean("silenceErrors");
        maxMeshesPerFrame = config.getInt("maxMeshesPerFrame");
        debugPrefix = config.getInt("debugPrefix");
        showDebugInfo = config.getBoolean("showDebugInfo");
        wireframe = config.getBoolean("wireframe");
        enableVanillaChunkMeshes = config.getBoolean("enableVanillaChunkMeshes");
        parallelMeshBuilding = config.getBoolean("parallelMeshBuilding");
        indirectDraw = config.getBoolean("indirectDraw");
        bufferStorage = config.getBoolean("bufferStorage");
        lodEnabled = config.getBoolean("lodEnabled");
        lodDistance = config.getInt("lodDistance");
        lodQuality = config.getInt("lodQuality");
        lodGenerate = config.getBoolean("lodGenerate");
        lodGenBudgetMs = config.getInt("lodGenBudgetMs");
        lodDiskCache = config.getBoolean("lodDiskCache");
        lodGpuMemoryMb = config.getInt("lodGpuMemoryMb");
        lodThreads = config.getInt("lodThreads");
        lodLoadingSpeed = config.getInt("lodLoadingSpeed");
    }

    /** BTW's AddonConfig has no setters: rewrites the key=value lines, keeping the rest of the file. */
    public static void save(Map<String, String> changes) {
        if (changes.isEmpty() || addonConfig == null)
            return;
        try {
            java.nio.file.Path path = addonConfig.getConfigFilePath();
            String text = java.nio.file.Files.exists(path)
                    ? new String(java.nio.file.Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8) : "";
            String newline = text.contains("\r\n") ? "\r\n" : "\n";
            List<String> lines = new ArrayList<>(Arrays.asList(text.split("\r?\n", -1)));
            if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty())
                lines.remove(lines.size() - 1);
            Map<String, String> left = new LinkedHashMap<>(changes);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                int eq = line.indexOf('=');
                if (eq <= 0 || line.trim().startsWith("#"))
                    continue;
                String key = line.substring(0, eq).trim();
                if (left.containsKey(key))
                    lines.set(i, key + "=" + left.remove(key));
            }
            for (Map.Entry<String, String> e : left.entrySet())
                lines.add(e.getKey() + "=" + e.getValue());
            java.nio.file.Files.write(path, (String.join(newline, lines) + newline).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            System.out.println("[Neodymium] Failed to save settings: " + e);
        }
    }


    /*private static boolean loadFields(Map<String, Map<String, String>> config) {
        boolean needReload = false;
        
        for(Field field : Config.class.getFields()) {
            if(!Modifier.isStatic(field.getModifiers())) continue;
            
            NeedsReload needsReload = null;
            ConfigBoolean configBoolean = null;
            ConfigInt configInt = null;
            ConfigEnum configEnum = null;
            
            for(Annotation an : field.getAnnotations()) {
                if(an instanceof NeedsReload) {
                    needsReload = (NeedsReload) an;
                } else if(an instanceof ConfigInt) {
                    configInt = (ConfigInt) an;
                } else if(an instanceof ConfigBoolean) {
                    configBoolean = (ConfigBoolean) an;
                } else if(an instanceof ConfigEnum) {
                    configEnum = (ConfigEnum) an;
                }
            }
            
            if(configBoolean == null && configInt == null && configEnum == null) continue;
            
            Object currentValue = null;
            Object newValue = null;
            try {
                currentValue = field.get(null);
            } catch (Exception e) {
                LOGGER.log(System.Logger.Level.ERROR, "Failed to get value of field " + field.getName());
                e.printStackTrace();
                continue;
            }
            
            if(configBoolean != null) {
                newValue = config.getBoolean(field.getName(), configBoolean.cat(), configBoolean.def(), configBoolean.com());
            } else if(configInt != null) {
                newValue = config.getInt(field.getName(), configInt.cat(), configInt.def(), configInt.min(), configInt.max(), configInt.com()); 
            } else if(configEnum != null) {
                boolean lowerCase = true;
                
                Class<? extends Enum> configClass = configEnum.clazz();
                Map<String, ? extends Enum> enumMap = EnumUtils.getEnumMap(configClass);
                String[] valuesStrUpper = (String[])enumMap.keySet().stream().toArray(String[]::new);
                String[] valuesStr = Arrays.stream(valuesStrUpper).map(s -> lowerCase ? s.toLowerCase() : s).toArray(String[]::new);
                
                // allow upgrading boolean to string list
                ConfigCategory cat = config.getCategory(configEnum.cat());
                Property oldProp = cat.get(field.getName());
                String oldVal = null;
                if(oldProp != null && oldProp.getType() != Type.STRING) {
                    oldVal = oldProp.getString();
                    cat.remove(field.getName());
                }
                
                String newValueStr = config.getString(field.getName(), configEnum.cat(),
                        lowerCase ? configEnum.def().toLowerCase() : configEnum.def().toUpperCase(), configEnum.com(), valuesStr);
                if(oldVal != null) {
                    newValueStr = oldVal;
                }
                if(!enumMap.containsKey(newValueStr.toUpperCase())) {
                    newValueStr = configEnum.def().toUpperCase();
                    if(lowerCase) {
                        newValueStr = newValueStr.toLowerCase();
                    }
                }
                newValue = enumMap.get(newValueStr.toUpperCase());
                
                Property newProp = cat.get(field.getName());
                if(!newProp.getString().equals(newValueStr)) {
                    newProp.set(newValueStr);
                }
            }
            
            if(needsReload != null && !newValue.equals(currentValue)) {
                needReload = true;
            }
            
            try {
                field.set(null, newValue);
            } catch (Exception e) {
                LOGGER.log(System.Logger.Level.ERROR, "Failed to set value of field " + field.getName());
                e.printStackTrace();
            }
        }
        
        return needReload;
    }*/
    
    public static boolean reloadIfChanged(ReloadInfo info) {
        boolean reloaded = false;
        if(watcher != null) {
            WatchKey key = watcher.poll();
            
            if(key != null) {
                for(WatchEvent<?> event: key.pollEvents()) {
                    if(event.context().toString().equals(configFile.getName())) {
                        //reloadConfig(info);
                        reloaded = true;
                    }
                }
                key.reset();
            }
        }
        
        return reloaded;
    }
    
    private static void registerWatchService() throws IOException {
        watcher = FileSystems.getDefault().newWatchService();
        configFile.toPath().getParent().register(watcher, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY);
    }
    
    public static List<HumanReadableConfigElement> getElements() {
        List<HumanReadableConfigElement> list = new ArrayList<>();
        for(String prop : config.get("render").values()) {
            list.add(new HumanReadableConfigElement(prop));
        }
        return list;
    }


    @Override
    public void initialize() {
        instance = this;
        NeodymiumCommand.init();
    }
    
    /*public static void flush() {
        if(config.hasChanged()) {
            config.save();
        }
    }*/
    
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public static @interface NeedsReload {

    }
    
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public static @interface ConfigBoolean {

        String cat();
        boolean def();
        String com() default "";

    }
    
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public static @interface ConfigInt {

        String cat();
        int min();
        int max();
        int def();
        String com() default "";

    }
    
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.FIELD)
    public static @interface ConfigEnum {

        String cat();
        String def();
        String com() default "";
        Class<? extends Enum> clazz();

    }
    
    public static class ReloadInfo {
        public boolean needReload;
    }
    
    public static enum AutomatableBoolean {
        FALSE, TRUE, AUTO
    }
    
}
