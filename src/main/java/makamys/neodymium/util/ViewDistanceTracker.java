package makamys.neodymium.util;

import java.util.List;
import java.util.Set;

import net.minecraft.src.EntityPlayerMP;

/** Implemented by BTW's ChunkTracker (see ChunkTrackerMixin). */
public interface ViewDistanceTracker {
    int nd$getViewDistance();

    void nd$setViewDistance(int chunks);

    List<EntityPlayerMP> nd$getPlayers();

    /** Watched chunks whose loading was deferred (see IntegratedViewDistance.deferLoad). */
    Set<Long> nd$getPending();
}
