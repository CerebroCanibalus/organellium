// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/render/chunk/map/ChunkTrackerHolder.java
// Organellium module: neoforge
package team.visceral.organellium.impl.render.chunk.map;

import net.minecraft.client.multiplayer.ClientLevel;

public interface ChunkTrackerHolder {
    static ChunkTracker get(ClientLevel world) {
        return ((ChunkTrackerHolder) world).sodium$getTracker();
    }

    ChunkTracker sodium$getTracker();
}
