package net.vulkanmod.render.chunk.buffer;

import net.vulkanmod.render.pipeline.RenderPipeline;
import net.vulkanmod.render.chunk.ChunkArea;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.build.UploadBuffer;
import net.vulkanmod.render.chunk.util.StaticQueue;
import net.vulkanmod.render.culling.DepthOcclusion;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.IndirectBuffer;
import net.vulkanmod.vulkan.shader.Pipeline;
import org.joml.Vector3i;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import team.visceral.organellium.render.bridge.cauce.vk.CauceVkConfig;

import java.nio.ByteBuffer;
import java.util.EnumMap;

import static org.lwjgl.vulkan.VK10.*;

public class DrawBuffers {
    private static final int VERTEX_SIZE = Renderer.getInstance().getPipelineManager().TERRAIN_VERTEX_FORMAT.getVertexSize();
    private static final int INDEX_SIZE = Short.BYTES;
    private static final int INDIRECT_COMMAND_BYTES = 20;
    private static final int SOLID_VERTEX_BUFFER_BYTES = 1_048_576;
    private static final int CUTOUT_VERTEX_BUFFER_BYTES = 1_048_576;
    private static final int CUTOUT_MIPPED_VERTEX_BUFFER_BYTES = 2_097_152;
    private static final int TRANSLUCENT_VERTEX_BUFFER_BYTES = 524_288;

    private final int index;
    private final Vector3i origin;
    private final int minHeight;

    private boolean allocated = false;
    AreaBuffer indexBuffer;
    private final EnumMap<TerrainRenderType, AreaBuffer> vertexBuffers = new EnumMap<>(TerrainRenderType.class);

    // [DELTA] (2026-10-28) Cauce-V C3-lite: listas de comandos indirectos cacheadas por capa.
    private final IndirectCommandCache[] indirectCaches = new IndirectCommandCache[TerrainRenderType.VALUES.length];

    private static long cacheHits;
    private static long cacheMisses;

    static {
        if (team.visceral.organellium.render.bridge.cauce.vk.CauceVkConfig.INDIRECT_CACHE) {
            team.visceral.organellium.render.bridge.cauce.vk.CauceVkStats.register(DrawBuffers::indirectStatsAndReset);
        }
    }

    public DrawBuffers(int index, Vector3i origin, int minHeight) {
        this.index = index;
        this.origin = origin;
        this.minHeight = minHeight;
    }

    public void upload(RenderSection section, UploadBuffer buffer, TerrainRenderType renderType) {
        DrawParameters drawParameters = section.getDrawParameters(renderType);
        int vertexOffset = drawParameters.vertexOffset();
        int firstIndex = -1;

        if (!buffer.indexOnly) {
            AreaBuffer.Segment segment = this.getAreaBufferOrAlloc(renderType).upload(buffer.getVertexBuffer(), vertexOffset, drawParameters);
            vertexOffset = segment.offset / VERTEX_SIZE;

            drawParameters.baseInstance(encodeSectionOffset(section.xOffset(), section.yOffset(), section.zOffset()));
        }

        if (!buffer.autoIndices) {
            if (this.indexBuffer == null)
                this.indexBuffer = new AreaBuffer(AreaBuffer.Usage.INDEX, 131072, INDEX_SIZE);

            AreaBuffer.Segment segment = this.indexBuffer.upload(buffer.getIndexBuffer(), drawParameters.firstIndex(), drawParameters);
            firstIndex = segment.offset / INDEX_SIZE;
        }

        drawParameters.indexCount(buffer.indexCount);
        drawParameters.firstIndex(firstIndex);
        drawParameters.vertexOffset(vertexOffset);

        // [DELTA] (2026-10-28) Cauce-V C2: con el carril encendido el ByteBuffer ya es del worker
        // (lo libera tras el memcpy); liberarlo aqui seria un use-after-free. (x_x)
        if (!UploadManager.INSTANCE.deferring()) {
            buffer.release();
        }
    }

    private AreaBuffer getAreaBufferOrAlloc(TerrainRenderType renderType) {
        this.allocated = true;

        return this.vertexBuffers.computeIfAbsent(
                renderType, renderType1 -> new AreaBuffer(AreaBuffer.Usage.VERTEX, initialVertexBufferElementCount(renderType), VERTEX_SIZE));
    }

    static int initialVertexBufferElementCount(TerrainRenderType renderType) {
        return Math.max(1, (initialVertexBufferBytes(renderType) + VERTEX_SIZE - 1) / VERTEX_SIZE);
    }

    private static int initialVertexBufferBytes(TerrainRenderType renderType) {
        return switch (renderType) {
            case SOLID -> SOLID_VERTEX_BUFFER_BYTES;
            case CUTOUT -> CUTOUT_VERTEX_BUFFER_BYTES;
            case CUTOUT_MIPPED -> CUTOUT_MIPPED_VERTEX_BUFFER_BYTES;
            case TRANSLUCENT, TRIPWIRE -> TRANSLUCENT_VERTEX_BUFFER_BYTES;
        };
    }

    public AreaBuffer getAreaBuffer(TerrainRenderType r) {
        return this.vertexBuffers.get(r);
    }

    private boolean hasRenderType(TerrainRenderType r) {
        return this.vertexBuffers.containsKey(r);
    }

    private int encodeSectionOffset(int xOffset, int yOffset, int zOffset) {
        final int xOffset1 = (xOffset & 127);
        final int zOffset1 = (zOffset & 127);
        final int yOffset1 = (yOffset - this.minHeight & 127);
        return yOffset1 << 16 | zOffset1 << 8 | xOffset1;
    }

    public static final float POS_OFFSET = Renderer.getInstance().getPipelineManager().TERRAIN_VERTEX_FORMAT == CustomVertexFormat.COMPRESSED_TERRAIN ? 4.0f : 0.0f;

    private void updateChunkAreaOrigin(VkCommandBuffer commandBuffer, Pipeline pipeline, double camX, double camY, double camZ, MemoryStack stack) {
        float xOffset = (float) ((this.origin.x) + POS_OFFSET - camX);
        float yOffset = (float) ((this.origin.y) + POS_OFFSET - camY);
        float zOffset = (float) ((this.origin.z) + POS_OFFSET - camZ);

        ByteBuffer byteBuffer = stack.malloc(12);

        byteBuffer.putFloat(0, xOffset);
        byteBuffer.putFloat(4, yOffset);
        byteBuffer.putFloat(8, zOffset);

        vkCmdPushConstants(commandBuffer, pipeline.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, byteBuffer);
    }

    public boolean buildDrawBatchesIndirect(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType) {
        return buildDrawBatchesIndirect(indirectBuffer, queue, terrainRenderType, 0L, false, false);
    }

    public boolean buildDrawBatchesIndirect(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType, long fadeNow, boolean fadingOnly) {
        return buildDrawBatchesIndirect(indirectBuffer, queue, terrainRenderType, fadeNow, fadingOnly, true);
    }

    public boolean buildDrawBatchesIndirect(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType, long fadeNow, boolean fadingOnly, boolean occlusion) {

        boolean sawFading = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {

            boolean isTranslucent = terrainRenderType == TerrainRenderType.TRANSLUCENT;
            boolean fadeFilter = fadeNow != 0L;
            boolean occlusionActive = occlusion && DepthOcclusion.active();

            // [DELTA] (2026-10-28) Cauce-V C3-lite: en capas opacas, sin fade y sin oclusion, la
            // lista de comandos SOLO depende de (secciones compiladas, pertenencia a la cola). Se
            // cachea y por frame solo se copia. Con la bandera apagada, cache == null y el camino
            // es el de antes. (^_^)
            IndirectCommandCache cache = CauceVkConfig.INDIRECT_CACHE
                    && !isTranslucent && !fadeFilter && !occlusionActive
                    ? indirectCache(terrainRenderType)
                    : null;

            long geometryVersion = WorldRenderer.getGeometryVersion();
            long graphVersion = WorldRenderer.getGraphVersion();
            int queueSize = queue.size();

            if (cache != null && cache.matches(geometryVersion, graphVersion, queueSize)) {
                if (cache.drawCount <= 0)
                    return false;

                cacheHits++;
                indirectBuffer.recordCopyCmd(cache.view());
                vkCmdDrawIndexedIndirect(Renderer.getCommandBuffer(), indirectBuffer.getId(), indirectBuffer.getOffset(), cache.drawCount, 20);

                return false;
            }

            ByteBuffer byteBuffer;

            if (cache != null) {
                byteBuffer = cache.reserve(queueSize);
            } else {
                byteBuffer = stack.malloc(INDIRECT_COMMAND_BYTES * queue.size());
            }

            long bufferPtr = MemoryUtil.memAddress0(byteBuffer);

            int drawCount = 0;

            final int queueSize1 = queue.size();
            for (int idx = 0; idx < queueSize1; idx++) {

                final RenderSection section = queue.get(isTranslucent ? queueSize1 - 1 - idx : idx);
                final DrawParameters drawParameters = section.getDrawParameters(terrainRenderType);

                if (drawParameters.indexCount() <= 0)
                    continue;

                if (occlusionActive) {
                    boolean hidden = section.occlusionHidden();
                    DepthOcclusion.recordTest(hidden);
                    if (hidden)
                        continue;
                }

                int baseInstance = drawParameters.baseInstance();
                if (fadeFilter) {
                    int fadeAlpha = section.fadeAlpha127(fadeNow);
                    if (fadeAlpha < 127)
                        sawFading = true;
                    if ((fadeAlpha < 127) != fadingOnly)
                        continue;
                    if (fadingOnly)
                        baseInstance |= fadeAlpha << 24;
                }

                long ptr = bufferPtr + (drawCount * 20L);
                MemoryUtil.memPutInt(ptr, drawParameters.indexCount());
                MemoryUtil.memPutInt(ptr + 4, 1);
                MemoryUtil.memPutInt(ptr + 8, drawParameters.firstIndex() == -1 ? 0 : drawParameters.firstIndex());
                MemoryUtil.memPutInt(ptr + 12, drawParameters.vertexOffset());
                MemoryUtil.memPutInt(ptr + 16, baseInstance);

                drawCount++;
            }

            if (cache != null) {
                cache.commit(drawCount, geometryVersion, graphVersion, queueSize);
                cacheMisses++;
            }

            if (drawCount == 0) return sawFading;

            indirectBuffer.recordCopyCmd(cache != null ? cache.view() : byteBuffer.position(0));

            vkCmdDrawIndexedIndirect(Renderer.getCommandBuffer(), indirectBuffer.getId(), indirectBuffer.getOffset(), drawCount, 20);
        }

        return sawFading;
    }

    public boolean buildDrawBatchesDirect(StaticQueue<RenderSection> queue, TerrainRenderType renderType) {
        return buildDrawBatchesDirect(queue, renderType, 0L, false, false);
    }

    public boolean buildDrawBatchesDirect(StaticQueue<RenderSection> queue, TerrainRenderType renderType, long fadeNow, boolean fadingOnly) {
        return buildDrawBatchesDirect(queue, renderType, fadeNow, fadingOnly, true);
    }

    public boolean buildDrawBatchesDirect(StaticQueue<RenderSection> queue, TerrainRenderType renderType, long fadeNow, boolean fadingOnly, boolean occlusion) {
        boolean isTranslucent = renderType == TerrainRenderType.TRANSLUCENT;
        boolean fadeFilter = fadeNow != 0L;
        boolean occlusionActive = occlusion && DepthOcclusion.active();
        VkCommandBuffer commandBuffer = Renderer.getCommandBuffer();

        boolean sawFading = false;

        final int queueSize = queue.size();
        for (int idx = 0; idx < queueSize; idx++) {
            final RenderSection section = queue.get(isTranslucent ? queueSize - 1 - idx : idx);
            final DrawParameters drawParameters = section.getDrawParameters(renderType);

            if (drawParameters.indexCount() <= 0)
                continue;

            if (occlusionActive) {
                boolean hidden = section.occlusionHidden();
                net.vulkanmod.render.culling.DepthOcclusion.recordTest(hidden);
                if (hidden)
                    continue;
            }

            int baseInstance = drawParameters.baseInstance();
            if (fadeFilter) {
                int fadeAlpha = section.fadeAlpha127(fadeNow);
                if (fadeAlpha < 127)
                    sawFading = true;
                if ((fadeAlpha < 127) != fadingOnly)
                    continue;
                if (fadingOnly)
                    baseInstance |= fadeAlpha << 24;
            }

            final int firstIndex = drawParameters.firstIndex() == -1 ? 0 : drawParameters.firstIndex();
            vkCmdDrawIndexed(commandBuffer, drawParameters.indexCount(), 1, firstIndex, drawParameters.vertexOffset(), baseInstance);
        }

        return sawFading;
    }

    // buffers must already be bound via bindBuffers; used by the shadow pass
    public void drawSingleSection(RenderSection section, TerrainRenderType renderType) {
        final DrawParameters drawParameters = section.getDrawParameters(renderType);
        if (drawParameters.indexCount() <= 0)
            return;
        final int firstIndex = drawParameters.firstIndex() == -1 ? 0 : drawParameters.firstIndex();
        vkCmdDrawIndexed(Renderer.getCommandBuffer(), drawParameters.indexCount(), 1, firstIndex,
                drawParameters.vertexOffset(), drawParameters.baseInstance());
    }

    public void bindBuffers(VkCommandBuffer commandBuffer, RenderPipeline renderPipeline, TerrainRenderType terrainRenderType, double camX, double camY, double camZ) {
        Pipeline pipeline = (Pipeline) renderPipeline;

        try (MemoryStack stack = MemoryStack.stackPush()) {
            var vertexBuffer = getAreaBuffer(terrainRenderType);
            nvkCmdBindVertexBuffers(commandBuffer, 0, 1, stack.npointer(vertexBuffer.getId()), stack.npointer(0));
            updateChunkAreaOrigin(commandBuffer, pipeline, camX, camY, camZ, stack);
        }

        if (terrainRenderType == TerrainRenderType.TRANSLUCENT) {
            vkCmdBindIndexBuffer(commandBuffer, this.indexBuffer.getId(), 0, VK_INDEX_TYPE_UINT16);
        }

    }

    public void releaseBuffers() {
        if (!this.allocated)
            return;

        this.vertexBuffers.values().forEach(AreaBuffer::freeBuffer);
        this.vertexBuffers.clear();

        if (this.indexBuffer != null)
            this.indexBuffer.freeBuffer();
        this.indexBuffer = null;

        for (IndirectCommandCache cache : this.indirectCaches) {
            if (cache != null) {
                cache.free();
            }
        }

        this.allocated = false;
    }

    public boolean isAllocated() {
        return !this.vertexBuffers.isEmpty();
    }

    public EnumMap<TerrainRenderType, AreaBuffer> getVertexBuffers() {
        return vertexBuffers;
    }

    public AreaBuffer getIndexBuffer() {
        return indexBuffer;
    }

    private static String indirectStatsAndReset() {
        long hits = cacheHits;
        long misses = cacheMisses;
        long total = hits + misses;

        String line = String.format("[indirect] cache aciertos=%d fallos=%d acierto=%.1f%%",
                hits, misses, total == 0 ? 0.0d : (hits * 100.0d) / total);

        cacheHits = 0L;
        cacheMisses = 0L;

        return line;
    }

    private IndirectCommandCache indirectCache(TerrainRenderType terrainRenderType) {
        IndirectCommandCache cache = this.indirectCaches[terrainRenderType.ordinal()];

        if (cache == null) {
            cache = new IndirectCommandCache();
            this.indirectCaches[terrainRenderType.ordinal()] = cache;
        }

        return cache;
    }

    /**
     * C3-lite: lista de {@code VkDrawIndexedIndirectCommand} ya construida para esta area y capa.
     * Vive mientras la version de geometria y la del grafo no cambien.
     */
    private static final class IndirectCommandCache {
        private ByteBuffer bytes;
        private ByteBuffer view;
        private int drawCount = -1;
        private long geometryVersion = Long.MIN_VALUE;
        private long graphVersion = Long.MIN_VALUE;
        private int queueSize = -1;

        ByteBuffer reserve(int queueSize) {
            int needed = Math.max(1, queueSize) * INDIRECT_COMMAND_BYTES;

            if (this.bytes == null || this.bytes.capacity() < needed) {
                if (this.bytes != null) {
                    MemoryUtil.memFree(this.bytes);
                }

                this.bytes = MemoryUtil.memAlloc(needed);
                this.view = this.bytes.duplicate();
            }

            this.view.clear();

            return this.bytes;
        }

        ByteBuffer view() {
            this.view.clear();
            this.view.limit(this.drawCount * INDIRECT_COMMAND_BYTES);
            return this.view;
        }

        void commit(int drawCount, long geometryVersion, long graphVersion, int queueSize) {
            this.drawCount = drawCount;
            this.geometryVersion = geometryVersion;
            this.graphVersion = graphVersion;
            this.queueSize = queueSize;
        }

        boolean matches(long geometryVersion, long graphVersion, int queueSize) {
            return this.drawCount >= 0
                    && this.geometryVersion == geometryVersion
                    && this.graphVersion == graphVersion
                    && this.queueSize == queueSize;
        }

        void free() {
            if (this.bytes != null) {
                MemoryUtil.memFree(this.bytes);
                this.bytes = null;
                this.view = null;
            }

            this.drawCount = -1;
            this.geometryVersion = Long.MIN_VALUE;
            this.graphVersion = Long.MIN_VALUE;
            this.queueSize = -1;
        }
    }

    public static class DrawParameters {
        // [DELTA] (2026-10-29) F3/F4: los cuatro enteros YA NO viven aqui, viven en la tabla de
        // secciones de su area (memoria contigua, 32 B por seccion y tipo). Este objeto pasa a ser
        // una VISTA: el slot es funcion de la posicion, asi que reconstruir la seccion escribe en el
        // mismo sitio y no hay nada que liberar. El respaldo existe solo por si se pide antes del
        // bind (no deberia pasar en dibujo) y para no dejar campos sin inicializar. (^-^)
        private SectionTable table;
        private int slot = -1;
        private int type = -1;

        private int fallbackIndexCount = 0;
        private int fallbackFirstIndex = -1;
        private int fallbackVertexOffset = -1;
        private int fallbackBaseInstance;

        public DrawParameters() {}

        // [DELTA] (2026-10-29) publico: lo llama RenderSection, que vive en otro paquete. (o_o)
        public void bind(SectionTable table, int slot, int type) {
            this.table = table;
            this.slot = slot;
            this.type = type;
        }

        private boolean bound() {
            return this.table != null && this.slot >= 0 && this.type >= 0;
        }

        public int indexCount() {
            return bound() ? this.table.getIndexCount(this.slot, this.type) : this.fallbackIndexCount;
        }

        public void indexCount(int value) {
            if (bound()) this.table.setIndexCount(this.slot, this.type, value);
            else this.fallbackIndexCount = value;
        }

        public int firstIndex() {
            return bound() ? this.table.getFirstIndex(this.slot, this.type) : this.fallbackFirstIndex;
        }

        public void firstIndex(int value) {
            if (bound()) this.table.setFirstIndex(this.slot, this.type, value);
            else this.fallbackFirstIndex = value;
        }

        public int vertexOffset() {
            return bound() ? this.table.getVertexOffset(this.slot, this.type) : this.fallbackVertexOffset;
        }

        public void vertexOffset(int value) {
            if (bound()) this.table.setVertexOffset(this.slot, this.type, value);
            else this.fallbackVertexOffset = value;
        }

        public int baseInstance() {
            return bound() ? this.table.getBaseInstance(this.slot, this.type) : this.fallbackBaseInstance;
        }

        public void baseInstance(int value) {
            if (bound()) this.table.setBaseInstance(this.slot, this.type, value);
            else this.fallbackBaseInstance = value;
        }

        public void reset(ChunkArea chunkArea, TerrainRenderType r) {
            AreaBuffer areaBuffer = chunkArea.getDrawBuffers().getAreaBuffer(r);
            if (areaBuffer != null && this.vertexOffset() != -1) {
                areaBuffer.setSegmentFree(this.vertexOffset());
            }

            AreaBuffer indexBuffer = chunkArea.getDrawBuffers().getIndexBuffer();
            if (indexBuffer != null && this.firstIndex() != -1) {
                indexBuffer.setSegmentFree(this.firstIndex());
            }

            this.indexCount(0);
            this.firstIndex(-1);
            this.vertexOffset(-1);

            // [DELTA] (2026-10-28) Cauce-V C3-lite: los parametros de dibujo cambiaron; las listas
            // indirectas cacheadas dejan de valer (misma moneda que un upload). (o_o)
            net.vulkanmod.render.chunk.WorldRenderer.bumpGeometryVersion();
        }
    }

}
