package makamys.neodymium.util;

import java.nio.ByteBuffer;

import org.lwjgl.BufferUtils;

import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL31.*;

/**
 * Uploads data into a part of a buffer that is drawn from every frame, without writing into that buffer
 * from the CPU (GL thread only).
 * <p>
 * The GPU runs a few frames behind the CPU, and the queued frames still read the big vertex buffers. Writing
 * into such a buffer with {@code glBufferSubData} makes the driver either wait for those frames to finish, or
 * secretly copy the whole buffer first (hundreds of MB for Neodymium's buffers); with a threaded driver that
 * surfaces as long waits at the next sync point (e.g. {@code glGetError} after the buffer swap). Instead, the data
 * goes into a separate upload buffer with fresh storage every time (never in use by queued work), and a GPU-side
 * copy, ordered like any other command, moves it into place.
 * <p>
 * Uploads are collected and sent together ({@link #flush}): one upload buffer allocation for all of them instead
 * of one per mesh, which some drivers handle much better. They must be flushed before anything reads, moves or
 * deletes their target buffers: draws and buffer moves/deletion call {@link #flush} first.
 */
public final class StagingUpload {
    /** Test only: {@code -Dneodymium.autotest.noStaging=true} writes directly, for comparison. */
    private static final boolean DISABLED = AutoTest.ENABLED && Boolean.getBoolean("neodymium.autotest.noStaging");

    /** Collected uploads are sent once they reach this size; bigger single uploads are sent on their own. */
    private static final int BATCH_BYTES = 4 << 20;

    private static int buffer;
    private static ByteBuffer batch;
    private static int ops;
    private static int[] opTarget = new int[256];
    private static long[] opOffset = new long[256];
    private static int[] opStart = new int[256], opLength = new int[256];

    private StagingUpload() {}

    /** Copies {@code data} (position to limit) into {@code target} at byte {@code offset}, at the next flush. */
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
        if (n > BATCH_BYTES / 2) {
            flush();
            send(target, offset, data);
            return;
        }
        if (batch == null)
            batch = BufferUtils.createByteBuffer(BATCH_BYTES);
        if (batch.remaining() < n)
            flush();
        if (ops == opTarget.length) {
            int cap = ops * 2;
            opTarget = java.util.Arrays.copyOf(opTarget, cap);
            opOffset = java.util.Arrays.copyOf(opOffset, cap);
            opStart = java.util.Arrays.copyOf(opStart, cap);
            opLength = java.util.Arrays.copyOf(opLength, cap);
        }
        opTarget[ops] = target;
        opOffset[ops] = offset;
        opStart[ops] = batch.position();
        opLength[ops] = n;
        ops++;
        int pos = data.position();
        batch.put(data);
        data.position(pos);
    }

    /** Sends the collected uploads: one upload buffer allocation, then one GPU-side copy each, in order. */
    public static void flush() {
        if (ops == 0)
            return;
        batch.flip();
        if (buffer == 0)
            buffer = glGenBuffers();
        glBindBuffer(GL_COPY_READ_BUFFER, buffer);
        // New storage each time ("orphaning"): the previous storage may still be read by queued copies.
        glBufferData(GL_COPY_READ_BUFFER, batch, GL_STREAM_DRAW);
        int bound = 0;
        for (int i = 0; i < ops; i++) {
            if (opTarget[i] != bound) {
                bound = opTarget[i];
                glBindBuffer(GL_COPY_WRITE_BUFFER, bound);
            }
            glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, opStart[i], opOffset[i], opLength[i]);
        }
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
        batch.clear();
        ops = 0;
    }

    private static void send(int target, long offset, ByteBuffer data) {
        if (buffer == 0)
            buffer = glGenBuffers();
        glBindBuffer(GL_COPY_READ_BUFFER, buffer);
        glBufferData(GL_COPY_READ_BUFFER, data, GL_STREAM_DRAW);
        glBindBuffer(GL_COPY_WRITE_BUFFER, target);
        glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, offset, data.remaining());
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
    }

    /** Sends what is pending and frees the upload buffer (when the renderer is destroyed). */
    public static void destroy() {
        flush();
        if (buffer != 0) {
            glDeleteBuffers(buffer);
            buffer = 0;
        }
    }
}
