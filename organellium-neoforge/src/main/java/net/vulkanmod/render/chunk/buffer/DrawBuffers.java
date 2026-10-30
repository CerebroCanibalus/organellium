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

    // [DELTA] (2026-10-29) F4-B: el area duenya de la tabla que el cull de computo lee. (o_o)
    private ChunkArea chunkArea;

    public void setChunkArea(ChunkArea chunkArea) {
        this.chunkArea = chunkArea;
    }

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
        int vertexOffset = drawParameters.vertexOffset;
        int firstIndex = -1;

        if (!buffer.indexOnly) {
            AreaBuffer.Segment segment = this.getAreaBufferOrAlloc(renderType).upload(buffer.getVertexBuffer(), vertexOffset, drawParameters);
            vertexOffset = segment.offset / VERTEX_SIZE;

            drawParameters.baseInstance = encodeSectionOffset(section.xOffset(), section.yOffset(), section.zOffset());
        }

        if (!buffer.autoIndices) {
            if (this.indexBuffer == null)
                // [DELTA] (2026-10-29) G3: STORAGE ademas de INDEX. Este index buffer es DONDE se
                // escribe el orden del translucido, y quien lo escribe es un compute. Sin la bandera
                // el kernel no puede enlazarlo como SSBO y el sort se quedaria en la CPU. (o_o)
                this.indexBuffer = new AreaBuffer(AreaBuffer.Usage.INDEX, 131072, INDEX_SIZE,
                        VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);

            AreaBuffer.Segment segment = this.indexBuffer.upload(buffer.getIndexBuffer(), drawParameters.firstIndex, drawParameters);
            firstIndex = segment.offset / INDEX_SIZE;
        }

        drawParameters.indexCount = buffer.indexCount;
        drawParameters.firstIndex = firstIndex;
        drawParameters.vertexOffset = vertexOffset;

        // [DELTA] (2026-10-28) Cauce-V C2: con el carril encendido el ByteBuffer ya es del worker
        // (lo libera tras el memcpy); liberarlo aqui seria un use-after-free. (x_x)
        if (!UploadManager.INSTANCE.deferring()) {
            buffer.release();
        }
    }

    private AreaBuffer getAreaBufferOrAlloc(TerrainRenderType renderType) {
        this.allocated = true;

        // [DELTA] (2026-10-29) G3: el buffer de VERTICES del translucido lleva STORAGE porque el
        // kernel del sort lee de ahi las posiciones de los 4 vertices de cada quad (de ahi sale el
        // centro y la distancia). Es el UNICO tipo al que se le pide: en SOLID/CUTOUT nadie lo lee
        // desde compute, y cambiar su uso declarado seria pagar planificacion por nada. (o_o)
        final int extraUsage = renderType == TerrainRenderType.TRANSLUCENT
                ? VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                : 0;

        return this.vertexBuffers.computeIfAbsent(
                renderType, renderType1 -> new AreaBuffer(AreaBuffer.Usage.VERTEX, initialVertexBufferElementCount(renderType), VERTEX_SIZE, extraUsage));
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

    /**
     * [DELTA] (2026-10-29) EL PASE DE SOMBRAS entra por aqui: {@code tableDraw = false}, porque el
     * cull de F4-B usa el MVP de la CAMARA y en el pase de sombras manda el de la LUZ. Medido: con el
     * camino de tabla activo aqui tambien, el cliente se colgo ("Client did not reach barrier") —
     * en ese punto los buffers de vertices del terreno no estan atados como en el pase principal. (x_x)
     */
    public boolean buildDrawBatchesIndirect(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType) {
        return buildDrawBatchesIndirect(indirectBuffer, queue, terrainRenderType, 0L, false, false, false);
    }

    public boolean buildDrawBatchesIndirect(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType, long fadeNow, boolean fadingOnly) {
        return buildDrawBatchesIndirect(indirectBuffer, queue, terrainRenderType, fadeNow, fadingOnly, true, true);
    }

    public boolean buildDrawBatchesIndirect(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType, long fadeNow, boolean fadingOnly, boolean occlusion) {
        return buildDrawBatchesIndirect(indirectBuffer, queue, terrainRenderType, fadeNow, fadingOnly, occlusion, true);
    }

    public boolean buildDrawBatchesIndirect(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType, long fadeNow, boolean fadingOnly, boolean occlusion, boolean tableDraw) {

        // [DELTA] (2026-10-29) F4-B PRIMERO Y FUERA DE LA MEDICION. El camino de la tabla es justo lo
        // que sustituye al bucle, asi que su coste no puede entrar en el numero del bucle: la sonda
        // mide LO QUE B BORRA y nada mas. Asi, brazo apagado = coste del bucle; brazo encendido = ~0
        // (solo queda el translucido y las sombras, que siguen siendo de CPU a proposito). (o_o)
        if (tableDraw && terrainRenderType != TerrainRenderType.TRANSLUCENT && fadeNow == 0L
                && this.chunkArea != null) {
            long tableStart = net.vulkanmod.render.profiling.DrawStats.beginTable();
            boolean drewByTable = false;

            try {
                drewByTable = team.visceral.organellium.render.chunk.TableDraw.draw(
                        Renderer.getCommandBuffer(), this.chunkArea, terrainRenderType);
            } finally {
                net.vulkanmod.render.profiling.DrawStats.endTable(tableStart, drewByTable);
            }

            // Solo si la tabla YA dejo el draw grabado. Si no pudo, se sigue abajo por el bucle de
            // siempre: es la promesa que este diseno hace y hay que cumplirla en el codigo, no en el
            // comentario. (x_x)
            if (drewByTable) {
                return false;
            }
        }

        // `tableDraw` es tambien la senal de PASE: el principal lo pide a true y el de sombras entra
        // por la sobrecarga de 3 argumentos con false. Con eso la sonda sabe a quien apuntar. (o_o)
        final int pass = tableDraw
                ? net.vulkanmod.render.profiling.DrawStats.MAIN
                : net.vulkanmod.render.profiling.DrawStats.SHADOW;

        long statsStart = net.vulkanmod.render.profiling.DrawStats.begin();
        net.vulkanmod.render.profiling.DrawStats.commandsPass(pass);

        try {
            return buildDrawBatchesInternal(indirectBuffer, queue, terrainRenderType, fadeNow, fadingOnly, occlusion);
        } finally {
            net.vulkanmod.render.profiling.DrawStats.end(statsStart, pass);
        }
    }

    private boolean buildDrawBatchesInternal(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType, long fadeNow, boolean fadingOnly, boolean occlusion) {

        boolean sawFading = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {

            boolean isTranslucent = terrainRenderType == TerrainRenderType.TRANSLUCENT;
            boolean fadeFilter = fadeNow != 0L;
            boolean occlusionActive = occlusion && DepthOcclusion.active();

            // [DELTA] (2026-10-28) Cauce-V C3-lite: en capas opacas, sin fade y sin oclusion, la
            // lista de comandos SOLO depende de (secciones compiladas, pertenencia a la cola). Se
            // cachea y por frame solo se copia. Con la bandera apagada, cache == null y el camino
            // es el de antes. (^_^)
            // [DELTA] (2026-10-29) Y con el cull de computo encendido la cache queda fuera: la cache
            // reusa los comandos SIN volver a construir las cajas, y el cull necesita una caja por
            // comando en el mismo indice. Las dos cosas juntas serian una caja por otro comando. (x_x)
            IndirectCommandCache cache = CauceVkConfig.INDIRECT_CACHE
                    && !team.visceral.organellium.render.chunk.TableCull.ENABLED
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
                net.vulkanmod.render.profiling.DrawStats.addCommands(cache.drawCount);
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

            // [DELTA] (2026-10-29) F4-A: una caja de 32 B por comando, en el MISMO orden. Se toma la
            // camara UNA vez, y es la del shader (CameraWorldPos), no otra "casi igual". (o_o)
            ByteBuffer aabbBuffer = team.visceral.organellium.render.chunk.TableCull.ENABLED
                    ? stack.malloc(32 * Math.max(queue.size(), 1))
                    : null;
            if (aabbBuffer != null) {
                team.visceral.organellium.render.chunk.TableCull.captureViewProj();
            }

            final float camX = aabbBuffer != null ? team.visceral.organellium.render.chunk.TableCull.cameraX() : 0.0f;
            final float camY = aabbBuffer != null ? team.visceral.organellium.render.chunk.TableCull.cameraY() : 0.0f;
            final float camZ = aabbBuffer != null ? team.visceral.organellium.render.chunk.TableCull.cameraZ() : 0.0f;

            int drawCount = 0;

            final int queueSize1 = queue.size();
            for (int idx = 0; idx < queueSize1; idx++) {

                final RenderSection section = queue.get(isTranslucent ? queueSize1 - 1 - idx : idx);
                final DrawParameters drawParameters = section.getDrawParameters(terrainRenderType);

                if (drawParameters.indexCount <= 0)
                    continue;

                if (occlusionActive) {
                    boolean hidden = section.occlusionHidden();
                    DepthOcclusion.recordTest(hidden);
                    if (hidden)
                        continue;
                }

                int baseInstance = drawParameters.baseInstance;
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
                MemoryUtil.memPutInt(ptr, drawParameters.indexCount);
                MemoryUtil.memPutInt(ptr + 4, 1);
                MemoryUtil.memPutInt(ptr + 8, drawParameters.firstIndex == -1 ? 0 : drawParameters.firstIndex);
                MemoryUtil.memPutInt(ptr + 12, drawParameters.vertexOffset);
                MemoryUtil.memPutInt(ptr + 16, baseInstance);

                drawCount++;

                // [DELTA] (2026-10-29) F4-A: la caja comparte indice con el comando. El comando es
                // `drawCount-1`; si esto se desalinea, el cull apaga una seccion que si se ve. (x_x)
                if (aabbBuffer != null) {
                    team.visceral.organellium.render.chunk.TableCull.writeAabb(aabbBuffer, section.xOffset, section.yOffset, section.zOffset, camX, camY, camZ);
                }
            }

            if (cache != null) {
                cache.commit(drawCount, geometryVersion, graphVersion, queueSize);
                cacheMisses++;
            }

            if (drawCount == 0) return sawFading;

            net.vulkanmod.render.profiling.DrawStats.addCommands(drawCount);
            indirectBuffer.recordCopyCmd(cache != null ? cache.view() : byteBuffer.position(0));

            // [DELTA] (2026-10-29) F4-A: el cull de computo va DESPUES de que los comandos esten
            // subidos (los lee) y ANTES del draw (los modifica). Si no cabe o el pipeline falla, no
            // toca nada y el draw es el de siempre: el fallo no puede romper el frame. (o_o)
            if (aabbBuffer != null) {
                aabbBuffer.flip();

                long aabbOffset = team.visceral.organellium.render.chunk.TableCull.upload(aabbBuffer);

                if (aabbOffset >= 0) {
                    team.visceral.organellium.render.chunk.TableCull.dispatch(
                            Renderer.getCommandBuffer(), aabbOffset, indirectBuffer,
                            indirectBuffer.getOffset(), drawCount);
                }
            }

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

            if (drawParameters.indexCount <= 0)
                continue;

            if (occlusionActive) {
                boolean hidden = section.occlusionHidden();
                net.vulkanmod.render.culling.DepthOcclusion.recordTest(hidden);
                if (hidden)
                    continue;
            }

            int baseInstance = drawParameters.baseInstance;
            if (fadeFilter) {
                int fadeAlpha = section.fadeAlpha127(fadeNow);
                if (fadeAlpha < 127)
                    sawFading = true;
                if ((fadeAlpha < 127) != fadingOnly)
                    continue;
                if (fadingOnly)
                    baseInstance |= fadeAlpha << 24;
            }

            final int firstIndex = drawParameters.firstIndex == -1 ? 0 : drawParameters.firstIndex;
            vkCmdDrawIndexed(commandBuffer, drawParameters.indexCount, 1, firstIndex, drawParameters.vertexOffset, baseInstance);
        }

        return sawFading;
    }

    // buffers must already be bound via bindBuffers; used by the shadow pass
    public void drawSingleSection(RenderSection section, TerrainRenderType renderType) {
        final DrawParameters drawParameters = section.getDrawParameters(renderType);
        if (drawParameters.indexCount <= 0)
            return;
        final int firstIndex = drawParameters.firstIndex == -1 ? 0 : drawParameters.firstIndex;
        vkCmdDrawIndexed(Renderer.getCommandBuffer(), drawParameters.indexCount, 1, firstIndex,
                drawParameters.vertexOffset, drawParameters.baseInstance);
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
        int indexCount = 0;
        int firstIndex = -1;
        int vertexOffset = -1;
        int baseInstance;

        public DrawParameters() {}

        // [DELTA] (2026-10-29) Lectura PUBLICA para el espejo de F3/F4 (RenderSection publica estos
        // valores en la SectionTable). Son getters puros: la ESCRITURA sigue siendo exclusiva de
        // esta clase, que es la unica que conoce los segmentos del arena. (o_o)
        public int indexCount() {
            return this.indexCount;
        }

        public int firstIndex() {
            return this.firstIndex;
        }

        public int vertexOffset() {
            return this.vertexOffset;
        }

        public int baseInstance() {
            return this.baseInstance;
        }

        // [DELTA] (2026-10-29) LA UNICA TRADUCCION a comando. Son los MISMOS valores que escribe
        // `buildDrawBatchesIndirect` en el buffer indirecto de CPU (medido, no deducido): instancia
        // siempre 1, y un `firstIndex` de -1 se dibuja como 0. Vive aqui, junto a los campos, para
        // que el espejo de la tabla y el camino de CPU no puedan desviarse el uno del otro. (o_o)
        public int commandInstanceCount() {
            return 1;
        }

        public int commandFirstIndex() {
            return this.firstIndex == -1 ? 0 : this.firstIndex;
        }

        public int commandVertexOffset() {
            return this.vertexOffset == -1 ? 0 : this.vertexOffset;
        }

        public int commandFirstInstance() {
            return this.baseInstance;
        }

        public void reset(ChunkArea chunkArea, TerrainRenderType r) {
            AreaBuffer areaBuffer = chunkArea.getDrawBuffers().getAreaBuffer(r);
            if (areaBuffer != null && this.vertexOffset != -1) {
                areaBuffer.setSegmentFree(this.vertexOffset);
            }

            AreaBuffer indexBuffer = chunkArea.getDrawBuffers().getIndexBuffer();
            if (indexBuffer != null && this.firstIndex != -1) {
                indexBuffer.setSegmentFree(this.firstIndex);
            }

            this.indexCount = 0;
            this.firstIndex = -1;
            this.vertexOffset = -1;

            // [DELTA] (2026-10-28) Cauce-V C3-lite: los parametros de dibujo cambiaron; las listas
            // indirectas cacheadas dejan de valer (misma moneda que un upload). (o_o)
            net.vulkanmod.render.chunk.WorldRenderer.bumpGeometryVersion();
        }
    }

}
