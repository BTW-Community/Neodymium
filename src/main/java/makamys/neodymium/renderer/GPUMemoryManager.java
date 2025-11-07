package makamys.neodymium.renderer;

import makamys.neodymium.Neodymium;
import makamys.neodymium.renderer.Mesh.GPUStatus;
import makamys.neodymium.util.GuiHelper;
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
import static org.lwjgl.opengl.GL44.*;

import org.lwjgl.MemoryUtil;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GLContext;
import jdk.internal.misc.Unsafe;

/** Manages dynamic memory allocation inside a buffer on the GPU. */
public class GPUMemoryManager {

    private static final long MEGABYTE = 1024 * 1024L;
    private static final long[] BUFFER_SIZE_BYTES = {
            bufferSizePass0 * MEGABYTE,
            bufferSizePass1 * MEGABYTE
    };

    private static final int INDEX_ALLOCATION_SIZE_BYTES = 512 * 4;

    private static final long USED_VRAM_UPDATE_RATE = 1_000_000_000L;
    public static final Unsafe UNSAFE = jdk.internal.misc.Unsafe.getUnsafe();

    private static int copyBuffer = GL_ZERO;
    private static long copyBufferSize = 0;
    
    // Persistent mapping support
    private static Boolean persistentMappingSupported = null;
    private ByteBuffer mappedBuffer = null;
    private long mappedAddress = 0;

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

    public GPUMemoryManager(int managerIndex, int pass, int drawMode, int verticesPerPolygon) throws Exception {
        this.bufferSizeBytes = BUFFER_SIZE_BYTES[pass];

        this.managerIndex = managerIndex;
        this.pass = pass;
        this.drawMode = drawMode;
        this.verticesPerPolygon = verticesPerPolygon;

        try {
            this.VBO = createVBO(bufferSizeBytes);
            this.VAO = createVAO();
            
            // Try to create persistent mapping if supported
            if (isPersistentMappingSupported()) {
                try {
                    mappedBuffer = createPersistentMapping(VBO, bufferSizeBytes);
                } catch (Exception e) {
                    System.err.println("[Neodymium] Failed to create persistent mapping, falling back to glBufferSubData: " + e.getMessage());
                    mappedBuffer = null;
                }
            }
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

    public void runGC(boolean full) {
        var moved = 0;
        var timesReachedEnd = 0;
        var checksLeft = sentMeshes.size();

        while ((!full && moved < 32 && checksLeft > 0) || full && timesReachedEnd < 2 && !sentMeshes.isEmpty()) {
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
                    moveMeshInVBO(mesh, offset);
                    moved++;
                }
            } else if (mesh.gpuStatus == GPUStatus.PENDING_DELETE) {
                deleteMeshFromVBO(mesh);
                sentMeshes.remove(nextMesh);
                if (nextMesh > 0)
                    nextMesh--;
            }
        }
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

    private void moveMeshInVBO(Mesh mesh, long newOffset) {
        moveBytesInVBO(mesh.offset, newOffset, mesh.bufferSize());
        mesh.iFirst = (int) (newOffset / Neodymium.renderer.getStride());
        mesh.offset = newOffset;
    }

    /**
     * Check if persistent mapped buffers are supported (OpenGL 4.4+)
     */
    private static boolean isPersistentMappingSupported() {
        if (persistentMappingSupported == null) {
            try {
                String version = glGetString(GL_VERSION);
                String extensions = glGetString(GL_EXTENSIONS);
                
                // Check OpenGL version or ARB_buffer_storage extension
                boolean hasBufferStorage = extensions != null && extensions.contains("GL_ARB_buffer_storage");
                boolean isGL44 = version != null && parseGLVersion(version) >= 4.4f;
                
                persistentMappingSupported = isGL44 || hasBufferStorage;
                
                if (persistentMappingSupported) {
                    System.out.println("[Neodymium] Persistent mapped buffers supported - using optimized upload path (GL " + version + ")");
                } else {
                    System.out.println("[Neodymium] Persistent mapped buffers not supported - using fallback path (GL " + version + ")");
                }
            } catch (Exception e) {
                persistentMappingSupported = false;
                System.err.println("[Neodymium] Error detecting persistent mapping support: " + e.getMessage());
            }
        }
        return persistentMappingSupported;
    }
    
    /**
     * Parse OpenGL version string to float (e.g., "4.6.0" -> 4.6f)
     */
    private static float parseGLVersion(String version) {
        try {
            // Extract major.minor from version string (e.g., "4.6.0 NVIDIA 461.40")
            String[] parts = version.split("\\s")[0].split("\\.");
            if (parts.length >= 2) {
                int major = Integer.parseInt(parts[0]);
                int minor = Integer.parseInt(parts[1]);
                return major + (minor / 10.0f);
            }
        } catch (Exception e) {
            // Ignore parsing errors
        }
        return 0.0f;
    }
    
    private void copyBytesToVBO(long offset, ByteBuffer bytes) {
        if (bytes.remaining() == 0)
            return;

        if (mappedBuffer != null) {
            int originalSrcPosition = bytes.position();
            long writeSize = bytes.remaining();

            long srcAddr = MemoryUtil.getAddress(bytes) + originalSrcPosition;
            long dstAddr = mappedAddress + offset;
            UNSAFE.copyMemory(srcAddr, dstAddr, writeSize);

            // flush the range so GPU sees the writes
            glBindBuffer(GL_ARRAY_BUFFER, VBO);
            glFlushMappedBufferRange(GL_ARRAY_BUFFER, offset, writeSize);
            glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);

            bytes.position(originalSrcPosition);
        } else {
            // Fallback to traditional glBufferSubData
            glBindBuffer(GL_ARRAY_BUFFER, VBO);
            glBufferSubData(GL_ARRAY_BUFFER, offset, bytes);
            glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
        }
    }
    
    private void moveBytesInVBO(long sourceOffsetBytes, long targetOffsetBytes, long sizeBytes) {
        if (sizeBytes == 0)
            return;

        var targetEndBytes = targetOffsetBytes + sizeBytes;
        var sourceEndBytes = sourceOffsetBytes + sizeBytes;

        glBindBuffer(GL_ARRAY_BUFFER, VBO);
        if (sourceOffsetBytes <= targetEndBytes && sourceEndBytes >= targetOffsetBytes) {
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

    /**
     * Create a persistent mapped buffer for direct CPU→GPU memory access.
     * Uses glMapBufferRange with GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_FLUSH_EXPLICIT_BIT
     * 
     * Note: We use explicit flushing instead of coherent mapping because coherent writes
     * are extremely slow on many drivers due to cache coherency overhead.
     */
    private ByteBuffer createPersistentMapping(int vbo, long sizeBytes) throws Exception {
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        
        // Map with persistent + explicit flush (much faster than coherent on most drivers)
        int flags = GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_FLUSH_EXPLICIT_BIT;
        ByteBuffer mapped = glMapBufferRange(GL_ARRAY_BUFFER, 0, sizeBytes, flags, null);
        if (mapped != null) mappedAddress = MemoryUtil.getAddress(mapped);
        glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
        
        if (mapped == null) {
            throw new Exception("Failed to create persistent mapping - glMapBufferRange returned null");
        }
        
        System.out.println("[Neodymium] Successfully created persistent mapped buffer for pass " + pass + " (" + (sizeBytes / 1024 / 1024) + " MB) with explicit flushing");
        return mapped;
    }
    
    private void destroyImpl() {
        // Unmap persistent buffer if it exists
        if (mappedBuffer != null) {
            try {
                glBindBuffer(GL_ARRAY_BUFFER, VBO);
                glUnmapBuffer(GL_ARRAY_BUFFER);
                glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
                mappedBuffer = null;
            } catch (Exception e) {
                System.err.println("[Neodymium] Error unmapping persistent buffer: " + e.getMessage());
            }
        }
        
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
        
        // Use glBufferStorage for persistent mapping if supported, otherwise fall back to glBufferData
        if (isPersistentMappingSupported()) {
            // Create immutable storage with persistent mapping and dynamic storage hints
            // Note: We don't use GL_MAP_COHERENT_BIT because it's much slower on many drivers
            int flags = GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_DYNAMIC_STORAGE_BIT;
            glBufferStorage(GL_ARRAY_BUFFER, sizeBytes, flags);
        } else {
            // Traditional mutable storage for older OpenGL versions
            glBufferData(GL_ARRAY_BUFFER, sizeBytes, GL_DYNAMIC_DRAW);
        }
        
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

        if (copyBuffer == GL_ZERO)
            copyBuffer = glGenBuffers();
        copyBufferSize = next16Megabyte(requiredSizeBytes);

        glBindBuffer(GL_COPY_WRITE_BUFFER, copyBuffer);
        glBufferData(GL_COPY_WRITE_BUFFER, copyBufferSize, GL_DYNAMIC_COPY);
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
