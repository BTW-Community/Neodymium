package makamys.neodymium.renderer;

import makamys.neodymium.config.Config;
import net.minecraft.src.WorldRenderer;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages parallel chunk mesh construction using a thread pool.
 * Offloads expensive mesh building operations from the main thread.
 */
public class ParallelMeshBuilder {
    
    private static final int DEFAULT_THREAD_COUNT = Math.max(2, Runtime.getRuntime().availableProcessors() - 2);
    
    private final ExecutorService executorService;
    private final ConcurrentLinkedQueue<MeshBuildTask> completedTasks = new ConcurrentLinkedQueue<>();
    private final AtomicInteger activeTasks = new AtomicInteger(0);
    private final AtomicInteger totalBuilt = new AtomicInteger(0);
    
    private volatile boolean shuttingDown = false;
    
    public ParallelMeshBuilder() {
        this(DEFAULT_THREAD_COUNT);
    }
    
    public ParallelMeshBuilder(int threadCount) {
        this.executorService = Executors.newFixedThreadPool(
            threadCount,
            new ThreadFactory() {
                private final AtomicInteger threadNumber = new AtomicInteger(1);
                
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "Neodymium-MeshBuilder-" + threadNumber.getAndIncrement());
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY - 1); // Slightly lower priority
                    return t;
                }
            }
        );
    }
    
    /**
     * Submit a chunk for asynchronous mesh building
     */
    public void submitChunkRebuild(WorldRenderer wr, ChunkMesh[] meshes) {
        if (shuttingDown) {
            return;
        }
        
        activeTasks.incrementAndGet();
        
        executorService.submit(() -> {
            try {
                // The mesh construction work happens here on the worker thread
                // meshes array already contains the ChunkMesh objects with captured tessellator data
                for (int pass = 0; pass < meshes.length; pass++) {
                    ChunkMesh mesh = meshes[pass];
                    if (mesh != null) {
                        // finishConstruction() does the heavy lifting:
                        // - Processes polygon data
                        // - Sorts by normals
                        // - Creates ByteBuffer
                        mesh.finishConstruction();
                    }
                }
                
                // Queue the completed task for main thread to process
                completedTasks.offer(new MeshBuildTask(wr, meshes));
                totalBuilt.incrementAndGet();
                
            } catch (Exception e) {
                System.err.println("Error building mesh for chunk at " + wr.posX + ", " + wr.posY + ", " + wr.posZ);
                e.printStackTrace();
            } finally {
                activeTasks.decrementAndGet();
            }
        });
    }
    
    /**
     * Process completed mesh build tasks on the main thread
     * Must be called from the main/render thread
     * @return number of tasks processed
     */
    public int processCompletedTasks(NeoRenderer renderer) {
        int processed = 0;
        MeshBuildTask task;
        
        // Process all completed tasks
        while ((task = completedTasks.poll()) != null) {
            try {
                // Upload meshes to GPU (must happen on main thread due to OpenGL context)
                if (task.meshes != null) {
                    for (ChunkMesh mesh : task.meshes) {
                        if (mesh != null) {
                            renderer.uploadMeshToGPU(mesh);
                        }
                    }
                }
                processed++;
            } catch (Exception e) {
                System.err.println("Error processing completed mesh task");
                e.printStackTrace();
            }
        }
        
        return processed;
    }
    
    /**
     * Get number of tasks currently being built
     */
    public int getActiveTasks() {
        return activeTasks.get();
    }
    
    /**
     * Get number of tasks waiting to be processed by main thread
     */
    public int getPendingTasks() {
        return completedTasks.size();
    }
    
    /**
     * Get total number of meshes built since creation
     */
    public int getTotalBuilt() {
        return totalBuilt.get();
    }
    
    /**
     * Shutdown the thread pool and wait for completion
     */
    public void shutdown() {
        shuttingDown = true;
        executorService.shutdown();
        try {
            if (!executorService.awaitTermination(5, TimeUnit.SECONDS)) {
                executorService.shutdownNow();
            }
        } catch (InterruptedException e) {
            executorService.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
    
    /**
     * Check if parallel building is enabled
     */
    public static boolean isEnabled() {
        // Will be controlled by config later
        return Config.parallelMeshBuilding;
    }
    
    /**
     * Container for a completed mesh build task
     */
    private static class MeshBuildTask {
        final WorldRenderer worldRenderer;
        final ChunkMesh[] meshes;
        
        MeshBuildTask(WorldRenderer wr, ChunkMesh[] meshes) {
            this.worldRenderer = wr;
            this.meshes = meshes;
        }
    }
}
