package makamys.neodymium;

import makamys.neodymium.mixin.PlayerUsageSnooperAccessor;
import com.falsepattern.falsetweaks.api.dynlights.FTDynamicLights;

import java.util.Map;

import com.falsepattern.falsetweaks.modules.dynlights.base.DynamicLights;
import com.falsepattern.rple.internal.client.dynlights.ColorDynamicLights;
import net.fabricmc.loader.impl.gui.FabricGuiEntry;
import makamys.neodymium.config.Config;
import makamys.neodymium.util.virtualjar.IVirtualJar;
import net.fabricmc.loader.launch.common.FabricLauncherBase;
import makamys.neodymium.util.virtualjar.VirtualJar;
import net.minecraft.server.MinecraftServer;
import net.minecraft.entity.Entity;
//import shadersmod.client.Shaders;
import net.minecraft.src.GameSettings;

import org.lwjgl.opengl.GLContext;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import net.minecraft.src.*;

import static makamys.neodymium.Constants.LOGGER;

public class Compat {
    
    private static boolean isGL33Supported;
    
    private static boolean wasAdvancedOpenGLEnabled;
    
    private static boolean IS_RPLE_PRESENT;

    private static boolean IS_FALSE_TWEAKS_PRESENT;

    private static boolean IS_HODGEPODGE_SPEEDUP_ANIMATIONS_ENABLED;
    private static boolean IS_ANGELICA_SPEEDUP_ANIMATIONS_ENABLED;

    private static boolean IS_SHADERS_MOD_PRESENT;

    private static boolean isShadersEnabled;


    public static void init() {
        isGL33Supported = GLContext.getCapabilities().OpenGL33;
        if (!MinecraftServer.getIsServer() && !FabricLauncherBase.getLauncher().isDevelopment() && System.getProperty("os.name") != null && System.getProperty("os.name").toLowerCase().contains("windows")) {
            boolean found = false;
            Minecraft.getMinecraft().getPlayerUsageSnooper().startSnooper();
            Map map = ((PlayerUsageSnooperAccessor) Minecraft.getMinecraft().getPlayerUsageSnooper()).getDataMap();
            for (Object o : map.values()) {
                String s;
                try {
                    s = (String) o;
                } catch (ClassCastException e) {
                    continue;
                }
                //System.out.println(s);
                if (s.equals("-XX:HeapDumpPath=MojangTricksIntelDriversForPerformance_javaw.exe_minecraft.exe.heapdump")) {
                    found = true;
                    break;
                }
        	}
            if (!found) {
                //FabricGuiEntry.displayCriticalError(new RuntimeException("Neodymium requires the JVM argument -XX:HeapDumpPath=MojangTricksIntelDriversForPerformance_javaw.exe_minecraft.exe.heapdump to be set. Please add it to your JVM arguments."), true);
            }
		}
        /*if (Loader.isModLoaded("rple")) {
            IS_RPLE_PRESENT = true;
        }

        if (Loader.isModLoaded("falsetweaks")) {
            IS_FALSE_TWEAKS_PRESENT = true;
        }*/

        /*try {
            if (Launch.classLoader.getClassBytes("shadersmod.client.Shaders") != null) {
                IS_SHADERS_MOD_PRESENT = true;
            }
        } catch (IOException e) {*/
            IS_SHADERS_MOD_PRESENT = false;
        //}


        IS_HODGEPODGE_SPEEDUP_ANIMATIONS_ENABLED = checkIfHodgepodgeSpeedupAnimationsIsEnabled();
        IS_ANGELICA_SPEEDUP_ANIMATIONS_ENABLED = checkIfAngelicaSpeedupAnimationsIsEnabled();
        LOGGER.log(System.Logger.Level.DEBUG, "speedupAnimations compat fix will " + (isSpeedupAnimationsEnabled() ? "" : "not ") + "be enabled");
    }

    public static boolean enableVanillaChunkMeshes() {
        return Config.enableVanillaChunkMeshes && !isFalseTweaksModPresent();
    }

    public static boolean keepRenderListLogic() {
        return enableVanillaChunkMeshes() || Constants.KEEP_RENDER_LIST_LOGIC;
    }

    private static boolean checkIfHodgepodgeSpeedupAnimationsIsEnabled() {
        Boolean result = null;
        /*if (Loader.isModLoaded("hodgepodge")) {
            try {
                Class<?> FixesConfigCls = Class.forName("com.mitchej123.hodgepodge.config.FixesConfig");
                Boolean speedupAnimations = (Boolean)FixesConfigCls.getField("speedupAnimations").get(null);
                result = speedupAnimations;
            } catch(Exception e) {
                LOGGER.debug("Failed to determine if Hodgepodge's speedupAnimations is enabled using new config class, trying old one.", e);
            }
            if(result == null) {
                try {
                    Class<?> CommonCls = Class.forName("com.mitchej123.hodgepodge.Common");
                    Object config = CommonCls.getField("config").get(null);
                    Class<?> configCls = config.getClass();
                    boolean speedupAnimations = (Boolean)configCls.getField("speedupAnimations").get(config);
                    result = speedupAnimations;
                } catch(Exception e) {
                    LOGGER.debug("Failed to determine if Hodgepodge's speedupAnimations is enabled using old config class.", e);
                }
            }
            if(result != null) {
                LOGGER.debug("Hodgepodge's speedupAnimations is set to " + result);
            } else {
                LOGGER.warn("Failed to determine if Hodgepodge's speedupAnimations is enabled, assuming false");
                result = false;
            }
        } else {
            LOGGER.debug("Hodgepodge is missing, treating its speedupAnimations as false");
            result = false;
        }*/
        return Boolean.TRUE.equals(result);
    }
    
    private static boolean checkIfAngelicaSpeedupAnimationsIsEnabled() {
        Boolean result = null;
        /*if (Loader.isModLoaded("angelica")) {
            try {
                Class<?> AngelicaConfigCls = Class.forName("com.gtnewhorizons.angelica.config.AngelicaConfig");
                Boolean speedupAnimations = (Boolean)AngelicaConfigCls.getField("speedupAnimations").get(null);
                result = speedupAnimations;
            } catch(Exception e) {
                LOGGER.debug("Failed to determine if Angelica's speedupAnimations is enabled.", e);
            }
            if(result != null) {
                LOGGER.debug("Angelica's speedupAnimations is set to " + result);
            } else {
                LOGGER.warn("Failed to determine if Angelica's speedupAnimations is enabled, assuming false");
                result = false;
            }
        } else {
            LOGGER.debug("Angelica is missing, treating its speedupAnimations as false");
            result = false;
        }*/
        return Boolean.TRUE.equals(result);
    }

    public static boolean isRPLEModPresent() {
        return IS_RPLE_PRESENT;
    }

    public static boolean isFalseTweaksModPresent() {
        return IS_FALSE_TWEAKS_PRESENT;
    }

    public static boolean ft$isDynamicLights() {
        if (IS_FALSE_TWEAKS_PRESENT) {
            return FalseTweaksCompat.isDynamicLights();
        } else {
            return false;
        }
    }

    public static boolean ft$isDynamicLightsCircular() {
        if (IS_FALSE_TWEAKS_PRESENT) {
            return FalseTweaksCompat.isDynamicLightsCircular();
        } else {
            return false;
        }
    }

    public static Tessellator tessellator() {
        if (IS_FALSE_TWEAKS_PRESENT) {
            return FalseTweaksCompat.getThreadTessellator();
        } else {
            return Tessellator.instance;
        }
    }

    public static boolean isSpeedupAnimationsEnabled() {
        return IS_HODGEPODGE_SPEEDUP_ANIMATIONS_ENABLED || IS_ANGELICA_SPEEDUP_ANIMATIONS_ENABLED;
    }

    public static boolean isOptiFineShadersEnabled() {
        return isShadersEnabled;
    }

    public static void updateOptiFineShadersState() {
        isShadersEnabled = false;
        if (!IS_SHADERS_MOD_PRESENT)
            return;

        /*if (Shaders.getShaderPackName() != null) {
            isShadersEnabled = true;
        }*/
    }

    public static boolean isShadersShadowPass() {
        if (!IS_SHADERS_MOD_PRESENT)
            return false;

        //return Shaders.isShadowPass;
        return false;
    }
    
    public static void getCompatibilityWarnings(List<Warning> warns, List<Warning> criticalWarns, boolean statusCommand){
        if (Minecraft.getMinecraft().gameSettings.advancedOpengl) {
            warns.add(new Warning("Advanced OpenGL is enabled, performance may be poor." + (statusCommand ? " Click here to disable it." : "")).chatAction("neodymium disable_advanced_opengl"));
        }
        
        if(!isGL33Supported) {
            criticalWarns.add(new Warning("OpenGL 3.3 is not supported."));
        }
    }

    public static boolean hasChanged() {
        boolean changed = false;
        
        boolean advGL = Minecraft.getMinecraft().gameSettings.advancedOpengl;
        if(advGL != wasAdvancedOpenGLEnabled) {
            changed = true;
        }
        wasAdvancedOpenGLEnabled = advGL;
        
        return changed;
    }

    public static void forceEnableOptiFineDetectionOfFastCraft() {
        if(Compat.class.getResource("/fastcraft/Tweaker.class") != null) {
            // If OptiFine is present, it's already on the class path at this point, so our virtual jar won't override it.
            LOGGER.log(System.Logger.Level.INFO, "FastCraft is present, applying hack to forcingly enable FastCraft's OptiFine compat");
            VirtualJar.add(new OptiFineStubVirtualJar());
        }
    }
    
    public static boolean disableAdvancedOpenGL() {
        GameSettings gameSettings = Minecraft.getMinecraft().gameSettings;
        
        if(gameSettings.advancedOpengl) {
            gameSettings.advancedOpengl = false;
            gameSettings.saveOptions();
            return true;
        }
        return false;
    }

    private static class OptiFineStubVirtualJar implements IVirtualJar {

        @Override
        public String getName() {
            return "optifine-stub";
        }

        @Override
        public InputStream getInputStream(String path) {
            if(path.equals("/optifine/OptiFineForgeTweaker.class")) {
                // Dummy file to make FastCraft think OptiFine is present.
                LOGGER.log(System.Logger.Level.DEBUG, "Returning a dummy /optifine/OptiFineForgeTweaker.class to force FastCraft compat.");
                return new ByteArrayInputStream(new byte[0]);
            } else {
                return null;
            }
        }
        
    }

    //This extra bit of indirection is needed to avoid accidentally trying to load ThreadedChunkUpdates when FalseTweaks
    // is not installed.
    public static class FalseTweaksCompat {
        public static Tessellator getThreadTessellator() {
            /*if (ThreadedChunkUpdates.isEnabled()) {
                return ThreadedChunkUpdates.getThreadTessellator();
            } else {*/
            return Tessellator.instance;
            //}
        }

        public static boolean isDynamicLights() {
            return FTDynamicLights.isDynamicLights();
        }

        public static boolean isDynamicLightsCircular() {
            return FTDynamicLights.isCircular();
        }

        public static int getLightLevel(Entity entity) {
            return DynamicLights.INSTANCE.getLightLevel(entity);
        }
    }

    public static class RPLECompat {
        public static short getLightLevel(Entity entity) {
            return ColorDynamicLights.INSTANCE.getLightLevel(entity);
        }
    }

    public static class Warning {
        public String text;
        public String chatAction;
        
        public Warning(String text) {
            this.text = text;
        }
        
        public Warning chatAction(String command) {
            this.chatAction = command;
            return this;
        }
    }
}
