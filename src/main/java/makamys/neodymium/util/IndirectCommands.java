package makamys.neodymium.util;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

import org.lwjgl.BufferUtils;

import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL31.GL_COPY_WRITE_BUFFER;
import static org.lwjgl.opengl.GL40.GL_DRAW_INDIRECT_BUFFER;

/**
 * Draw commands for glMultiDrawArraysIndirect, avoiding per-range driver cost of glMultiDrawArrays (high on AMD).
 * Uploaded into a rotating set of VRAM buffers so a new list never waits on draws reading the previous one.
 */
public final class IndirectCommands {
    public static final int COMMAND_BYTES = 16;
    private static final int RING = 4;
    private static final long MIN_BYTES = 64 * 1024;

    private final int[] buffers = new int[RING];
    private final long[] sizes = new long[RING];
    private int current = -1;
    private ByteBuffer cmd = BufferUtils.createByteBuffer((int) MIN_BYTES);
    private int count;

    public void begin() {
        cmd.clear();
        count = 0;
    }

    /** Appends a command per range in [position, limit) of {@code first} and {@code counts}. Returns the first command's index. */
    public int append(IntBuffer first, IntBuffer counts) {
        int n = first.remaining();
        int base = count;
        if (cmd.remaining() < n * COMMAND_BYTES) {
            ByteBuffer bigger = BufferUtils.createByteBuffer(Integer.highestOneBit((count + n) * COMMAND_BYTES) << 1);
            cmd.flip();
            bigger.put(cmd);
            cmd = bigger;
        }
        int fp = first.position(), cp = counts.position();
        for (int i = 0; i < n; i++) {
            cmd.putInt(counts.get(cp + i)); // count
            cmd.putInt(1);                  // instanceCount
            cmd.putInt(first.get(fp + i));  // first
            cmd.putInt(0);                  // baseInstance
        }
        count += n;
        return base;
    }

    /** Queues the commands for upload: StagingUpload.flush() must run before drawing. */
    public void upload() {
        if (count == 0)
            return;
        current = (current + 1) % RING;
        long bytes = (long) count * COMMAND_BYTES;
        if (sizes[current] < bytes) {
            StagingUpload.flush(); // nothing may still be queued for the old buffer
            if (buffers[current] != 0)
                glDeleteBuffers(buffers[current]);
            long size = Math.max(MIN_BYTES, Long.highestOneBit(bytes) << 1);
            buffers[current] = glGenBuffers();
            glBindBuffer(GL_COPY_WRITE_BUFFER, buffers[current]);
            if (GLCaps.bufferStorage)
                GLCaps.storage(GL_COPY_WRITE_BUFFER, size, StagingUpload.targetStorageFlags());
            else
                glBufferData(GL_COPY_WRITE_BUFFER, size, GL_STATIC_DRAW);
            glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
            sizes[current] = size;
        }
        cmd.flip();
        StagingUpload.upload(buffers[current], 0, cmd);
        cmd.limit(cmd.capacity());
    }

    /** False before the first upload: there is nothing to draw from then. */
    public boolean bind() {
        if (current < 0 || buffers[current] == 0)
            return false;
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, buffers[current]);
        return true;
    }

    public void unbind() {
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, 0);
    }

    public void draw(int mode, int firstCommand, int n) {
        if (n > 0)
            GLCaps.multiDrawArraysIndirect(mode, (long) firstCommand * COMMAND_BYTES, n);
    }

    public void destroy() {
        StagingUpload.flush();
        for (int i = 0; i < RING; i++) {
            if (buffers[i] != 0)
                glDeleteBuffers(buffers[i]);
            buffers[i] = 0;
            sizes[i] = 0;
        }
        current = -1;
    }
}
