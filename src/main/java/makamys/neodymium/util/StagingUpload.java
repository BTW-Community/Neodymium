package makamys.neodymium.util;

import java.nio.ByteBuffer;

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
 */
public final class StagingUpload {
    /** Test only: {@code -Dneodymium.autotest.noStaging=true} writes directly, for comparison. */
    private static final boolean DISABLED = AutoTest.ENABLED && Boolean.getBoolean("neodymium.autotest.noStaging");

    private static int buffer;

    private StagingUpload() {}

    /** Copies {@code data} (position to limit) into {@code target} at byte {@code offset}. */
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
            buffer = glGenBuffers();
        glBindBuffer(GL_COPY_READ_BUFFER, buffer);
        // New storage each time ("orphaning"): the previous storage may still be read by queued copies.
        glBufferData(GL_COPY_READ_BUFFER, data, GL_STREAM_DRAW);
        glBindBuffer(GL_COPY_WRITE_BUFFER, target);
        glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, 0, offset, n);
        glBindBuffer(GL_COPY_WRITE_BUFFER, 0);
        glBindBuffer(GL_COPY_READ_BUFFER, 0);
    }

    /** Frees the upload buffer (when the renderer is destroyed). */
    public static void destroy() {
        if (buffer != 0) {
            glDeleteBuffers(buffer);
            buffer = 0;
        }
    }
}
