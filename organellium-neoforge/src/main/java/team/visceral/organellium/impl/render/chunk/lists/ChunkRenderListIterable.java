// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/render/chunk/lists/ChunkRenderListIterable.java
// Organellium module: neoforge
package team.visceral.organellium.impl.render.chunk.lists;

import java.util.Iterator;

public interface ChunkRenderListIterable {
    Iterator<ChunkRenderList> iterator(boolean reverse);

    default Iterator<ChunkRenderList> iterator() {
        return this.iterator(false);
    }
}
