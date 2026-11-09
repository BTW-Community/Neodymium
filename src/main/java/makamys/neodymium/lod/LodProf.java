package makamys.neodymium.lod;

import makamys.neodymium.util.AutoTest;
import org.lwjgl.opengl.GLContext;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;

import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL33.*;

/**
 * Frame spike logger (client thread), for automated tests only ({@link AutoTest}):
 * every frame slower than 40 ms is logged with the time the LOD code spent in each phase during it, and GC
 * time; frames the GPU took that long for are logged with where the GPU time went (between timestamp marks)
 * and the GPU traffic of that frame.
 */
public final class LodProf {
    public static final boolean ENABLED = AutoTest.ENABLED;
    private static final long SPIKE_NS = 40_000_000L;

    public static final int QUEUE = 0, DIRTY = 1, SELECT = 2, REQUEST = 3, MESH_REQ = 4, EVICT = 5, SAVE = 6,
            RENDER = 7, UPLOAD = 8, DRAW = 9, SAMPLE = 10, APPLY = 11, COLORS = 12, PREDRAW = 13, PRE_TILES = 14, PRE_GL = 15;
    private static final String[] NAMES = {"queue", "dirty", "select", "request", "meshReq", "evict", "save",
            "render", "upload", "draw", "sample", "apply", "colors", "predraw", "pre.tiles", "pre.gl"};
    private static final long[] ns = new long[NAMES.length];
    private static final int[] count = new int[NAMES.length];

    private static long frameStart, lastGcMs, lastGcCount;
    private static long frameNo;
    private static List<GarbageCollectorMXBean> gcs;

    // Per-frame GPU traffic counters.
    public static final int C_LOD_UPLOAD = 0, C_LOD_PAGES = 1, C_REAL_UPLOAD = 2, C_REAL_MOVE = 3, C_REAL_UPLOADS = 4;
    private static final String[] C_NAMES = {"lodUploadKB", "lodPages", "realUploadKB", "realMoveKB", "realUploads"};
    private static final long[] counters = new long[C_NAMES.length];

    // GPU timestamps: mark 0 at frame start, the others placed in the renderer. Read a few frames late.
    public static final int M_LOD_START = 1, M_LOD_END = 2, M_REAL0_END = 3, M_REAL1_END = 4;
    private static final int MARKS = 5;
    private static final String[] SEGMENTS = {"preLod", "lod", "real0", "toReal1End", "rest"};
    private static final int RING = 8;
    private static int[][] queries;
    private static boolean gpuDisabled;
    private static final boolean[][] issued = new boolean[RING][MARKS];
    private static final long[][] stamps = new long[RING][MARKS];
    private static final long[] slotFrame = new long[RING];
    private static final long[][] slotCounters = new long[RING][C_NAMES.length];
    private static long nextToRead;
    private static long[] prevStamps;
    private static long[] prevCounters;
    private static long prevFrame = -1;

    private LodProf() {}

    public static long start() {
        return ENABLED ? System.nanoTime() : 0;
    }

    public static void end(int phase, long t0) {
        if (ENABLED) {
            long d = System.nanoTime() - t0;
            ns[phase] += d;
            count[phase]++;
            windowNs[phase] += d;
        }
    }

    private static final long[] windowNs = new long[NAMES.length];
    private static long windowFrames;

    /** Average main-thread time per frame of each phase since the last call (for AutoTest's periodic samples). */
    public static String takeWindow() {
        StringBuilder sb = new StringBuilder("LOD main thread per frame:");
        long frames = Math.max(1, windowFrames);
        for (int i = 0; i < NAMES.length; i++)
            if (windowNs[i] / frames >= 20_000L)
                sb.append(String.format(" %s %.2f", NAMES[i], windowNs[i] / 1e6 / frames));
        Arrays.fill(windowNs, 0);
        windowFrames = 0;
        return sb.toString();
    }

    public static void count(int c, long n) {
        if (ENABLED)
            counters[c] += n;
    }

    /** Records a GPU timestamp for this frame (GL thread). */
    public static void gpuMark(int mark) {
        if (!ENABLED || queries == null || gpuDisabled)
            return;
        long current = frameNo - 1; // frame() has already counted the frame being rendered
        int s = (int) (current % RING);
        if (current < 0 || slotFrame[s] != current || issued[s][mark])
            return;
        glQueryCounter(queries[s][mark], GL_TIMESTAMP);
        issued[s][mark] = true;
    }

    /** Called at the start of every frame: logs the previous frame if it was slow. */
    public static void frame() {
        if (!ENABLED)
            return;
        long now = System.nanoTime();
        if (gcs == null)
            gcs = ManagementFactory.getGarbageCollectorMXBeans();
        long gcMs = 0, gcCount = 0;
        for (GarbageCollectorMXBean b : gcs) {
            gcMs += Math.max(0, b.getCollectionTime());
            gcCount += Math.max(0, b.getCollectionCount());
        }
        long dt = now - frameStart;
        if (frameStart != 0 && dt > SPIKE_NS) {
            StringBuilder sb = new StringBuilder();
            long lod = 0;
            for (int i = 0; i < NAMES.length; i++) {
                if (i == SAMPLE || i == APPLY || i == UPLOAD || i == DRAW || i == COLORS || i >= PREDRAW)
                    continue; // nested in other phases
                lod += ns[i];
            }
            sb.append(String.format("[Neodymium LOD] slow frame %.1f ms (frame %d, ended %s): lod %.1f ms, gc %d ms (%d)", dt / 1e6,
                    frameNo - 1, LocalTime.now(), lod / 1e6, gcMs - lastGcMs, gcCount - lastGcCount));
            for (int i = 0; i < NAMES.length; i++)
                if (ns[i] >= 500_000L)
                    sb.append(String.format(", %s %.1f (%d)", NAMES[i], ns[i] / 1e6, count[i]));
            System.out.println(sb);
        }
        lastGcMs = gcMs;
        lastGcCount = gcCount;
        frameStart = now;
        windowFrames++;
        Arrays.fill(ns, 0);
        Arrays.fill(count, 0);
        if (!gpuDisabled) {
            try {
                gpuFrame();
            } catch (Throwable t) {
                gpuDisabled = true;
            }
        }
        frameNo++;
    }

    /** Reads finished timestamps (in frame order), then starts this frame's slot with its first mark. */
    private static void gpuFrame() {
        if (queries == null) {
            if (!GLContext.getCapabilities().OpenGL33) {
                gpuDisabled = true;
                return;
            }
            queries = new int[RING][MARKS];
            for (int s = 0; s < RING; s++)
                for (int m = 0; m < MARKS; m++)
                    queries[s][m] = glGenQueries();
            Arrays.fill(slotFrame, -1);
            nextToRead = frameNo;
        }
        // The counters gathered since the last call belong to the previous frame.
        if (frameNo > 0) {
            int ps = (int) ((frameNo - 1) % RING);
            if (slotFrame[ps] == frameNo - 1)
                System.arraycopy(counters, 0, slotCounters[ps], 0, counters.length);
        }
        Arrays.fill(counters, 0);

        while (nextToRead < frameNo) {
            int s = (int) (nextToRead % RING);
            if (slotFrame[s] != nextToRead) {
                prevStamps = null;
                nextToRead++;
                continue;
            }
            boolean ready = true;
            for (int m = 0; m < MARKS && ready; m++)
                if (issued[s][m] && glGetQueryObjecti(queries[s][m], GL_QUERY_RESULT_AVAILABLE) == 0)
                    ready = false;
            if (!ready)
                break;
            long[] st = new long[MARKS];
            for (int m = 0; m < MARKS; m++) {
                st[m] = issued[s][m] ? glGetQueryObjecti64(queries[s][m], GL_QUERY_RESULT) : -1;
                issued[s][m] = false;
            }
            slotFrame[s] = -1;
            if (prevStamps != null && prevFrame == nextToRead - 1 && st[0] >= 0 && prevStamps[0] >= 0)
                report(prevFrame, prevStamps, st[0], prevCounters);
            prevStamps = st;
            prevCounters = slotCounters[s].clone();
            prevFrame = nextToRead;
            nextToRead++;
        }

        int s = (int) (frameNo % RING);
        if (slotFrame[s] == -1) {
            slotFrame[s] = frameNo;
            Arrays.fill(slotCounters[s], 0);
            glQueryCounter(queries[s][0], GL_TIMESTAMP);
            issued[s][0] = true;
        }
    }

    private static void report(long frame, long[] st, long nextStart, long[] c) {
        long total = nextStart - st[0];
        if (total <= SPIKE_NS)
            return;
        StringBuilder sb = new StringBuilder(String.format("[Neodymium LOD] slow GPU frame %.1f ms (frame %d, at %s):", total / 1e6,
                frame, LocalTime.now()));
        long last = st[0];
        for (int m = 1; m <= MARKS; m++) {
            long t = m < MARKS ? st[m] : nextStart;
            if (t < 0)
                continue;
            sb.append(String.format(" %s %.1f", SEGMENTS[m - 1], (t - last) / 1e6));
            last = t;
        }
        for (int j = 0; j < C_NAMES.length; j++)
            sb.append(", ").append(C_NAMES[j]).append(' ')
                    .append(j == C_LOD_UPLOAD || j == C_REAL_UPLOAD || j == C_REAL_MOVE ? c[j] / 1024 : c[j]);
        System.out.println(sb);
    }
}
