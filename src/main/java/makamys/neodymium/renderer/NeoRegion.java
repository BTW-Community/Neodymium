package makamys.neodymium.renderer;

import java.util.ArrayList;
import java.util.List;


import makamys.neodymium.util.FrustumHelper;
import net.minecraft.src.Entity;
import makamys.neodymium.util.Util;

public class NeoRegion {
    public static final int SIZE = 64;
	
	private NeoChunk[][] data = new NeoChunk[SIZE][SIZE];
	private final List<NeoChunk> chunks = new ArrayList<>();
	
	int regionX, regionZ;

	private List<RenderData> renderData = new ArrayList<>();
	
	public int meshes = 0;
	
	private int emptyTicks = 0;

    // Frustum culling state
    public boolean isInFrustum = true;
    private int frustumCheckFrame = -1;

	public RenderData getRenderData(GPUMemoryManager manager) {
		int index = manager.managerIndex;
		while (renderData.size() <= index) {
			renderData.add(new RenderData(regionX * SIZE * 16, 0, regionZ * SIZE * 16));
		}
		return renderData.get(index);
	}
	
	public NeoRegion(int regionX, int regionZ) {
		this.regionX = regionX;
		this.regionZ = regionZ;
	}
	
	public static NeoRegion load(int regionX, int regionZ) {
	    return new NeoRegion(regionX, regionZ);
	}
	
	public NeoChunk getChunkAbsolute(int chunkXAbs, int chunkZAbs) {
		return getChunk(chunkXAbs - regionX * SIZE, chunkZAbs - regionZ * SIZE);
	}
	
	/** Created on first use: most of a region's 64x64 chunks are never touched. */
	public NeoChunk getChunk(int x, int z) {
		if(x >= 0 && x < SIZE && z >= 0 && z < SIZE) {
			NeoChunk chunk = data[x][z];
			if(chunk == null) {
				chunk = data[x][z] = new NeoChunk(regionX * SIZE + x, regionZ * SIZE + z, this);
				chunks.add(chunk);
			}
			return chunk;
		} else {
			return null;
		}
	}
	
	/** Null if nothing has used this chunk yet. */
	public NeoChunk getChunkIfPresent(int chunkXAbs, int chunkZAbs) {
		int x = chunkXAbs - regionX * SIZE, z = chunkZAbs - regionZ * SIZE;
		return x >= 0 && x < SIZE && z >= 0 && z < SIZE ? data[x][z] : null;
	}
	
	public void tick() {
		for(int i = 0; i < chunks.size(); i++) {
			chunks.get(i).tick();
		}
		
		if(meshes == 0) {
		    emptyTicks++;
		} else {
		    emptyTicks = 0;
		}
	}
	
	public void destroy() {
		for(int i = 0; i < chunks.size(); i++) {
			chunks.get(i).destroy();
		}
	}
	
	public double distanceTaxicab(Entity entity) {
	    double centerX = ((regionX * SIZE) + SIZE / 2) * 16;
	    double centerZ = ((regionZ * SIZE) + SIZE / 2) * 16;
	    
	    return Math.max(Math.abs(centerX - entity.posX), Math.abs(centerZ - entity.posZ));
	    
	}
	
	public double distSq(double x, double y, double z) {
        return Util.distSq(regionX + 0.5, 0, regionZ + 0.5, x, y, z);
    }

    /**
     * Test if this region's bounding box is visible in the frustum
     * @param frustum The frustum helper to test against
     * @param frameCounter Current frame counter for caching
     * @param eyePosX Camera X position in world space
     * @param eyePosY Camera Y position in world space
     * @param eyePosZ Camera Z position in world space
     * @return true if the region is at least partially visible
     */
    public boolean testFrustumVisibility(FrustumHelper frustum, int frameCounter, double eyePosX, double eyePosY, double eyePosZ) {
        // Cache frustum test result for current frame
        if (frustumCheckFrame == frameCounter) {
            return isInFrustum;
        }
        frustumCheckFrame = frameCounter;
        
        // Calculate region bounding box in world coordinates
        double minX = regionX * SIZE * 16.0;
        double minY = 0.0;
        double minZ = regionZ * SIZE * 16.0;
        double maxX = (regionX + 1) * SIZE * 16.0;
        double maxY = 256.0; // Minecraft world height
        double maxZ = (regionZ + 1) * SIZE * 16.0;
        
        // Transform to camera-relative coordinates (frustum is in view space)
        minX -= eyePosX;
        minY -= eyePosY;
        minZ -= eyePosZ;
        maxX -= eyePosX;
        maxY -= eyePosY;
        maxZ -= eyePosZ;
        
        isInFrustum = frustum.testAABB(minX, minY, minZ, maxX, maxY, maxZ);
        return isInFrustum;
    }

    public static float toRelativeOffset(double d) {
        return (float)(d - (Math.floor(d / (SIZE * 16.0)) * SIZE * 16.0));
    }
	
	@Override
	public String toString() {
	    return "NeoRegion(" + regionX + ", " + regionZ + ")[n=" + meshes + "]";
	}
    
    public boolean shouldDelete() {
        return emptyTicks > 100;
    }

    public static class RenderData {
        public final double originX, originY, originZ;

		public RenderData(double originX, double originY, double originZ) {
			this.originX = originX;
			this.originY = originY;
			this.originZ = originZ;
		}

        public List<Mesh> getSentMeshes() {
            return sentMeshes;
        }

        private final List<Mesh> sentMeshes = new ArrayList<Mesh>();
        public int batchLimit;
        public int batchFirst;
        
        // Incremental sorting state
        private boolean needsSort = true;
        private int lastSortFrame = -1;
        
        public void markDirty() {
            needsSort = true;
        }
        
        public boolean needsSort() {
            return needsSort;
        }
        
        public void sort(double eyePosX, double eyePosY, double eyePosZ, boolean pass0, boolean pass1, int currentFrame) {
            if (pass0) {
                sentMeshes.sort(Comparators.MESH_DISTANCE_COMPARATOR.setOrigin(eyePosX, eyePosY, eyePosZ).setInverted(false));
            }
            if (pass1) {
                sentMeshes.sort(Comparators.MESH_DISTANCE_COMPARATOR.setOrigin(eyePosX, eyePosY, eyePosZ).setInverted(true));
            }
            needsSort = false;
            lastSortFrame = currentFrame;
        }
        
        public int getLastSortFrame() {
            return lastSortFrame;
        }
    }

    public List<RenderData> getRenderData() {
        return renderData;
    }
}
