package team.visceral.organellium.impl.gl.device;

import team.visceral.organellium.impl.gl.tessellation.GlIndexType;

public interface DrawCommandList extends AutoCloseable {
    void multiDrawElementsBaseVertex(MultiDrawBatch batch, GlIndexType indexType);

    void multiDrawElementsIndirect(team.visceral.organellium.impl.render.indirect.GlobalChunkGeometryBuffer buffer, GlIndexType indexType);

    void endTessellating();

    void flush();

    @Override
    default void close() {
        this.flush();
    }
}
