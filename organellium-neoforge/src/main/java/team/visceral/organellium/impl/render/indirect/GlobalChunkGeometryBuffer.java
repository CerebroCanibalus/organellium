package team.visceral.organellium.impl.render.indirect;

import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.impl.gl.arena.GlBufferArena;
import team.visceral.organellium.impl.gl.arena.staging.StagingBuffer;
import team.visceral.organellium.impl.gl.buffer.GlBuffer;
import team.visceral.organellium.impl.gl.buffer.GlBufferUsage;
import team.visceral.organellium.impl.gl.buffer.GlMutableBuffer;
import team.visceral.organellium.impl.gl.device.CommandList;
import team.visceral.organellium.impl.render.chunk.SharedQuadIndexBuffer;
import team.visceral.organellium.impl.render.chunk.terrain.TerrainRenderPass;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkVertexType;

import java.util.ArrayList;
import java.util.List;

/**
 * Global vertex/index storage shared by all {@link team.visceral.organellium.impl.render.chunk.region.RenderRegion}s
 * when indirect draw is enabled.
 *
 * <p>Instead of allocating one {@link GlBufferArena} per region, this class manages a single pair of arenas for the
 * entire visible world. This allows the renderer to issue a single {@code glMultiDrawElementsIndirect} call per terrain
 * pass, using one global VAO that binds the global vertex buffer and either the shared quad index buffer (opaque/cutout)
 * or the global translucent index buffer.</p>
 */
public class GlobalChunkGeometryBuffer {
    private final GlBufferArena vertexArena;
    private final GlBufferArena indexArena;
    private final SharedQuadIndexBuffer sharedIndexBuffer;
    private final GlMutableBuffer indirectBuffer;

    private final List<Runnable> resizeListeners = new ArrayList<>();

    private final long pCommandBuffer;
    private final int commandCapacity;
    private int commandCount;

    public GlobalChunkGeometryBuffer(CommandList commandList, StagingBuffer stagingBuffer, ChunkVertexType vertexType) {
        int stride = vertexType.getVertexFormat().getStride();

        int vertexElements = IndirectDrawConfig.globalVertexBufferSize() / stride;
        int indexElements = IndirectDrawConfig.globalIndexBufferSize() / 4;

        this.vertexArena = new GlBufferArena(commandList, vertexElements, stride, stagingBuffer);
        this.indexArena = new GlBufferArena(commandList, indexElements, 4, stagingBuffer);
        this.sharedIndexBuffer = new SharedQuadIndexBuffer(commandList, SharedQuadIndexBuffer.IndexType.INTEGER);

        this.commandCapacity = IndirectDrawConfig.initialCommandBufferCapacity();
        this.pCommandBuffer = MemoryUtil.nmemAlignedAlloc(32, (long) this.commandCapacity * 20L);
        MemoryUtil.memSet(this.pCommandBuffer, 0x0, (long) this.commandCapacity * 20L);
        this.indirectBuffer = commandList.createMutableBuffer();
        commandList.allocateStorage(this.indirectBuffer, (long) this.commandCapacity * 20L, GlBufferUsage.DYNAMIC_DRAW);
    }

    public GlBufferArena getVertexArena() {
        return this.vertexArena;
    }

    public GlBufferArena getIndexArena() {
        return this.indexArena;
    }

    public SharedQuadIndexBuffer getSharedIndexBuffer() {
        return this.sharedIndexBuffer;
    }

    public GlBuffer getVertexBuffer() {
        return this.vertexArena.getBufferObject();
    }

    public GlBuffer getIndexBuffer() {
        return this.indexArena.getBufferObject();
    }

    public void addResizeListener(Runnable listener) {
        this.resizeListeners.add(listener);
    }

    public void removeResizeListener(Runnable listener) {
        this.resizeListeners.remove(listener);
    }

    /**
     * Must be called after {@link GlBufferArena#upload} reports that the backing buffer changed, so that all
     * section render data can re-read the (possibly new) segment offsets.
     */
    public void notifyResize() {
        for (var listener : this.resizeListeners) {
            listener.run();
        }
    }

    public long getCommandBufferPointer() {
        return this.pCommandBuffer;
    }

    public int getCommandCount() {
        return this.commandCount;
    }

    public int getCommandCapacity() {
        return this.commandCapacity;
    }

    public void resetCommands() {
        this.commandCount = 0;
    }

    public void addCommand(int count, int firstIndex, int baseVertex, int baseInstance) {
        if (this.commandCount >= this.commandCapacity) {
            throw new IllegalStateException("Indirect command buffer overflow (capacity=" + this.commandCapacity + ")");
        }

        long p = this.pCommandBuffer + (this.commandCount * 20L);
        MemoryUtil.memPutInt(p + 0, count);
        MemoryUtil.memPutInt(p + 4, 1);
        MemoryUtil.memPutInt(p + 8, firstIndex);
        MemoryUtil.memPutInt(p + 12, baseVertex);
        MemoryUtil.memPutInt(p + 16, baseInstance);

        this.commandCount++;
    }

    public GlBuffer getIndexBufferForPass(TerrainRenderPass pass) {
        return pass.isSorted() ? this.indexArena.getBufferObject() : this.sharedIndexBuffer.getBufferObject();
    }

    public void uploadCommands(CommandList commandList) {
        if (this.commandCount == 0) {
            return;
        }

        commandList.uploadData(this.indirectBuffer, MemoryUtil.memByteBuffer(this.pCommandBuffer, this.commandCount * 20), GlBufferUsage.DYNAMIC_DRAW);
    }

    public GlMutableBuffer getIndirectBuffer() {
        return this.indirectBuffer;
    }

    public void delete(CommandList commandList) {
        this.vertexArena.delete(commandList);
        this.indexArena.delete(commandList);
        this.sharedIndexBuffer.delete(commandList);
        commandList.deleteBuffer(this.indirectBuffer);
        MemoryUtil.nmemAlignedFree(this.pCommandBuffer);
    }
}
