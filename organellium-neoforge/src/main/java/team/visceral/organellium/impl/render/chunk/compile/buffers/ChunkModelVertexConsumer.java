// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.compile.buffers;

import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Vector3fc;

public interface ChunkModelVertexConsumer extends VertexConsumer, AutoCloseable {
    /**
     * Flushes the last vertex in the pipeline if needed. Must be called when rendering finishes.
     */
    void close();

    void organellium$setOffset(Vector3fc offset);
}
