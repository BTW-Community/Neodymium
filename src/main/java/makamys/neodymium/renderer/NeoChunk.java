package makamys.neodymium.renderer;

import java.util.List;

import makamys.neodymium.Neodymium;
import makamys.neodymium.lod.LodManager;
import net.minecraft.src.Chunk;
import net.minecraft.src.Entity;
import net.minecraft.src.Minecraft;

/** A container for the meshes that compose a chunk (16x256x16 region). It keeps track of which meshes should be made visible and which ones should not. */
public class NeoChunk {
	
	int x, z;
	int lod = 0;
	boolean visible;
	boolean dirty;
	NeoRegion region;
	
	ChunkMesh[] chunkMeshes = new ChunkMesh[32];
	
	public boolean[] isSectionVisible = new boolean[16];
	/** All 8 neighbors have block data (edge chunks have unsettled lighting; the LOD covers them). */
	public boolean interior = true;
	int builtSections;
	/** Sections waiting for a rebuild (e.g. after a neighbor chunk arrived) */
	int dirtySections;
	/** From the lowest surface point to the top; -1 = not known yet */
	private int surfaceSections = -1;
	/** Hides the LOD: the sections in view are built and haven't been rebuilt for a moment. Latched, so later block updates don't bring the LOD back. */
	private boolean settled;
	private long completeSinceMs = -1, cleanSinceMs = -1;
	private int settleFrame = -1;
	private boolean settleResult;
	private static final long SETTLE_MS = 300, MAX_WAIT_MS = 2000;

	/** Called while drawing, with the current frustum; once per frame. */
	public boolean isSettled(long now) {
		int frame = renderer.frameCount();
		if (frame != settleFrame) {
			settleFrame = frame;
			settleResult = checkSettled(now);
		}
		return settleResult;
	}

	private boolean checkSettled(long now) {
		if (!interior || surfaceSections < 0 && !updateSurfaceSections()) {
			unsettle();
			return false;
		}
		if (settled && (surfaceSections & ~builtSections) == 0)
			return true;
		// Vanilla only builds sections in view: one coming into view unbuilt would be a hole.
		int inView = renderer.sectionsInView(x, z, surfaceSections);
		if ((inView & ~builtSections) != 0) {
			unsettle();
			return false;
		}
		if (settled)
			return true;
		if (completeSinceMs < 0)
			completeSinceMs = now;
		if ((dirtySections & inView) != 0)
			cleanSinceMs = -1;
		else if (cleanSinceMs < 0)
			cleanSinceMs = now;
		settled = cleanSinceMs >= 0 && now - cleanSinceMs >= SETTLE_MS || now - completeSinceMs >= MAX_WAIT_MS;
		return settled;
	}

	void unsettle() {
		if (settled)
			LodManager.realChunkLost();
		settled = false;
		completeSinceMs = cleanSinceMs = -1;
	}

	/** Sections changed: the surface range is recomputed when next needed. */
	void sectionsChanged() {
		surfaceSections = -1;
	}

	private boolean updateSurfaceSections() {
		Chunk c = Minecraft.getMinecraft().theWorld == null ? null
				: Minecraft.getMinecraft().theWorld.getChunkFromChunkCoords(x, z);
		if (c == null || c.isEmpty())
			return false;
		int top = Math.max(0, Math.min(15, c.getTopFilledSegment() >> 4));
		int bottom = Math.max(0, Math.min(top, (c.heightMapMinimum - 1) >> 4));
		surfaceSections = (2 << top) - (1 << bottom);
		return true;
	}
	
	NeoRenderer renderer = Neodymium.renderer;
	
	public NeoChunk(int x, int z, NeoRegion region) {
		this.x = x;
		this.z = z;
		this.region = region;
	}
	
	@Override
	public String toString() {
		return "NeoChunk(" + x + ", " + z + ")";
	}
	
	public double distSq(Entity entity) {
		return Math.pow(entity.posX - x * 16, 2) + Math.pow(entity.posZ - z * 16, 2);
	}
	
	public void putChunkMeshes(int cy, List<ChunkMesh> newChunkMeshes, boolean addOnly) {
		for(int i = 0; i < 2; i++) {
		    ChunkMesh newChunkMesh = newChunkMeshes.size() > i ? newChunkMeshes.get(i) : null;
		    
		    if(newChunkMesh != null || !addOnly) {
    		    if(chunkMeshes[cy * 2 + i] != null) {
    			    renderer.removeMesh(chunkMeshes[cy * 2 + i]);
    			    chunkMeshes[cy * 2 + i].destroy();
                    region.meshes--;
                    dirty = true;
    			}
    		    if(newChunkMesh != null){
    			    region.meshes++;
    			    dirty = true;
    			}
    		    chunkMeshes[cy * 2 + i] = newChunkMesh;
		    }
		}
		if(dirty) {
		    Neodymium.renderer.neoChunkChanged(this);
		}
	}
	
	public boolean hasChunkMeshes() {
		for(ChunkMesh cm : chunkMeshes) {
			if(cm != null) {
				return true;
			}
		}
		return false;
	}
	
	public void tick() {
        setLOD(2);
        if (((x + z) & 31) == (Neodymium.renderer.frameCount() & 31) && hasChunkMeshes()) {
            boolean now = LodManager.hasNeighborData(x, z);
            if (now != interior) {
                interior = now;
                if (!now)
                    unsettle();
                Neodymium.renderer.neoChunkChanged(this);
            }
        }
	}
	
   public void setLOD(int lod) {
        if(lod == this.lod) return;
        
        this.lod = lod;
        Neodymium.renderer.neoChunkChanged(this);
        if(!dirty) {
            if(lod < 2) {
                for(int i = 0; i < chunkMeshes.length; i++) {
                    if(chunkMeshes[i] != null) {
                        chunkMeshes[i].destroy();
                        chunkMeshes[i] = null;
                        region.meshes--;
                    }
                }
            }
        }
    }
   
	public void destroy() {
	    for(ChunkMesh cm: chunkMeshes) {
	        if(cm != null) {
	            cm.destroy();
	            region.meshes--;
	        }
	    }
	    Neodymium.renderer.setVisible(this, false);
	}
	
	public boolean isFullyVisible() {
	    if(!visible) return false;
	    for(boolean b : isSectionVisible) {
	        if(!b) {
	            return false;
	        }
	    }
	    return true;
	}
	
    public boolean isEmpty() {
        for(ChunkMesh cm: chunkMeshes) {
            if(cm != null) {
                return false;
            }
        }
        return true;
    }
	
}
