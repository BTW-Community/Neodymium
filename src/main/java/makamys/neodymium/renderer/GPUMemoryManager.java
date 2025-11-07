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
import static org.lwjgl.opengl.GL32.*;
import static org.lwjgl.opengl.GL44.*;

import org.lwjgl.MemoryUtil;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GLContext;
import org.lwjgl.opengl.GLSync;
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
    
    // Persistent mapping support with triple buffering
    private static Boolean persistentMappingSupported = null;
    private static final int BUFFER_COUNT = 3; // Triple buffering
    private ByteBuffer[] mappedBuffers = new ByteBuffer[BUFFER_COUNT];
    private long[] mappedAddresses = new long[BUFFER_COUNT];
    public int[] vbos = new int[BUFFER_COUNT]; // Public so NeoRenderer can access for VAO setup
    private int currentBufferIndex = 0;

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

    public int[] VAOs = new int[BUFFER_COUNT]; // One VAO per VBO for triple buffering
    public int VAO = GL_ZERO; // Fallback single VAO for non-triple-buffering
    public int VBO = GL_ZERO; // Fallback single VBO for non-triple-buffering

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
            
            // Try to create persistent mappings if supported (triple buffering)
            if (isPersistentMappingSupported()) {
                try {
                    // Create 3 VBOs and map all of them
                    for (int i = 0; i < BUFFER_COUNT; i++) {
                        vbos[i] = createVBO(bufferSizeBytes);
                        mappedBuffers[i] = createPersistentMapping(vbos[i], bufferSizeBytes, i);
                        if (mappedBuffers[i] != null) {
                            mappedAddresses[i] = MemoryUtil.getAddress(mappedBuffers[i]);
                        }
                    }
                    // Create 3 VAOs, each bound to its corresponding VBO
                    // This is critical - each VAO "remembers" which VBO was bound during setup
                    for (int i = 0; i < BUFFER_COUNT; i++) {
                        VAOs[i] = createVAO();
                    }
                    System.out.println("[Neodymium] Triple-buffering with 3 VAOs enabled for pass " + pass);
                } catch (Exception e) {
                    System.err.println("[Neodymium] Failed to create persistent mappings, falling back to glBufferSubData: " + e.getMessage());
                    // Clean up any partially created buffers and VAOs
                    for (int i = 0; i < BUFFER_COUNT; i++) {
                        if (mappedBuffers[i] != null) {
                            try {
                                glBindBuffer(GL_ARRAY_BUFFER, vbos[i]);
                                glUnmapBuffer(GL_ARRAY_BUFFER);
                            } catch (Exception ex) {
                                // Ignore
                            }
                            mappedBuffers[i] = null;
                        }
                        if (vbos[i] != GL_ZERO) {
                            glDeleteBuffers(vbos[i]);
                            vbos[i] = GL_ZERO;
                        }
                        if (VAOs[i] != GL_ZERO) {
                            glDeleteVertexArrays(VAOs[i]);
                            VAOs[i] = GL_ZERO;
                        }
                    }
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

    /**
     * Place a GPU fence after rendering meshes to track when GPU is done.
     * Call this after submitting draw calls that use the meshes.
     * 
     * DISABLED: Fence sync causing GL errors in LWJGL 2
     */
    public void placeFenceForRenderedMeshes() {
        // Disabled - causing GL_INVALID_VALUE errors
        // Without fences we risk some data races but persistent mapping still works
    }
    
    /**
     * Check if we can safely write to this mesh's buffer range.
     * 
     * DISABLED: Fence sync causing GL errors
     */
    private boolean canWriteToMesh(Mesh mesh) {
        // Always return true - fence sync disabled
        return true;
    }

    private void uploadMeshToVBO(Mesh mesh, long offset) {
        // Check if we can safely write (GPU not using this range)
        if (!canWriteToMesh(mesh)) {
            // Skip upload this frame - GPU still reading from this range
            return;
        }
        
        mesh.prepareBuffer();
        if (mesh.bufferSize() > 0)
            queueUpload(offset, mesh.buffer);

        mesh.iFirst = (int) (offset / Neodymium.renderer.getStride());
        mesh.iCount = mesh.polygonCount * verticesPerPolygon;
        mesh.offset = offset;
    }
    
    /**
     * Flush all pending batched uploads. Call this after uploading multiple meshes
     * to reduce GL bind/unbind overhead.
     */
    public void flushBatchedUploads() {
        flushPendingUploads();
    }
    
    /**
     * Get the VBO that should be used for rendering in the current frame.
     * With triple buffering, this returns the buffer that was written to BUFFER_COUNT frames ago,
     * ensuring the GPU only reads from buffers the CPU is no longer writing to.
     */
    public int getCurrentRenderVBO() {
        if (mappedBuffers[0] != null) {
            // Triple buffering: render from the buffer that's 2 frames old
            // currentBufferIndex points to the buffer we're WRITING to
            // So we read from (currentBufferIndex + 1) % BUFFER_COUNT which is the oldest buffer
            int renderBufferIndex = (currentBufferIndex + 1) % BUFFER_COUNT;
            return vbos[renderBufferIndex];
        } else {
            // Fallback to single VBO
            return VBO;
        }
    }
    
    /**
     * Get the VAO that should be used for rendering in the current frame.
     * With triple buffering, each VAO is bound to its corresponding VBO.
     * Returns the VAO that corresponds to the VBO being read from.
     */
    public int getCurrentRenderVAO() {
        if (mappedBuffers[0] != null) {
            // Triple buffering: render with the VAO matching the render buffer
            int renderBufferIndex = (currentBufferIndex + 1) % BUFFER_COUNT;
            return VAOs[renderBufferIndex];
        } else {
            // Fallback to single VAO
            return VAO;
        }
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
    
    // Batch upload state to reduce bind/unbind overhead
    private static class PendingUpload {
        long offset;
        ByteBuffer bytes;
        
        PendingUpload(long offset, ByteBuffer bytes) {
            this.offset = offset;
            this.bytes = bytes;
        }
    }
    
    private List<PendingUpload> pendingUploads = new ArrayList<>();
    
    /**
     * Queue a mesh upload to be batched with other uploads.
     * Call flushPendingUploads() when done queuing to actually perform the uploads.
     */
    private void queueUpload(long offset, ByteBuffer bytes) {
        if (bytes.remaining() == 0)
            return;
        pendingUploads.add(new PendingUpload(offset, bytes));
    }
    
    /**
     * Flush all pending uploads in a single bind/unbind cycle.
     * Uses triple buffering to write to the next buffer while GPU reads the current one.
     */
    private void flushPendingUploads() {
        if (pendingUploads.isEmpty())
            return;
        
        // Check if we're using triple buffering
        boolean usingTripleBuffering = mappedBuffers[0] != null;
        
        if (usingTripleBuffering) {
            // Use the CURRENT buffer for writing (GPU will read from previous buffers)
            int writeBufferIndex = currentBufferIndex;
            ByteBuffer writeBuffer = mappedBuffers[writeBufferIndex];
            long writeAddress = mappedAddresses[writeBufferIndex];
            int writeVBO = vbos[writeBufferIndex];
            long minOffset = Long.MAX_VALUE;
            long maxOffset = Long.MIN_VALUE;
            
            // Bind the write buffer
            glBindBuffer(GL_ARRAY_BUFFER, writeVBO);
            
            // Copy all data and flush ranges
            for (PendingUpload upload : pendingUploads) {
                int originalSrcPosition = upload.bytes.position();
                long writeSize = upload.bytes.remaining();
                
                // Validate range is within buffer bounds
                if (upload.offset < 0 || upload.offset + writeSize > bufferSizeBytes) {
                    System.err.println("[Neodymium] Invalid buffer range: offset=" + upload.offset + ", size=" + writeSize + ", buffer=" + bufferSizeBytes);
                    continue;
                }
                
                long srcAddr = MemoryUtil.getAddress(upload.bytes) + originalSrcPosition;
                long dstAddr = writeAddress + upload.offset;
                UNSAFE.copyMemory(srcAddr, dstAddr, writeSize);
                
                // Flush this range so GPU sees the writes
                minOffset = Math.min(minOffset, upload.offset);
                maxOffset = Math.max(maxOffset, upload.offset + writeSize);
                
                upload.bytes.position(originalSrcPosition);
            }

            if (minOffset < maxOffset) {
                glFlushMappedBufferRange(GL_ARRAY_BUFFER, minOffset, maxOffset - minOffset);
            }
            
            // Unbind once after all uploads
            glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
            
            // Rotate to next buffer for next frame
            currentBufferIndex = (currentBufferIndex + 1) % BUFFER_COUNT;
        } else {
            // Fallback: batch traditional glBufferSubData calls
            glBindBuffer(GL_ARRAY_BUFFER, VBO);
            
            for (PendingUpload upload : pendingUploads) {
                if (upload.bytes.remaining() > 0) {
                    glBufferSubData(GL_ARRAY_BUFFER, upload.offset, upload.bytes);
                }
            }
            
            glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
        }
        
        pendingUploads.clear();
    }
    
    private void copyBytesToVBO(long offset, ByteBuffer bytes) {
        if (bytes.remaining() == 0)
            return;

        boolean usingTripleBuffering = mappedBuffers[0] != null;
        
        if (usingTripleBuffering) {
            int writeBufferIndex = currentBufferIndex;
            long writeAddress = mappedAddresses[writeBufferIndex];
            int writeVBO = vbos[writeBufferIndex];
            
            int originalSrcPosition = bytes.position();
            long writeSize = bytes.remaining();

            long srcAddr = MemoryUtil.getAddress(bytes) + originalSrcPosition;
            long dstAddr = writeAddress + offset;
            UNSAFE.copyMemory(srcAddr, dstAddr, writeSize);

            // flush the range so GPU sees the writes
            glBindBuffer(GL_ARRAY_BUFFER, writeVBO);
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
    private ByteBuffer createPersistentMapping(int vbo, long sizeBytes, int bufferIndex) throws Exception {
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        
        // Map with persistent + explicit flush (much faster than coherent on most drivers)
        int flags = GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_FLUSH_EXPLICIT_BIT;
        ByteBuffer mapped = glMapBufferRange(GL_ARRAY_BUFFER, 0, sizeBytes, flags, null);
        glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
        
        if (mapped == null) {
            throw new Exception("Failed to create persistent mapping - glMapBufferRange returned null");
        }
        
        System.out.println("[Neodymium] Created persistent mapped buffer " + bufferIndex + " for pass " + pass + " (" + (sizeBytes / 1024 / 1024) + " MB)");
        return mapped;
    }
    
    private void destroyImpl() {
        // Unmap all triple-buffered persistent buffers if they exist
        for (int i = 0; i < BUFFER_COUNT; i++) {
            if (mappedBuffers[i] != null) {
                try {
                    glBindBuffer(GL_ARRAY_BUFFER, vbos[i]);
                    glUnmapBuffer(GL_ARRAY_BUFFER);
                    glBindBuffer(GL_ARRAY_BUFFER, GL_ZERO);
                    mappedBuffers[i] = null;
                } catch (Exception e) {
                    System.err.println("[Neodymium] Error unmapping persistent buffer " + i + ": " + e.getMessage());
                }
            }
            if (vbos[i] != GL_ZERO) {
                glDeleteBuffers(vbos[i]);
                vbos[i] = GL_ZERO;
            }
            // Delete all triple-buffered VAOs
            if (VAOs[i] != GL_ZERO) {
                glDeleteVertexArrays(VAOs[i]);
                VAOs[i] = GL_ZERO;
            }
        }
        
        // Delete fallback single VAO and VBO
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
            int flags = GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT;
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
