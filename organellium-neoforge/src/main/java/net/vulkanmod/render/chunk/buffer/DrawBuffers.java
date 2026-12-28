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
import team.visceral.organellium.render.sonda.FasesFrame;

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
            // [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): el indice del translucido va a UN buffer
            // compartido global (INDEX + STORAGE) para que el draw pueda ser uno solo para todas
            // las areas, igual que el vertex buffer compartido de los opacos. El STORAGE sigue
            // siendo necesario: es donde `TranslucentSortGpu` escribe el orden. (o_-)
            AreaBuffer indices = renderType == TerrainRenderType.TRANSLUCENT
                    ? sharedIndexOrAlloc() : localIndexBuffer();
            AreaBuffer.Segment segment = indices.upload(buffer.getIndexBuffer(), drawParameters.firstIndex, drawParameters);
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

    // [DELTA] TAMIZ T3 (2026-12-21): VERTEX BUFFER COMPARTIDO POR TIPO (1 draw por pase). Antes cada
    // area tenia su propio AreaBuffer y habia que atar uno distinto por area (30+ binds/frame en
    // vista 20). Ahora los opacos (SOLID/CUTOUT/CUTOUT_MIPPED/TRIPWIRE) van a UN buffer estatico por
    // tipo, asi que el `vertexOffset` de cada seccion es global y un solo draw puede recorrer todas.
    // El TRANSLUCENT sigue por area: su vertex buffer lleva STORAGE y el sort lee de ahi por area. (o_-)
    private static final EnumMap<TerrainRenderType, AreaBuffer> SHARED_VERTEX = new EnumMap<>(TerrainRenderType.class);
    /** [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): indice global compartido (INDEX + STORAGE) del translucido. (o_-) */
    private static AreaBuffer SHARED_INDEX;
    /**
     * [DELTA] TAMIZ ARENA (2026-12-26): minimo virtual de los buffers compartidos. El tope de
     * `initialBytes*8` dejaba CUTOUT_MIPPED en 256 MB y a vista 12 pedia 304 MB -> el mesher GPU
     * se DESACTIVABA y las secciones seguian por CPU. Virtual no es memoria atada: solo direcciones.
     * (o_-)
     */
    private static final int SHARED_VIRTUAL_MIN_MB = 1024;

    private AreaBuffer getAreaBufferOrAlloc(TerrainRenderType renderType) {
        this.allocated = true;

        // [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): TODOS los tipos usan vertex buffer compartido
        // (el translucido con STORAGE para que el sort lea las posiciones). Un solo buffer por
        // tipo => el draw del translucido tambien puede ser uno solo. (o_-)
        AreaBuffer shared = sharedVertexOrAlloc(renderType);
        this.vertexBuffers.putIfAbsent(renderType, shared);
        return shared;
    }

    private static AreaBuffer sharedVertexOrAlloc(TerrainRenderType renderType) {
        AreaBuffer shared = SHARED_VERTEX.get(renderType);

        if (shared == null) {
            int bytes = sharedInitialVertexBufferBytes(renderType);
            int elements = Math.max(1, (bytes + VERTEX_SIZE - 1) / VERTEX_SIZE);
            // [DELTA] (2026-10-29) G3: el buffer de VERTICES del translucido lleva STORAGE porque
            // el kernel del sort lee de ahi las posiciones de los 4 vertices de cada quad. (o_-)
            // [DELTA] TAMIZ T5-FIX (2026-12-25): SOLO el translucido lee su vertex buffer como
            // SSBO (el sort). Los opacos no: el index buffer universal de quads llega para
            // cualquier seccion sin leer vertices en compute. (o_-)
            int extraUsage = renderType == TerrainRenderType.TRANSLUCENT
                    ? VK_BUFFER_USAGE_STORAGE_BUFFER_BIT : 0;
            shared = new AreaBuffer(AreaBuffer.Usage.VERTEX, elements, VERTEX_SIZE, extraUsage,
                    SHARED_VIRTUAL_MIN_MB);
            SHARED_VERTEX.put(renderType, shared);
        }

        return shared;
    }

    private static int sharedInitialVertexBufferBytes(TerrainRenderType renderType) {
        return switch (renderType) {
            case SOLID -> 8 * 1024 * 1024;
            case CUTOUT -> 8 * 1024 * 1024;
            case CUTOUT_MIPPED -> 32 * 1024 * 1024;
            case TRANSLUCENT -> 8 * 1024 * 1024;
            case TRIPWIRE -> 2 * 1024 * 1024;
        };
    }

    /** [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): indice global compartido (crea si falta). (o_-) */
    private static AreaBuffer sharedIndexOrAlloc() {
        if (SHARED_INDEX == null) {
            SHARED_INDEX = new AreaBuffer(AreaBuffer.Usage.INDEX, 1 << 20, INDEX_SIZE,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, SHARED_VIRTUAL_MIN_MB);
        }

        return SHARED_INDEX;
    }

    private AreaBuffer localIndexBuffer() {
        if (this.indexBuffer == null) {
            this.indexBuffer = new AreaBuffer(AreaBuffer.Usage.INDEX, 131072, INDEX_SIZE,
                    VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
        }

        return this.indexBuffer;
    }

    /** Vertex buffer compartido de un tipo (todos, incluido TRANSLUCENT). (o_-) */
    public static AreaBuffer sharedVertex(TerrainRenderType renderType) {
        return SHARED_VERTEX.get(renderType);
    }

    /** Suelta los buffers compartidos (fin de mundo / recarga). (o_-) */
    public static void releaseSharedBuffers() {
        for (AreaBuffer buffer : SHARED_VERTEX.values()) {
            buffer.freeBuffer();
        }

        SHARED_VERTEX.clear();

        if (SHARED_INDEX != null) {
            SHARED_INDEX.freeBuffer();
            SHARED_INDEX = null; // (o_-)
        }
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

    // [DELTA] TAMIZ T3 (2026-12-21): `baseInstance` pasa de "posicion dentro del area" a INDICE DE
    // SECCION ABSOLUTO modulo 256 (8 bits/eje = 4096 bloques). Con el vertex buffer compartido, la
    // seccion ya no pertenece a un area fija en el shader: su posicion global se reconstruye con
    // modulo 4096 desde la camara modulo 4096 que viaja en ChunkOffset. (o_-)
    /**
     * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): aparta en el vertex buffer compartido del tipo el
     * hueco de una seccion mallada en GPU y deja su `DrawParameters` listo (vertices, instancia,
     * `indexCount = quads*6`, indices secuenciales). Devuelve el offset en BYTES del segmento para
     * que `MesherGpu` copie ahi la salida del compute; -1 si no hay arena. (o_-)
     */
    public static long reservarSegmentoGpu(RenderSection section, TerrainRenderType renderType,
                                          int vertexBytes, int indexCount) {
        ChunkArea area = section.getChunkArea();
        if (area == null) {
            return -1L;
        }
        DrawBuffers drawBuffers = area.getDrawBuffers();
        AreaBuffer shared = sharedVertexOrAlloc(renderType);
        drawBuffers.allocated = true;
        drawBuffers.vertexBuffers.putIfAbsent(renderType, shared);
        DrawParameters params = section.getDrawParameters(renderType);
        if (params.vertexOffset != -1) {
            // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): liberar DIFERIDO como `AreaBuffer.upload`.
            // Con `setSegmentFree` directo el hueco podia reasignarse en el mismo frame a otra
            // seccion mientras un frame en vuelo aun dibujaba el anterior (agujeros aleatorios). (x_x)
            net.vulkanmod.vulkan.memory.MemoryManager.getInstance().addToFreeSegment(shared, params.vertexOffset);
        }
        AreaBuffer.Segment segment = shared.reservarSinSubir(vertexBytes, params);
        params.vertexOffset = segment.offset / VERTEX_SIZE;
        params.baseInstance = encodeSectionOffset(section.xOffset(), section.yOffset(), section.zOffset());
        params.indexCount = indexCount;
        params.firstIndex = -1;
        return segment.offset;
    }

    /**
     * [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): una seccion TRANSLUCENT mallada en GPU necesita su
     * tramo de indices en `SHARED_INDEX` (el draw translucido ata ese buffer, no el universal de
     * quads; un firstIndex -1 leeria indices ajenos). Sube el patron secuencial de quads relativo
     * a `vertexOffset` y deja `firstIndex` valido. Devuelve el firstIndex o -1. (o_-)
     */
    public static int reservarIndicesTranslucidoGpu(RenderSection section, int quads) {
        ChunkArea area = section.getChunkArea();
        if (area == null || quads <= 0) {
            return -1;
        }
        AreaBuffer indices = sharedIndexOrAlloc();
        DrawBuffers drawBuffers = area.getDrawBuffers();
        drawBuffers.allocated = true;
        DrawParameters params = section.getDrawParameters(TerrainRenderType.TRANSLUCENT);
        if (params.firstIndex != -1) {
            net.vulkanmod.vulkan.memory.MemoryManager.getInstance()
                    .addToFreeSegment(indices, params.firstIndex);
        }
        int n = quads * 6;
        ByteBuffer buf = org.lwjgl.system.MemoryUtil.memAlloc(n * Short.BYTES);
        java.nio.ShortBuffer sb = buf.asShortBuffer();
        for (int q = 0; q < quads; q++) {
            int i = q * 4;
            int pi = q * 6;
            sb.put(pi, (short) i);
            sb.put(pi + 1, (short) (i + 1));
            sb.put(pi + 2, (short) (i + 2));
            sb.put(pi + 3, (short) i);
            sb.put(pi + 4, (short) (i + 2));
            sb.put(pi + 5, (short) (i + 3));
        }
        AreaBuffer.Segment segment = indices.upload(buf, -1, params);
        params.firstIndex = segment.offset / INDEX_SIZE;
        return params.firstIndex;
    }

    private static int encodeSectionOffset(int xOffset, int yOffset, int zOffset) {
        final int xSec = (xOffset >> 4) & 255;
        final int zSec = (zOffset >> 4) & 255;
        final int ySec = (yOffset >> 4) & 255;
        return ySec << 16 | zSec << 8 | xSec;
    }

    public static final float POS_OFFSET = Renderer.getInstance().getPipelineManager().TERRAIN_VERTEX_FORMAT == CustomVertexFormat.COMPRESSED_TERRAIN ? 4.0f : 0.0f;

    /** Camara en [0, 4096): el mismo modulo que aplica el shader a la seccion. (o_-) */
    private static float camMod(double cam) {
        double m = cam - 4096.0 * Math.floor(cam / 4096.0);
        return (float) m;
    }

    /** Push de ChunkOffset = camara modulo 4096 (un solo push para todo el pase con VB compartido). (o_-) */
    static void pushChunkCamera(VkCommandBuffer commandBuffer, Pipeline pipeline, double camX, double camY, double camZ, MemoryStack stack) {
        ByteBuffer byteBuffer = stack.malloc(12);

        byteBuffer.putFloat(0, camMod(camX));
        byteBuffer.putFloat(4, camMod(camY));
        byteBuffer.putFloat(8, camMod(camZ));

        vkCmdPushConstants(commandBuffer, pipeline.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, byteBuffer);
    }

    /**
     * [DELTA] TAMIZ T3 (2026-12-21): ata el vertex buffer COMPARTIDO del tipo y empuja la camara
     * modulo 4096. Una vez por pase: despues los draws indirectos de todas las areas comparten atado.
     * Devuelve false si no hay buffer compartido (nada que dibujar / translucido). (o_-)
     */
    public static boolean bindSharedVertex(VkCommandBuffer commandBuffer, RenderPipeline renderPipeline,
                                           TerrainRenderType terrainRenderType, double camX, double camY, double camZ) {
        AreaBuffer vertexBuffer = sharedVertex(terrainRenderType);

        if (vertexBuffer == null) {
            return false;
        }

        Pipeline pipeline = (Pipeline) renderPipeline;

        if (terrainRenderType == TerrainRenderType.TRANSLUCENT) {
            if (SHARED_INDEX == null) {
                return false;
            }
            vkCmdBindIndexBuffer(commandBuffer, SHARED_INDEX.getId(), 0, VK_INDEX_TYPE_UINT16);
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            nvkCmdBindVertexBuffers(commandBuffer, 0, 1, stack.npointer(vertexBuffer.getId()), stack.npointer(0));
            pushChunkCamera(commandBuffer, pipeline, camX, camY, camZ, stack);
        }

        return true;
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

        // [DELTA] LUMINA PERF (2026-12-21): el camino de tabla se graba en LOTE desde
        // WorldRenderer.renderLoteTabla (una barrera host->compute, todos los dispatches, una
        // barrera compute->indirect y despues los draws por area). Aqui queda solo el camino CPU
        // (lista indirecta) y tableDraw distingue el pase para la sonda de DrawStats. (o_-)
        // `tableDraw` es tambien la senal de PASE: el principal lo pide a true y el de sombras entra
        // por la sobrecarga de 3 argumentos con false. Con eso la sonda sabe a quien apuntar. (o_o)
        final int pass = tableDraw
                ? net.vulkanmod.render.profiling.DrawStats.MAIN
                : net.vulkanmod.render.profiling.DrawStats.SHADOW;

        long statsStart = net.vulkanmod.render.profiling.DrawStats.begin();
        net.vulkanmod.render.profiling.DrawStats.commandsPass(pass);

        // [DELTA] LUMINA PERF (2026-12-21): la lista de CPU solo se mide en el PASE PRINCIPAL
        // (`tableDraw=true`; las sombras entran con false y no son `terreno`). (o_-)
        final long tLista = tableDraw ? FasesFrame.tDet() : 0L;
        try {
            try {
                return buildDrawBatchesInternal(indirectBuffer, queue, terrainRenderType, fadeNow, fadingOnly, occlusion);
            } finally {
                if (tLista != 0L) {
                    FasesFrame.sumaDet(FasesFrame.D_LISTA, tLista);
                    FasesFrame.cuentaDet(FasesFrame.C_LISTAS);
                }
            }
        } finally {
            net.vulkanmod.render.profiling.DrawStats.end(statsStart, pass);
        }
    }

    private boolean buildDrawBatchesInternal(IndirectBuffer indirectBuffer, StaticQueue<RenderSection> queue, TerrainRenderType terrainRenderType, long fadeNow, boolean fadingOnly, boolean occlusion) {

        boolean sawFading = false;

        try (MemoryStack stack = MemoryStack.stackPush()) {

            boolean isTranslucent = terrainRenderType == TerrainRenderType.TRANSLUCENT;
            boolean fadeFilter = fadeNow != 0L;
            // [DELTA] CULLING 2.0 F3 (2026-12-20): la oclusion CPU solo decide con Hi-Z fresco
            // (<=1 frame); el readback de anillo es mas viejo => no se oculta nada por CPU. El cull
            // GPU usa la piramide del frame. (o_-)
            boolean occlusionActive = occlusion && DepthOcclusion.active()
                    && (net.vulkanmod.render.culling.CullFlags.CPU_OCCLUSION
                    || !net.vulkanmod.render.culling.CullFlags.HIZ_PER_FRAME
                    || net.vulkanmod.render.culling.VisibilityState.hizFresh(1));

            // [DELTA] (2026-10-28) Cauce-V C3-lite: en capas opacas, sin fade y sin oclusion, la
            // lista de comandos SOLO depende de (secciones compiladas, pertenencia a la cola). Se
            // cachea y por frame solo se copia. Con la bandera apagada, cache == null y el camino
            // es el de antes. (^_^)
            // [DELTA] (2026-10-29) Y con el cull de computo encendido la cache queda fuera: la cache
            // reusa los comandos SIN volver a construir las cajas, y el cull necesita una caja por
            // comando en el mismo indice. Las dos cosas juntas serian una caja por otro comando. (x_x)
            // [DELTA] CULLING 2.0 F3 (2026-12-20): la oclusion ya NO anula la cache de comandos:
            // la clave es (geometria, grafo, cola) y la oclusion es un paso APARTE sobre la lista
            // cacheada (CPU), igual que el cull de computo es un paso aparte. (o_-)
            IndirectCommandCache cache = CauceVkConfig.INDIRECT_CACHE
                    && !team.visceral.organellium.render.chunk.TableCull.ENABLED
                    && !isTranslucent && !fadeFilter
                    ? indirectCache(terrainRenderType)
                    : null;

            long geometryVersion = WorldRenderer.getGeometryVersion();
            long graphVersion = WorldRenderer.getGraphVersion();
            int queueSize = queue.size();

            if (cache != null && cache.matches(geometryVersion, graphVersion, queueSize)) {
                if (cache.drawCount <= 0)
                    return false;

                int visibles = cache.drawCount;
                if (occlusionActive) {
                    visibles = cache.aplicarOclusion();
                    if (visibles <= 0)
                        return false;
                }
                cacheHits++;
                net.vulkanmod.render.culling.CullProbe.cache(true);
                net.vulkanmod.render.culling.CullProbe.comando(1, visibles);
                net.vulkanmod.render.profiling.DrawStats.addCommands(visibles);
                indirectBuffer.recordCopyCmd(occlusionActive ? cache.viewFiltrada() : cache.view());
                vkCmdDrawIndexedIndirect(Renderer.getCommandBuffer(), indirectBuffer.getId(), indirectBuffer.getOffset(), visibles, 20);

                return false;
            }

            ByteBuffer byteBuffer;

            if (cache != null) {
                byteBuffer = cache.reserve(queueSize);
            } else {
                byteBuffer = stack.malloc(INDIRECT_COMMAND_BYTES * queue.size());
            }

            long bufferPtr = MemoryUtil.memAddress0(byteBuffer);
            // [DELTA] CULLING 2.0 F3: la cache recuerda QUE seccion emitio cada comando para poder
            // aplicar la oclusion encima sin reconstruir comandos. (o_-)
            RenderSection[] cacheSections = cache != null ? cache.sections(queueSize) : null;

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

                if (occlusionActive && cache == null) {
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

                if (cacheSections != null) {
                    cacheSections[drawCount] = section;
                }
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
                net.vulkanmod.render.culling.CullProbe.cache(false);
            }

            net.vulkanmod.render.culling.CullProbe.comando(1, drawCount);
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
        // [DELTA] LUMINA PERF (2026-12-21): la lista directa (sin indirect) tambien es `lista` de CPU. (o_-)
        final long tLista = FasesFrame.tDet();
        boolean isTranslucent = renderType == TerrainRenderType.TRANSLUCENT;
        boolean fadeFilter = fadeNow != 0L;
        boolean occlusionActive = occlusion && DepthOcclusion.active()
                && (net.vulkanmod.render.culling.CullFlags.CPU_OCCLUSION
                || !net.vulkanmod.render.culling.CullFlags.HIZ_PER_FRAME
                || net.vulkanmod.render.culling.VisibilityState.hizFresh(1));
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

        FasesFrame.sumaDet(FasesFrame.D_LISTA, tLista);
        FasesFrame.cuentaDet(FasesFrame.C_LISTAS);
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
            pushChunkCamera(commandBuffer, pipeline, camX, camY, camZ, stack);
        }

        if (terrainRenderType == TerrainRenderType.TRANSLUCENT && SHARED_INDEX != null) {
            vkCmdBindIndexBuffer(commandBuffer, SHARED_INDEX.getId(), 0, VK_INDEX_TYPE_UINT16);
        }

    }

    public void releaseBuffers() {
        if (!this.allocated)
            return;

        for (AreaBuffer buffer : this.vertexBuffers.values()) {
            if (!SHARED_VERTEX.containsValue(buffer)) {
                buffer.freeBuffer();
            }
        }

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

    /** [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): indice del tipo (compartido para TRANSLUCENT). (o_-) */
    public AreaBuffer getIndexBuffer(TerrainRenderType renderType) {
        return renderType == TerrainRenderType.TRANSLUCENT ? SHARED_INDEX : indexBuffer;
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
        private RenderSection[] sections;
        private ByteBuffer filteredBytes;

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

        RenderSection[] sections(int queueSize) {
            if (this.sections == null || this.sections.length < queueSize) {
                this.sections = new RenderSection[Math.max(1, queueSize)];
            }
            return this.sections;
        }

        ByteBuffer viewFiltrada() {
            this.filteredBytes.clear();
            this.filteredBytes.limit(this.filteredLimit);
            return this.filteredBytes;
        }

        int filteredLimit;

        /** Paso de oclusion sobre la lista cacheada: conserva el orden y cuenta como el bucle. (o_-) */
        int aplicarOclusion() {
            if (this.filteredBytes == null || this.filteredBytes.capacity() < this.bytes.capacity()) {
                this.filteredBytes = MemoryUtil.memAlloc(Math.max(INDIRECT_COMMAND_BYTES, this.bytes.capacity()));
            }
            this.filteredBytes.clear();
            int visibles = 0;
            for (int i = 0; i < this.drawCount; i++) {
                RenderSection section = this.sections[i];
                boolean hidden = section == null || section.occlusionHidden();
                DepthOcclusion.recordTest(hidden);
                if (hidden) {
                    continue;
                }
                int src = i * INDIRECT_COMMAND_BYTES;
                for (int b = 0; b < INDIRECT_COMMAND_BYTES; b++) {
                    this.filteredBytes.put(visibles * INDIRECT_COMMAND_BYTES + b, this.bytes.get(src + b));
                }
                visibles++;
            }
            this.filteredLimit = visibles * INDIRECT_COMMAND_BYTES;
            return visibles;
        }

        void commit(int drawCount, long geometryVersion, long graphVersion, int queueSize) {
            this.drawCount = drawCount;
            this.filteredLimit = 0;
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
            if (this.filteredBytes != null) {
                MemoryUtil.memFree(this.filteredBytes);
                this.filteredBytes = null;
            }
            this.sections = null;
            this.filteredLimit = 0;
            this.drawCount = -1;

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

            // [DELTA] TAMIZ T3 (2026-12-21): el area pudo soltar su mapa al reposicionarse (el
            // buffer compartido NO se libera); el segmento de esta seccion sigue en el compartido y
            // hay que devolverlo o el hueco se pierde para siempre. (o_-)
            if (areaBuffer == null) {
                areaBuffer = DrawBuffers.sharedVertex(r);
            }

            if (areaBuffer != null && this.vertexOffset != -1) {
                areaBuffer.setSegmentFree(this.vertexOffset);
            }

            AreaBuffer indexBuffer = chunkArea.getDrawBuffers().getIndexBuffer(r);
            if (indexBuffer != null && this.firstIndex != -1) {
                indexBuffer.setSegmentFree(this.firstIndex);
            }

            this.indexCount = 0;
            this.firstIndex = -1;
            this.vertexOffset = -1;

            // [DELTA] CULLING 2.0 F2 (2026-12-20): el bump se hace UNA vez por seccion (en
            // RenderSection.reset o en TaskDispatcher.doSectionUpdate), no por tipo. (o_-)
        }
    }

}
