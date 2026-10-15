// [DELTA] Organellium (2026-08-28) - Module: neoforge
// [PENDIENTE] ADR 0014 (U2/U3): cerebro portable SIN CABLEAR - ver AGENTS.md > COMPONENTES SIN CABLEAR
package team.visceral.organellium.render.indirect;

import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.render.gl.arena.GlBufferArena;
import team.visceral.organellium.render.gl.arena.staging.StagingBuffer;
import team.visceral.organellium.render.gl.buffer.GlBuffer;
import team.visceral.organellium.render.gl.buffer.GlBufferUsage;
import team.visceral.organellium.render.gl.buffer.GlMutableBuffer;
import team.visceral.organellium.render.gl.device.CommandList;
import team.visceral.organellium.render.chunk.SharedQuadIndexBuffer;
import team.visceral.organellium.render.chunk.terrain.TerrainRenderPass;
import team.visceral.organellium.render.chunk.vertex.format.ChunkVertexType;

import java.util.ArrayList;
import java.util.List;

/**
 * Global vertex/index storage shared by all {@link team.visceral.organellium.render.chunk.region.RenderRegion}s
 * when indirect draw is enabled.
 *
 * <p>Instead of allocating one {@link GlBufferArena} per region, this class manages a single pair of arenas for the
 * entire visible world. This allows the renderer to issue a single {@code glMultiDrawElementsIndirect} call per terrain
 * pass, using one global VAO that binds the global vertex buffer and either the shared quad index buffer (opaque/cutout)
 * or the global translucent index buffer.</p>
 */
// Almacena vértices/índices de todos los chunks en arenas GL compartidas para
// permitir un único glMultiDrawElementsIndirect por pass. Las arenas crecen
// solas (realloc); notifyResize() avisa a las secciones para que re-lean offsets.
// Los comandos indirectos se acumulan en CPU y se suben en bloque; la lógica de
// comandos (layout 20B, addCommand, reset, overflow) vive en IndirectCommandBuffer
// (helper puro, decisión B2) para poder testearse sin dispositivo GL.
public class GlobalChunkGeometryBuffer {
    private final GlBufferArena vertexArena;
    private final GlBufferArena indexArena;
    private final SharedQuadIndexBuffer sharedIndexBuffer;
    private final GlMutableBuffer indirectBuffer;

    private final List<Runnable> resizeListeners = new ArrayList<>();

    private final IndirectCommandBuffer commandBuffer;

    public GlobalChunkGeometryBuffer(CommandList commandList, StagingBuffer stagingBuffer, ChunkVertexType vertexType) {
        int stride = vertexType.getVertexFormat().getStride();

        int vertexElements = IndirectDrawConfig.globalVertexBufferSize() / stride;
        int indexElements = IndirectDrawConfig.globalIndexBufferSize() / 4;

        this.vertexArena = new GlBufferArena(commandList, vertexElements, stride, stagingBuffer);
        this.indexArena = new GlBufferArena(commandList, indexElements, 4, stagingBuffer);
        this.sharedIndexBuffer = new SharedQuadIndexBuffer(commandList, SharedQuadIndexBuffer.IndexType.INTEGER);

        this.commandBuffer = new IndirectCommandBuffer(IndirectDrawConfig.initialCommandBufferCapacity());
        this.indirectBuffer = commandList.createMutableBuffer();
        commandList.allocateStorage(this.indirectBuffer, (long) this.commandBuffer.capacity() * IndirectCommandBuffer.COMMAND_STRIDE, GlBufferUsage.DYNAMIC_DRAW);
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
        return this.commandBuffer.pointer();
    }

    public int getCommandCount() {
        return this.commandBuffer.count();
    }

    public int getCommandCapacity() {
        return this.commandBuffer.capacity();
    }

    public void resetCommands() {
        this.commandBuffer.reset();
    }

    /**
     * Appends one {@code DrawElementsIndirectCommand} record to the CPU-side command buffer.
     *
     * <p>Semantics (see {@link IndirectCommandBuffer}): {@code firstIndex} is an INDEX COUNT,
     * not a byte offset (B12: callers must pass the byte offset divided by 4), and
     * {@code baseInstance} is decoded in the shader via {@code gl_BaseInstanceARB} (B11).</p>
     *
     * @throws IllegalStateException if the command buffer is full
     */
    public void addCommand(int count, int firstIndex, int baseVertex, int baseInstance) {
        this.commandBuffer.addCommand(count, firstIndex, baseVertex, baseInstance);
    }

    public GlBuffer getIndexBufferForPass(TerrainRenderPass pass) {
        return pass.isSorted() ? this.indexArena.getBufferObject() : this.sharedIndexBuffer.getBufferObject();
    }

    public void uploadCommands(CommandList commandList) {
        if (this.commandBuffer.isEmpty()) {
            return;
        }

        commandList.uploadData(this.indirectBuffer, MemoryUtil.memByteBuffer(this.commandBuffer.pointer(), this.commandBuffer.count() * IndirectCommandBuffer.COMMAND_STRIDE), GlBufferUsage.DYNAMIC_DRAW);
    }

    public GlMutableBuffer getIndirectBuffer() {
        return this.indirectBuffer;
    }

    public void delete(CommandList commandList) {
        this.vertexArena.delete(commandList);
        this.indexArena.delete(commandList);
        this.sharedIndexBuffer.delete(commandList);
        commandList.deleteBuffer(this.indirectBuffer);
        this.commandBuffer.free();
    }
}
