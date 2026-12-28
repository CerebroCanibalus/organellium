package net.vulkanmod.render.vertex;

import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.world.level.block.state.BlockState;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.material.MaterialRegistry;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.shader.PipelineManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

public class TerrainBufferBuilder {
    private static final Logger LOGGER = Initializer.LOGGER;
    private static final MemoryUtil.MemoryAllocator ALLOCATOR = MemoryUtil.getAllocator(false);

    private int capacity;
    protected long bufferPtr;
    protected int nextElementByte;
    private int vertexCount;

    private int renderedBufferCount;
    private int renderedBufferPointer;

    private final VertexFormat format;

    private boolean building;

    private final QuadSorter quadSorter = new QuadSorter();

    private boolean needsSorting;
    private boolean indexOnly;

    protected VertexBuilder vertexBuilder;

    private final int materialSlotOffset;
    private final boolean v16;
    private int currentMaterialId;
    private float currentMidU;
    private float currentMidV;
    
    private static final PipelineManager pipelineManager = Renderer.getInstance().getPipelineManager();

    public TerrainBufferBuilder(int size) {
        this.bufferPtr = ALLOCATOR.malloc(size);
        this.capacity = size;

        this.format = pipelineManager.TERRAIN_VERTEX_FORMAT;
        this.v16 = this.format == CustomVertexFormat.COMPRESSED_TERRAIN16;
        this.vertexBuilder = this.format == CustomVertexFormat.COMPRESSED_TERRAIN
                ? new VertexBuilder.CompressedVertexBuilder()
                : (this.v16 ? new VertexBuilder.CompressedVertex16Builder()
                : new VertexBuilder.DefaultVertexBuilder());
        this.materialSlotOffset = this.format == CustomVertexFormat.COMPRESSED_TERRAIN ? 16 : -1;
    }

    public void ensureCapacity() {
        this.ensureCapacity(this.format.getVertexSize() * 4);
    }

    private void ensureCapacity(int size) {
        if (this.nextElementByte + size > this.capacity) {
            int capacity = this.capacity;
            int newSize = (capacity + size) * 2;
            this.resize(newSize);
        }
    }

    private void resize(int i) {
        this.bufferPtr = ALLOCATOR.realloc(this.bufferPtr, i);
        LOGGER.debug("Needed to grow BufferBuilder buffer: Old size {} bytes, new size {} bytes.", this.capacity, i);
        if (this.bufferPtr == 0L) {
            throw new OutOfMemoryError("Failed to resize buffer from " + this.capacity + " bytes to " + i + " bytes");
        } else {
            this.capacity = i;
        }
    }

    public void setupQuadSorting(float x, float y, float z) {
        this.quadSorter.setQuadSortOrigin(x, y, z);
        this.needsSorting = true;
    }

    public QuadSorter.SortState getSortState() {
        return this.quadSorter.getSortState();
    }

    public void restoreSortState(QuadSorter.SortState sortState) {
        this.vertexCount = sortState.vertexCount;
        this.nextElementByte = this.renderedBufferPointer;

        this.quadSorter.restoreSortState(sortState);

        this.indexOnly = true;
    }

    public void setIndexOnly() {
        this.indexOnly = true;
    }

    public void begin() {
        if (this.building) {
            throw new IllegalStateException("Already building!");
        } else {
            this.building = true;
        }
    }

    public void setupQuadSortingPoints() {
        this.quadSorter.setupQuadSortingPoints(this.bufferPtr + this.renderedBufferPointer, this.vertexCount, this.format);
    }

    public boolean isCurrentBatchEmpty() {
        return this.vertexCount == 0;
    }

    @Nullable
    public RenderedBuffer end() {
        this.ensureDrawing();
        if (this.isCurrentBatchEmpty()) {
            this.reset();
            return null;
        } else {
            RenderedBuffer renderedBuffer = this.storeRenderedBuffer();
            this.reset();
            return renderedBuffer;
        }
    }

    private void ensureDrawing() {
        if (!this.building) {
            throw new IllegalStateException("Not building!");
        }
    }

    private RenderedBuffer storeRenderedBuffer() {
        int indexCount = this.vertexCount / 4 * 6;
        int vertexBufferSize = !this.indexOnly ? this.vertexCount * this.format.getVertexSize() : 0;
        VertexFormat.IndexType indexType = VertexFormat.IndexType.least(indexCount);

        boolean sequentialIndexing;
        int size;

        if (this.needsSorting) {
            int indexBufferSize = indexCount * indexType.bytes;
            this.ensureCapacity(indexBufferSize);

            this.quadSorter.putSortedQuadIndices(this, indexType);

            sequentialIndexing = false;
            this.nextElementByte += indexBufferSize;
            size = vertexBufferSize + indexBufferSize;
        } else {
            sequentialIndexing = true;
            size = vertexBufferSize;
        }

        int ptr = this.renderedBufferPointer;
        this.renderedBufferPointer += size;
        ++this.renderedBufferCount;

        DrawState drawState = new DrawState(this.format.getVertexSize(), this.vertexCount, indexCount, indexType, this.indexOnly, sequentialIndexing);
        return new RenderedBuffer(ptr, drawState);
    }

    public void reset() {
        this.building = false;
        this.vertexCount = 0;

        this.indexOnly = false;
        this.needsSorting = false;
    }

    void releaseRenderedBuffer() {
        if (this.renderedBufferCount > 0 && --this.renderedBufferCount == 0) {
            this.clear();
        }

    }

    public void clear() {
        if (this.renderedBufferCount > 0) {
            LOGGER.warn("Clearing BufferBuilder with unused batches");
        }

        this.discard();
    }

    public void close() {
        if (this.bufferPtr != 0L) {
            ALLOCATOR.free(this.bufferPtr);
            this.bufferPtr = 0L;
        }

        this.capacity = 0;
        this.discard();
        this.building = false;
    }

    public void discard() {
        this.renderedBufferCount = 0;
        this.renderedBufferPointer = 0;
        this.nextElementByte = 0;
    }

    public boolean building() {
        return this.building;
    }

    public void endVertex() {
        this.nextElementByte += this.v16 ? 16 : this.vertexBuilder.getStride();
        ++this.vertexCount;
    }

    public void vertex(float x, float y, float z, int color, float u, float v, int light, int packedNormal) {
        final long ptr = this.bufferPtr + this.nextElementByte;

        if (this.v16) {
            // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): un solo pack de 16 B con todo el vertice
            // (posicion 1/128, luz/ola nibbles, RGB565, UV0 12b, mid 10b, material y greedy off).
            // Los quad greedy (`GreedySeccion`) no se aplican a este formato aun. (o_-)
            int block = (light >>> 4) & 0xF;
            int sky = (light >>> 20) & 0xF;
            int wave = light & 0xF;
            int height = (light >>> 16) & 0xF;
            team.visceral.organellium.render.chunk.Vertice16.packTo(ptr, x, y, z, block, sky,
                    wave, height, color, u, v, this.currentMidU, this.currentMidV,
                    this.currentMaterialId, false, 1, 1);
            this.endVertex();

            return;
        }

        this.vertexBuilder.vertex(ptr, x, y, z, color, u, v, light, packedNormal);
        if (this.materialSlotOffset >= 0) {
            int midU = Math.round(this.currentMidU * 4095.0f);
            int midV = Math.round(this.currentMidV * 4095.0f);
            midU = midU < 0 ? 0 : (midU > 4095 ? 4095 : midU);
            midV = midV < 0 ? 0 : (midV > 4095 ? 4095 : midV);
            int packed = ((this.currentMaterialId & 0xFF) << 24) | (midV << 12) | midU;
            MemoryUtil.memPutInt(ptr + this.materialSlotOffset, packed);
        }
        this.endVertex();
    }

    public void setBlockAttributes(BlockState blockState) {
        this.currentMaterialId = MaterialRegistry.materialId(blockState);
    }

    /**
     * [DELTA] FASE A TAMIZ (2026-12-24): pasada GREEDY sobre la capa ya emitida (solo formato
     * comprimido, solo capas opacas: sin orden de translucido ni sorting pendiente). Funde quads
     * coplanares identicos y deja la marca de repeticion en UV2; la nodo-imposicion en el
     * shader (terrain.vsh/fsh) repite la textura. Flag OFF por defecto. (o_-)
     */
    public void aplicarGreedy() {
        if (!net.vulkanmod.render.chunk.build.GreedySeccion.ACTIVO) {
            return;
        }
        if (this.needsSorting || this.indexOnly || this.vertexCount < 8) {
            return;
        }
        if (this.v16) {
            // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): misma pasada greedy sobre los 4 uints del
            // formato de 16 B (misma politica; el greedy de 20 B no se aplica a este buffer). (o_-)
            if (this.vertexBuilder.getStride() != net.vulkanmod.render.chunk.build.GreedySeccion16.VERTS) {
                return;
            }
            this.vertexCount = net.vulkanmod.render.chunk.build.GreedySeccion16
                    .reescribir(this.bufferPtr, this.vertexCount);
            this.nextElementByte = this.vertexCount
                    * net.vulkanmod.render.chunk.build.GreedySeccion16.VERTS;
            return;
        }
        if (this.vertexBuilder.getStride() != net.vulkanmod.render.chunk.build.GreedySeccion.VERTS) {
            return;
        }
        this.vertexCount = net.vulkanmod.render.chunk.build.GreedySeccion
                .reescribir(this.bufferPtr, this.vertexCount);
        this.nextElementByte = this.vertexCount
                * net.vulkanmod.render.chunk.build.GreedySeccion.VERTS;
    }

    public void setQuadMidUV(float u, float v) {
        this.currentMidU = u;
        this.currentMidV = v;
    }

    public long getPtr() {
        return this.bufferPtr + this.nextElementByte;
    }

    public int getVertexCount() {
        return vertexCount;
    }

    public class RenderedBuffer {
        private final int pointer;
        private final DrawState drawState;
        private boolean released;

        RenderedBuffer(int pointer, DrawState drawState) {
            this.pointer = pointer;
            this.drawState = drawState;
        }

        public ByteBuffer vertexBuffer() {
            int start = this.pointer + this.drawState.vertexBufferStart();
            int end = this.pointer + this.drawState.vertexBufferEnd();
            return MemoryUtil.memByteBuffer(TerrainBufferBuilder.this.bufferPtr + start, end - start);
        }

        public ByteBuffer indexBuffer() {
            int start = this.pointer + this.drawState.indexBufferStart();
            int end = this.pointer + this.drawState.indexBufferEnd();
            return MemoryUtil.memByteBuffer(TerrainBufferBuilder.this.bufferPtr + start, end - start);
        }

        public DrawState drawState() {
            return this.drawState;
        }

        public boolean isEmpty() {
            return this.drawState.vertexCount == 0;
        }

        public void release() {
            if (this.released) {
                throw new IllegalStateException("Buffer has already been released!");
            } else {
                TerrainBufferBuilder.this.releaseRenderedBuffer();
                this.released = true;
            }
        }
    }

    public record DrawState(int vertexSize, int vertexCount, int indexCount, VertexFormat.IndexType indexType,
                            boolean indexOnly, boolean sequentialIndex) {

        public int vertexBufferSize() {
            return this.vertexCount * this.vertexSize;
        }

        public int vertexBufferStart() {
            return 0;
        }

        public int vertexBufferEnd() {
            return this.vertexBufferSize();
        }

        public int indexBufferStart() {
            return this.indexOnly ? 0 : this.vertexBufferEnd();
        }

        public int indexBufferEnd() {
            return this.indexBufferStart() + this.indexBufferSize();
        }

        private int indexBufferSize() {
            return this.sequentialIndex ? 0 : this.indexCount * this.indexType.bytes;
        }

        public int bufferSize() {
            return this.indexBufferEnd();
        }

        public int vertexCount() {
            return this.vertexCount;
        }

        public int indexCount() {
            return this.indexCount;
        }

        public VertexFormat.IndexType indexType() {
            return this.indexType;
        }

        public boolean indexOnly() {
            return this.indexOnly;
        }

        public boolean sequentialIndex() {
            return this.sequentialIndex;
        }
    }
}
