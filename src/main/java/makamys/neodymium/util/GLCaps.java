package makamys.neodymium.util;

import makamys.neodymium.config.Config;
import org.lwjgl.opengl.ARBBufferStorage;
import org.lwjgl.opengl.ARBMultiDrawIndirect;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLContext;

/**
 * Optional OpenGL features, read on the render thread when the renderer starts.
 * GPU-only buffers get immutable storage without CPU access flags so AMD keeps them in VRAM
 * (with usage hints like GL_DYNAMIC_DRAW it may place them in system memory without Resizable BAR).
 */
public final class GLCaps {
    public static boolean bufferStorage;
    public static boolean persistentStaging;
    public static boolean indirectDraw;
    private static boolean gl43, gl44;

    public static String vendor = "?", renderer = "?", version = "?";
    private static boolean logged;

    private GLCaps() {}

    public static void init() {
        ContextCapabilities caps = GLContext.getCapabilities();
        gl43 = caps.OpenGL43;
        gl44 = caps.OpenGL44;
        bufferStorage = Config.bufferStorage && (gl44 || caps.GL_ARB_buffer_storage);
        // Persistent mapping needs fences to know when the GPU is done with a range.
        persistentStaging = bufferStorage && (caps.OpenGL32 || caps.GL_ARB_sync);
        indirectDraw = Config.indirectDraw && (gl43 || caps.GL_ARB_multi_draw_indirect);
        vendor = String.valueOf(GL11.glGetString(GL11.GL_VENDOR));
        renderer = String.valueOf(GL11.glGetString(GL11.GL_RENDERER));
        version = String.valueOf(GL11.glGetString(GL11.GL_VERSION));
        if (!logged) {
            logged = true;
            System.out.println("[Neodymium] GPU: " + renderer + " (" + vendor + "), OpenGL " + version);
        }
        System.out.println("[Neodymium] Immutable buffer storage: " + bufferStorage + ", persistent staging: " + persistentStaging
                + ", indirect drawing: " + indirectDraw);
    }

    /** Storage for a buffer only the GPU writes. The buffer must be bound to the target. */
    public static void allocateGpuOnly(int target, long size, int fallbackUsage) {
        if (bufferStorage)
            storage(target, size, 0);
        else
            GL15.glBufferData(target, size, fallbackUsage);
    }

    public static void storage(int target, long size, int flags) {
        if (gl44)
            GL44.glBufferStorage(target, size, flags);
        else
            ARBBufferStorage.glBufferStorage(target, size, flags);
    }

    /** Draws from the bound GL_DRAW_INDIRECT_BUFFER: {@code count} commands of 16 bytes starting at {@code offset}. */
    public static void multiDrawArraysIndirect(int mode, long offset, int count) {
        if (gl43)
            GL43.glMultiDrawArraysIndirect(mode, offset, count, 0);
        else
            ARBMultiDrawIndirect.glMultiDrawArraysIndirect(mode, offset, count, 0);
    }

    public static String describe() {
        return (indirectDraw ? "indirect" : "multidraw") + ", " + (bufferStorage ? "vram storage" : "buffer data")
                + (persistentStaging ? ", persistent staging" : "");
    }
}
