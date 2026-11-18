package makamys.neodymium.renderer;

import makamys.neodymium.Neodymium;
import makamys.neodymium.lod.LodProf;
import makamys.neodymium.renderer.Mesh.GPUStatus;
import makamys.neodymium.util.GLCaps;
import makamys.neodymium.util.GuiHelper;
import makamys.neodymium.util.StagingUpload;
import org.lwjgl.BufferUtils;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static makamys.neodymium.config.Config.bufferSizePass0;
import static makamys.neodymium.config.Config.bufferSizePass1;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL31.*;

/** Manages dynamic memory allocation inside a buffer on the GPU. */
public class GPUMemoryManager {
    private static final long MEGABYTE = 1024 * 1024L;
    private static final long[] BUFFER_SIZE_BYTES = {
            bufferSizePass0 * MEGABYTE,
            bufferSizePass1 * MEGABYTE
    };

    private static final int INDEX_ALLOCATION_SIZE_BYTES = 512 * 4;

    private static final long USED_VRAM_UPDATE_RATE = 1_000_000_000L;

    private static int copyBuffer = GL_ZERO;
    private static long copyBufferSize = 0;

    private final List<Mesh> sentMeshes = new ArrayList<>();

    private final long bufferSizeBytes;

    public final int managerIndex;
    public final int pass;
    public final int drawMode;
    public final int verticesPerPolygon;

    private int indexSize;

    private int nextMesh = 0;

    private long usedVRAM = 0;
    private long lastUsedVRAMUpdate = 0;

    public int VAO = GL_ZERO;
    public int VBO = GL_ZERO;

    public IntBuffer piFirst = null;
    public IntBuffer piCount = null;
    /** Index of this manager's first command in the frame's indirect draw list. */
    public int indirectBase;

    public GPUMemoryManager(int managerIndex, int pass, int drawMode, int verticesPerPolygon) throws Exception {
        this.bufferSizeBytes = BUFFER_SIZE_BYTES[pass];

        this.managerIndex = managerIndex;
        this.pass = pass;
        this.drawMode = drawMode;
        this.verticesPerPolygon = verticesPerPolygon;

        try {
            this.VBO = createVBO(bufferSizeBytes);
            this.VAO = createVAO();
        } catch (Exception e) {
            destroyImpl();
            throw e;
        }

        this.indexSize = INDEX_ALLOCATION_SIZE_BYTES;

        reAllocIndexBuffers();
        piFirst.flip();
        piCount.flip();
    }

    public boolean uploadMesh(Mesh mesh) {
        if(mesh == null || mesh.buffer == null || mesh.verticesPerPolygon != verticesPerPolygon)
            return false;

        if(end() + mesh.bufferSize() >= bufferSizeBytes)
            return false;

        var size = mesh.bufferSize();
        var insertIndex = -1;

        var nextBase = -1L;
        if(!sentMeshes.isEmpty()) {
            if(nextMesh < sentMeshes.size() - 1) {
                var meshA = sentMeshes.get(nextMesh);
                Mesh meshB = null;
                for(var i = nextMesh + 1; i < sentMeshes.size(); i++) {
                    var meshC = sentMeshes.get(i);
                    if(meshC.gpuStatus == Mesh.GPUStatus.SENT) {
                        meshB = meshC;
                        break;
                    }
                }
                if(meshB != null && meshB.offset - meshA.getEnd() >= size) {
                    nextBase = meshA.getEnd();
                    insertIndex = nextMesh + 1;
                }
            }

            if(nextBase == -1)
                nextBase = sentMeshes.get(sentMeshes.size() - 1).getEnd();
        }
        if (nextBase == -1)
            nextBase = 0;

        if (mesh.gpuStatus == GPUStatus.UNSENT) {
            uploadMeshToVBO(mesh, nextBase);

            if (insertIndex == -1) {
                sentMeshes.add(mesh);
            } else {
                sentMeshes.add(insertIndex, mesh);
                nextMesh = insertIndex;
            }
        }

        mesh.gpuStatus = GPUStatus.SENT;
        mesh.attachedManager = this;
        return true;
    }

    public void deleteMesh(Mesh mesh) {
        if(mesh == null || mesh.gpuStatus == GPUStatus.UNSENT)
            return;
        mesh.gpuStatus = GPUStatus.PENDING_DELETE;
        mesh.attachedManager = null;
    }

    public void growIndexBuffers() {
        indexSize *= 1.5F;

        reAllocIndexBuffers();

        piFirst.limit(piFirst.capacity());
        piCount.limit(piCount.capacity());
    }

    /** Big bursts of buffer copies stall the GPU. */
    private static final long GC_MAX_BYTES = 1L << 20;

    public void runGC(boolean full) {
        var moved = 0;
        var movedBytes = 0L;
        var timesReachedEnd = 0;
        var checksLeft = sentMeshes.size();
        // Meshes that sit next to each other all slide down by the same amount: one copy for all of them. Each copy
        // into a buffer that draws read makes some drivers (AMD) wait for the GPU in between.
        long runSource = 0, runTarget = 0, runBytes = 0;

        while ((!full && moved < 32 && movedBytes < GC_MAX_BYTES && checksLeft > 0) || full && timesReachedEnd < 2 && !sentMeshes.isEmpty()) {
            checksLeft--;
            nextMesh++;
            if (nextMesh >= sentMeshes.size()) {
                nextMesh = 0;
                timesReachedEnd++;
            }
            var mesh = sentMeshes.get(nextMesh);

            if (mesh.gpuStatus == GPUStatus.SENT) {
                var offset = nextMesh == 0 ? 0 : sentMeshes.get(nextMesh - 1).getEnd();
                if (mesh.offset != offset) {
                    long size = mesh.bufferSize();
                    movedBytes += size;
                    if (runBytes > 0 && mesh.offset == runSource + runBytes && offset == runTarget + runBytes) {
                        runBytes += size;
                    } else {
                        // Moves only go down, in order: the previous run's source is copied before anything lands on it.
                        moveBytesInVBO(runSource, runTarget, runBytes);
                        runSource = mesh.offset;
                        runTarget = offset;
                        runBytes = size;
                    }
                    setMeshOffset(mesh, offset);
                    moved++;
                }
            } else if (mesh.gpuStatus == GPUStatus.PENDING_DELETE) {
                deleteMeshFromVBO(mesh);
                sentMeshes.remove(nextMesh);
                if (nextMesh > 0)
                    nextMesh--;
            }
        }
        moveBytesInVBO(runSource, runTarget, runBytes);
    }

    public List<String> debugText() {
        final long t = System.nanoTime();
        if(t - lastUsedVRAMUpdate > USED_VRAM_UPDATE_RATE) {
            usedVRAM = 0;
            for(Mesh mesh : sentMeshes) {
                usedVRAM += mesh.bufferSize();
            }
            lastUsedVRAMUpdate = t;
        }
        return Collections.singletonList("PASS " + pass + ": " + (usedVRAM / 1024 / 1024) + "MB (" + (end() / 1024 / 1024) + "MB) / " + (bufferSizeBytes / 1024 / 1024) + "MB");
    }

    public int drawDebugInfo(int yOff) {
        int scale = 10000;
        int rowLength = 512;

        int height = (int)(bufferSizeBytes / scale) / rowLength;
        GuiHelper.drawRectangle(0, yOff, rowLength, height, 0x000000, 50);

        int meshI = 0;
        for(Mesh mesh : sentMeshes) {

            int o = (int)(mesh.offset / 10000);
            int o2 = (int)((mesh.offset + mesh.bufferSize()) / 10000);
            if(o / rowLength == o2 / rowLength) {
                if(mesh.gpuStatus != Mesh.GPUStatus.PENDING_DELETE) {
                    GuiHelper.drawRectangle(o % rowLength, o / rowLength + yOff, mesh.buffer.limit() / scale + 1, 1, meshI == nextMesh ? 0x00FF00 : 0xFFFFFF);
                }
            } else {
                for(int i = o; i < o2; i++) {
                    int x = i % rowLength;
                    int y = i / rowLength;
                    if(mesh.gpuStatus != Mesh.GPUStatus.PENDING_DELETE) {
                        GuiHelper.drawRectangle(x, y + yOff, 1, 1, 0xFFFFFF);
                    }
                }
            }
            meshI++;
        }
        GuiHelper.drawRectangle(0 % rowLength, 0 + yOff, 4, 4, 0x00FF00);
        GuiHelper.drawRectangle((int)(bufferSizeBytes / scale) % rowLength, (int)(bufferSizeBytes / scale) / rowLength + yOff, 4, 4, 0xFF0000);
        return (int)(bufferSizeBytes / scale) / rowLength + yOff;
    }

    public void destroy() {
        destroyCopyBuffer();

        if (Neodymium.renderer != null) {
            NeoRenderer.submitTask(this::destroyImpl, 60);
        } else {
            destroyImpl();
        }
    }

    private void uploadMeshToVBO(Mesh mesh, long offset) {
        mesh.prepareBuffer();
        if (mesh.bufferSize() > 0)
            copyBytesToVBO(offset, mesh.buffer);

        mesh.iFirst = (int) (offset / Neodymium.renderer.getStride());
        mesh.iCount = mesh.polygonCount * verticesPerPolygon;
        mesh.offset = offset;
    }

    private void deleteMeshFromVBO(Mesh mesh) {
        deleteBytesFromVBO(mesh.offset, mesh.bufferSize());
        mesh.iFirst = -1;
        mesh.offset = -1;
        mesh.visible = false;
        mesh.gpuStatus = GPUStatus.UNSENT;
        mesh.destroyBuffer();
    }

    private void reAllocIndexBuffers() {
        piFirst = refreshIntBuffer(piFirst, BufferUtils.createByteBuffer(indexSize * verticesPerPolygon).asIntBuffer());
        piCount = refreshIntBuffer(piCount, BufferUtils.createByteBuffer(indexSize * verticesPerPolygon).asIntBuffer());
    }

    private void setMeshOffset(Mesh mesh, long newOffset) {
        mesh.iFirst = (int) (newOffset / Neodymium.renderer.getStride());
        mesh.offset = newOffset;
    }

    private void copyBytesToVBO(long offset, ByteBuffer bytes) {
        if (bytes.remaining() == 0)
            return;

        LodProf.count(LodProf.C_REAL_UPLOAD, bytes.remaining());
        LodProf.count(LodProf.C_REAL_UPLOADS, 1);
        StagingUpload.upload(VBO, offset, bytes);
    }
    
    private void moveBytesInVBO(long sourceOffsetBytes, long targetOffsetBytes, long sizeBytes) {
        if (sizeBytes == 0)
            return;

        LodProf.count(LodProf.C_REAL_MOVE, sizeBytes);
        StagingUpload.flush(); // pending uploads into the moved range go first
        var targetEndBytes = targetOffsetBytes + sizeBytes;
        var sourceEndBytes = sourceOffsetBytes + sizeBytes;

        glBindBuffer(GL_ARRAY_BUFFER, VBO);
        long gap = sourceOffsetBytes - targetOffsetBytes;
        if (gap > 0 && gap < sizeBytes && gap * 8 >= sizeBytes) {
            // Gap smaller than the size: copy front to back in gap-sized, non-overlapping pieces.
            for (long done = 0; done < sizeBytes; done += gap) {
                long n = Math.min(gap, sizeBytes - done);
                glCopyBufferSubData(GL_ARRAY_BUFFER, GL_ARRAY_BUFFER, sourceOffsetBytes + done, targetOffsetBytes + done, n);
            }
        } else if (sourceOffsetBytes <= targetEndBytes && sourceEndBytes >= targetOffsetBytes) {
            prepareCopyBuffer(sizeBytes);
                    
            glBindBuffer(GL_COPY_WRITE_BUFFER, copyBuffer);
            
            glCopyBufferSubData(GL_ARRAY_BUFFER, GL_COPY_WRITE_BUFFER, sourceOffsetBytes, 0, sizeBytes);
            glCopyBufferSubData(GL_COPY_WRITE_BUFFER, GL_ARRAY_BUFFER, 0, targetOffsetBytes, sizeBytes);
            glBindBuffer(GL_COPY_WRITE_BUFFER, GL_ZERO);
        } else {
            glCopyBufferSubData(GL_ARRAY_BUFFER, GL_ARRAY_BUFFER, sourceOffsetBytes, targetOffsetBytes, sizeBytes);
        }
        glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
    }

    private void deleteBytesFromVBO(long offsetBytes, long sizeBytes) {
        // NO-OP
    }

    private long end() {
        return sentMeshes.isEmpty() ? 0 : sentMeshes.get(sentMeshes.size() - 1).getEnd();
    }

    private void destroyImpl() {
        StagingUpload.flush(); // never copy into a deleted (and maybe reused) buffer name
        if (VAO != GL_ZERO) {
            glDeleteVertexArrays(VAO);
            VAO = GL_ZERO;
        }
        if (VBO != GL_ZERO) {
            glDeleteBuffers(VBO);
            VBO = GL_ZERO;
        }
    }

    private static int createVBO(long sizeBytes) throws Exception {
        flushGLError();

        var vbo = glGenBuffers();
        if (vbo == GL_ZERO)
            throw new Exception("Failed to create new VBO");

        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        // Only GPU copies write it: video memory, not memory the CPU can map (see GLCaps).
        if (GLCaps.bufferStorage)
            GLCaps.storage(GL_ARRAY_BUFFER, sizeBytes, StagingUpload.targetStorageFlags());
        else
            glBufferData(GL_ARRAY_BUFFER, sizeBytes, GL_STATIC_DRAW);
        glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);

        if (checkGLError()) {
            glDeleteBuffers(vbo);
            throw new Exception("Failed to allocate " + sizeBytes + " bytes for new VBO");
        }

        return vbo;
    }

    private static int createVAO() throws Exception {
        var vao = glGenVertexArrays();
        if (vao == GL_ZERO)
            throw new Exception("Failed to create vertex array");
        return vao;
    }

    private static void flushGLError() {
        while (glGetError() != GL_NO_ERROR) ;
    }

    private static boolean checkGLError() {
        return glGetError() != GL_NO_ERROR;
    }

    private static IntBuffer refreshIntBuffer(IntBuffer oldBuf, IntBuffer newBuf) {
        if (oldBuf != null) {
            newBuf.position(oldBuf.position());
        }
        return newBuf;
    }

    private static void prepareCopyBuffer(long requiredSizeBytes) {
        if (copyBufferSize >= requiredSizeBytes)
            return;

        // Immutable storage can't be resized: a bigger one is a new buffer (queued copies keep the old one alive).
        if (copyBuffer != GL_ZERO)
            glDeleteBuffers(copyBuffer);
        copyBuffer = glGenBuffers();
        copyBufferSize = next16Megabyte(requiredSizeBytes);

        glBindBuffer(GL_COPY_WRITE_BUFFER, copyBuffer);
        GLCaps.allocateGpuOnly(GL_COPY_WRITE_BUFFER, copyBufferSize, GL_STATIC_COPY);
        glBindBuffer(GL_COPY_WRITE_BUFFER, GL_ZERO);
    }

    private static void destroyCopyBuffer() {
        if (copyBuffer == GL_ZERO)
            return;

        glDeleteBuffers(copyBuffer);
        copyBuffer = GL_ZERO;
        copyBufferSize = 0;
    }

    private static long next16Megabyte(long size) {
        var sixteenMegs = 16 * MEGABYTE;
        var increments = size / sixteenMegs + 1;
        return increments * sixteenMegs;
    }
}
