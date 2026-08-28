// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.gl.device;

import team.visceral.organellium.impl.gl.tessellation.GlIndexType;

public interface DrawCommandList extends AutoCloseable {
    void multiDrawElementsBaseVertex(MultiDrawBatch batch, GlIndexType indexType);

    /** Single indirect draw using all commands in the buffer. */
    void multiDrawElementsIndirect(team.visceral.organellium.impl.render.indirect.GlobalChunkGeometryBuffer buffer, GlIndexType indexType);

    /** Indirect draw of a subset of commands, for batching.
     * @param buffer the global command buffer
     * @param indexType index format
     * @param firstCommand index of first command to draw
     * @param commandCount number of commands to draw (max) */
    void multiDrawElementsIndirect(team.visceral.organellium.impl.render.indirect.GlobalChunkGeometryBuffer buffer, GlIndexType indexType, int firstCommand, int commandCount);

    void endTessellating();

    void flush();

    @Override
    default void close() {
        this.flush();
    }
}
