// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/render/chunk/map/ClientChunkEventListener.java
// Organellium module: neoforge
package team.visceral.organellium.impl.render.chunk.map;

public interface ClientChunkEventListener {
    void updateMapCenter(int chunkX, int chunkZ);

    void updateLoadDistance(int loadDistance);

    void onChunkStatusAdded(int x, int z, int flags);
    void onChunkStatusRemoved(int x, int z, int flags);
}
