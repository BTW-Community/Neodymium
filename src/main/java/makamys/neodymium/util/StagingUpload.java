package makamys.neodymium.util;

import java.nio.ByteBuffer;

import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GLSync;

import static org.lwjgl.opengl.GL11.GL_NO_ERROR;
import static org.lwjgl.opengl.GL11.glGetError;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL30.GL_MAP_WRITE_BIT;
import static org.lwjgl.opengl.GL30.glMapBufferRange;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.opengl.GL32.*;
import static org.lwjgl.opengl.GL44.GL_DYNAMIC_STORAGE_BIT;
import static org.lwjgl.opengl.GL44.GL_MAP_COHERENT_BIT;
import static org.lwjgl.opengl.GL44.GL_MAP_PERSISTENT_BIT;

// Batches uploads through a staging buffer and copies them GPU-side; flush() must run before targets are read.
// With buffer storage it's a persistently mapped, fenced ring (no per-flush allocation on AMD); otherwise orphaned.
public final class StagingUpload {
    static final boolean DISABLED = AutoTest.ENABLED && Boolean.getBoolean("neodymium.autotest.noStaging");

    private static final int BATCH_BYTES = 4 << 20;
    private static final int SEGMENTS = 4;
    private static final long WAIT_NANOS = 1_000_000L;

    private static int buffer;
    private static boolean persistent;
    private static ByteBuffer ring;
    private static final GLSync[] fences = new GLSync[SEGMENTS];
    private static final boolean[] unfenced = new boolean[SEGMENTS];
    private static int segment, segmentUsed;

    private static ByteBuffer batch;
    private static int sendBuffer;

    private static int ops;
    private static int[] opTarget = new int[256];
    private static long[] opOffset = new long[256];
    private static int[] opStart = new int[256], opLength = new int[256];

    private StagingUpload() {}

    /** Storage flags for buffers this class writes (by copy). The test path without staging writes them directly. */
    public static int targetStorageFlags() {
        return DISABLED ? GL_DYNAMIC_STORAGE_BIT : 0;
    }

    public static void upload(int target, long offset, ByteBuffer data) {
        int n = data.remaining();
        if (n == 0)
            return;
        if (DISABLED) {
            glBindBuffer(GL_ARRAY_BUFFER, target);
            glBufferSubData(GL_ARRAY_BUFFER, offset, data);
            glBindBuffer(GL_ARRAY_BUFFER, 0);
            return;
        }
        if (buffer == 0)
            create();
        if (n > BATCH_BYTES / 2) {
            if (!persistent) {
                flush();
                send(target, offset, data);
                return;
            }
            // In pieces through the ring: they are merged again where they land next to each other.
            int pos = data.position(), limit = data.limit();
            try {
                for (int at = pos; at < limit; at += BATCH_BYTES / 2) {
                    data.limit(Math.min(limit, at + BATCH_BYTES / 2)).position(at);
                    upload(target, offset + (at - pos), data);
                }
            } finally {
                data.limit(limit).position(pos);
            }
            return;
        }
        int start;
        int pos = data.position();
        if (persistent) {
            start = (segmentUsed + 3) & ~3;
            if (start + n > BATCH_BYTES) {
                flush();
                nextSegment();
                start = 0;
            }
            segmentUsed = start + n;
            unfenced[segment] = true;
            start += segment * BATCH_BYTES;
            ring.limit(start + n).position(start);
            ring.put(data);
        } else {
            if (batch == null)
                batch = BufferUtils.createByteBuffer(BATCH_BYTES);
            if (batch.remaining() < n)
                flush();
            start = batch.position();
            batch.put(data);
        }
        data.position(pos);
        if (ops == opTarget.length) {
            int cap = ops * 2;
            opTarget = java.util.Arrays.copyOf(opTarget, cap);
            opOffset = java.util.Arrays.copyOf(opOffset, cap);
            opStart = java.util.Arrays.copyOf(opStart, cap);
            opLength = java.util.Arrays.copyOf(opLength, cap);
        }
        opTarget[ops] = target;
        opOffset[ops] = offset;
        opStart[ops] = start;
        opLength[ops] = n;
        ops++;
    }

    public static void flush() {
        if (ops == 0)
            return;
        glBindBuffer(GL_COPY_READ_BUFFER, buffer);
        if (!persistent) {
            batch.flip();
            // Fresh storage of a constant size: queued copies may still read the old one.
            glBufferData(GL_COPY_READ_BUFFER, BATCH_BYTES, GL_STREAM_DRAW);
            glBufferSubData(GL_COPY_READ_BUFFER, 0, batch);
            batch.clear();
        }
        int bound = 0;
        for (int i = 0; i < ops; ) {
            int target = opTarget[i], start = opStart[i];
            long offset = opOffset[i];
            long length = opLength[i];
            // Uploads that sit next to each other in both buffers (e.g. meshes appended in order) are one copy.
            int j = i + 1;
            while (j < ops && opTarget[j] == target && opStart[j] == start + length && opOffset[j] == offset + length) {
                length += opLength[j];
                j++;
            }
            if (target != bound) {
                bound = target;
                glBindBuffer(GL_COPY_WRITE_BUFFER, bound);
            }
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, start, offset, length);
            i = j;
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
        ops = 0;
        if (persistent)
            fence(segment);
    }

    private static void create() {
        buffer = glGenBuffers();
        persistent = false;
        if (GLCaps.persistentStaging) {
            int flags = GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT;
            while (glGetError() != GL_NO_ERROR) ; // only this allocation's errors count below
            glBindBuffer(GL_COPY_READ_BUFFER, buffer);
            GLCaps.storage(GL_COPY_READ_BUFFER, (long) BATCH_BYTES * SEGMENTS, flags);
            ByteBuffer mapped = glGetError() == GL_NO_ERROR
                    ? glMapBufferRange(GL_COPY_READ_BUFFER, 0, (long) BATCH_BYTES * SEGMENTS, flags, null) : null;
            glBindBuffer(GL_COPY_READ_BUFFER, 0);
            if (mapped != null && glGetError() == GL_NO_ERROR) {
                ring = mapped;
                persistent = true;
                segment = 0;
                segmentUsed = 0;
            } else {
                System.out.println("[Neodymium] Couldn't map the staging buffer persistently, orphaning it instead");
                glDeleteBuffers(buffer);
                buffer = glGenBuffers();
            }
        }
    }

    private static void fence(int s) {
        if (!unfenced[s])
            return;
        if (fences[s] != null)
            glDeleteSync(fences[s]);
        fences[s] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        unfenced[s] = false;
    }

    private static void nextSegment() {
        fence(segment);
        segment = (segment + 1) % SEGMENTS;
        segmentUsed = 0;
        GLSync f = fences[segment];
        if (f == null)
            return;
        // Only waits when the GPU is several segments of uploads behind: then it has to catch up anyway.
        int r = glClientWaitSync(f, GL_SYNC_FLUSH_COMMANDS_BIT, 0);
        while (r == GL_TIMEOUT_EXPIRED)
            r = glClientWaitSync(f, GL_SYNC_FLUSH_COMMANDS_BIT, WAIT_NANOS);
        glDeleteSync(f);
        fences[segment] = null;
    }

    private static void send(int target, long offset, ByteBuffer data) {
        if (sendBuffer == 0)
            sendBuffer = glGenBuffers();
        glBindBuffer(GL_COPY_READ_BUFFER, sendBuffer);
        glBufferData(GL_COPY_READ_BUFFER, data, GL_STREAM_DRAW);
        glBindBuffer(GL_COPY_WRITE_BUFFER, target);
        glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, offset, data.remaining());
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
    }

    public static void destroy() {
        flush();
        for (int s = 0; s < SEGMENTS; s++) {
            if (fences[s] != null)
                glDeleteSync(fences[s]);
            fences[s] = null;
            unfenced[s] = false;
        }
        if (buffer != 0) {
            glDeleteBuffers(buffer); // also unmaps it
            buffer = 0;
        }
        if (sendBuffer != 0) {
            glDeleteBuffers(sendBuffer);
            sendBuffer = 0;
        }
        ring = null;
        persistent = false;
        segment = segmentUsed = 0;
    }
}
