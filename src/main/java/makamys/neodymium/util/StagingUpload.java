package makamys.neodymium.util;

import java.nio.ByteBuffer;

import org.lwjgl.BufferUtils;

import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL31.*;

// Writing into buffers that queued frames still read makes the driver stall or copy them: uploads go into
// fresh storage of a separate buffer and are copied GPU-side. They are batched, so flush() must run before
// anything reads, moves or deletes their targets.
public final class StagingUpload {
    private static final boolean DISABLED = AutoTest.ENABLED && Boolean.getBoolean("neodymium.autotest.noStaging");

    private static final int BATCH_BYTES = 4 << 20;

    private static int buffer;
    private static ByteBuffer batch;
    private static int ops;
    private static int[] opTarget = new int[256];
    private static long[] opOffset = new long[256];
    private static int[] opStart = new int[256], opLength = new int[256];

    private StagingUpload() {}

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

    public static void flush() {
        if (ops == 0)
            return;
        batch.flip();
        if (buffer == 0)
            buffer = glGenBuffers();
        glBindBuffer(GL_COPY_READ_BUFFER, buffer);
        // Fresh storage: queued copies may still read the old one.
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

    public static void destroy() {
        flush();
        if (buffer != 0) {
            glDeleteBuffers(buffer);
            buffer = 0;
        }
    }
}
