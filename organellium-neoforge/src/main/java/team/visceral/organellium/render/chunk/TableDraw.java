// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.HiZPyramid;
import net.vulkanmod.render.chunk.ChunkArea;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.joml.Matrix4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.vkCmdDrawIndexedIndirectCount;

/**
 * F4-B: el dibujo del terreno SIN bucle de CPU.
 *
 * <p>La CPU deja de recorrer la cola de secciones y de escribir un comando por cada una. En su lugar:
 * la tabla del area ya esta en VRAM (y su registro es un {@code VkDrawIndexedIndirectCommand}), un
 * kernel de computo comprueba el frustum de cada registro y escribe los comandos visibles en una
 * lista compacta con un contador atomico, y el draw lee ESE contador con
 * {@code vkCmdDrawIndexedIndirectCount}. El numero de comandos ya no lo sabe la CPU: lo decide la
 * GPU.</p>
 *
 * <p><b>Solo SOLID y CUTOUT.</b> La lista de salida queda en orden de SLOT. Para opacos da igual
 * (z-buffer); el translucido necesita atras-&gt;delante y hoy lo ordena la cola de CPU, asi que ese
 * tipo, y cualquier frame con fade en curso, siguen por el camino de CPU intacto.</p>
 *
 * <p><b>Si algo falla, no se dibuja nada por aqui</b>: {@link #draw} devuelve false y el llamante sigue
 * con el camino de siempre. Un fallo del cull no puede dejar el terreno sin dibujar.</p>
 */
public final class TableDraw {

    /**
     * F4-B: dibujar leyendo la tabla y el contador de la GPU.
     *
     * <p>[DELTA] (2026-10-29) <b>APAGADO POR DEFECTO</b>, y el motivo es medido, no precaucion:
     * encendido, el terreno OPACO desaparece en cuanto el mundo se asienta y solo queda el agua
     * translucida (que va por el camino de CPU). Dos capturas de la MISMA escena y la MISMA camara,
     * 15 s despues de terminar de cargar: con la tabla encendida el PNG pesa <b>1,2 MB</b> (velo azul,
     * solo agua); con la tabla apagada pesa <b>3,7 MB</b> (mundo completo). El disparador es el fade:
     * este camino solo entra con {@code fadeNow == 0}, o sea cuando los chunks dejan de desvanecerse,
     * y por eso el sintoma aparece "unos segundos despues de cargar". El fallo es silencioso: la
     * sonda publica {@code fallos=0 desbordes=0} y el draw se graba con el contador que diga la GPU.
     * Hasta que se mida CUANTOS comandos emite el kernel en estado asentado, el camino bueno es el
     * de la CPU. (x_x)</p>
     */
    // [DELTA] CULLING 2.0 F3 (2026-12-20): la bandera por tipo esta arreglada en
    // RenderSection.publishGeometry (antes borraba el opaco) => camino de tabla encendido por
    // defecto; kill-switch `organellium.render.table.draw=false` o `organellium.cull.gpu=false`. (o_-)
    public static final boolean ENABLED = net.vulkanmod.render.culling.CullFlags.GPU_CULL
            && team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                    "organellium.render.table.draw", true);

    /**
     * [DELTA] TAMIZ SOMBRAS (2026-12-25): sombras opacas por la tabla global + cull compute + un
     * draw indirecto por (cascada, tipo). Kill-switch `-Dorganellium.render.table.shadows=false`
     * deja el camino CPU de siempre (listas por area). (o_-)
     */
    public static final boolean SOMBRAS = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.render.table.shadows", true);

    /**
     * [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): capa TRANSLUCENT por tabla global + emision
     * ordenada en GPU + un draw indirecto. Kill-switch `-Dorganellium.render.table.translucent=false`
     * deja el camino CPU de siempre. (o_-)
     */
    public static final boolean TRANSLUCIDO = team.visceral.organellium.glue.config.OrganelliumFlags
            .getBoolean("organellium.render.table.translucent", true);

    // [DELTA] (2026-10-29) F5: LAS TRES PUERTAS DEL CULL. Las tres van APAGADAS por defecto y las
    // tres se encienden por separado, porque cada una puede QUITAR geometria y cada una se juzga con
    // su propio numero:
    //
    //  - OCCLUSION: Hi-Z con la piramide del frame anterior. Es la que mas paga (deja de dibujar lo
    //    tapado) y la mas peligrosa (si se equivoca, desaparece un chunk de delante). Por eso va con
    //    margen, con sesgo y con bandera propia.
    //  - LOD: el traspaso fino <-> grueso por distancia. NO abre agujeros por construccion: el fino
    //    solo se tira si el host declara que la malla gruesa cubre la banda, y el radio sale de la
    //    MISMA propiedad que el productor del LOD (`organellium.lod.desde`), no de un numero
    //    inventado aqui. Encenderlo sin la malla gruesa corta el horizonte: es el contrato, y esta
    //    escrito en el plan y en el tooltip del menu.
    //  - CULL_STATS: la sonda. La GPU cuenta lo que tiro cada puerta y el host lo publica 1 vez por
    //    segundo. Una capa sin numero es SIN MEDIR, no "funciona".
    // [DELTA] CULLING 2.0 F3 (2026-12-20): la piramide es por frame y el kernel conserva la
    // regla "desconocido = visible" (sin piramide lista no activa la oclusion). (o_-)
    public static final boolean OCCLUSION = team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
            "organellium.render.table.occlusion", net.vulkanmod.render.culling.CullFlags.GPU_CULL);
    public static final boolean LOD_DISTANCE = bool("organellium.render.table.lod", false);
    public static final boolean CULL_STATS = bool("organellium.render.table.cullstats", false);

    /** Banderas del push constant. Tienen que coincidir con las del .csh, bit a bit. (x_x) */
    private static final int CULL_OCCLUSION = 1;
    private static final int CULL_DISTANCE = 2;
    private static final int CULL_STATS_FLAG = 4;
    // [DELTA] LUMINA PERF (2026-12-21): fade en la tabla (G1-bis). Con CULL_FADE el kernel calcula
    // el alfa con `fadeNowMs - records[recBase+6]` y REPARTE en un solo dispatch: las asentadas a
    // la lista principal y las que se desvanecen a la lista de fade (offset + visibleCount, contador
    // countIndex+1) con el alfa en el byte alto de firstInstance. Antes eran dos dispatches por
    // area; MEDIDO el compute fijo costaba ~8 us por dispatch (0.17 ms en vista 16). (o_-)
    private static final int CULL_FADE = 8;

    /**
     * [DELTA] (2026-10-29) F5: MARGEN DE SOLAPE del traspaso fino/grueso, en bloques.
     *
     * <p>Los dos caminos NO se tocan en un radio exacto: se solapan esta banda. Un traspaso sin
     * solape deja una corona donde ninguna de las dos geometrias esta completa, y eso se ve como una
     * grieta en el horizonte. Pagar unos metros de geometria duplicada es gratis (z-buffer, opacos);
     * pagar una grieta no. (o_o)</p>
     */
    private static final float LOD_SOLAPE = 8.0f;

    /** Sesgo de profundidad del Hi-Z: el MISMO que usa {@code LodCulling}, para que no discrepen. */
    private static final float DEPTH_BIAS = 1.0e-4f;

    // [DELTA] TAMIZ T3 (2026-12-21): la salida vive en VRAM (GPU_MEM) y es UNA lista por pasada
    // (hasta ~100k secciones visibles * 20 B * 2 por el fade = ~4 MB en el peor caso de vista 32).
    // 16 MB por frame deja margen; antes era HOST_MEM (la GPU escribia la lista por PCIe). (o_-)
    private static final int OUT_BYTES_PER_FRAME = 16 * 1024 * 1024;
    private static final int COUNT_BYTES_PER_FRAME = 64 * 1024;
    private static final int COUNT_STRIDE = 4;
    private static final int WORKGROUP = 64;
    /** [DELTA] (2026-10-29) F5: 96 -> 128 B. El push de F4-B se quedo corto para el LOD y el Hi-Z. */
    private static final int PUSH_BYTES = 128;
    private static final int COMMAND_BYTES = 20;

    /** [DELTA] (2026-10-29) F5: contadores del cull, uno por puerta mas el de emitidas. (o_o) */
    private static final int STAT_COUNT = 5;
    private static final int STAT_BYTES = 64;

    /**
     * [DELTA] (2026-10-29) F5: LOS DOS RADIOS del traspaso, derivados de la MISMA propiedad que usa
     * el productor del LOD ({@code organellium.lod.desde}). Una sola fuente: si el productor cambia
     * su radio y el cull se quedara con otro numero, el traspaso se separaria y aparecerian grietas
     * sin que nadie hubiera tocado el cull. (x_x)
     *
     * <p>Con {@code LOD_DISTANCE} apagado, {@code FAR_SQ} es INFINITO: la rama "fino demasiado
     * lejos" no se toma NUNCA y el kernel no puede tirar una seccion de cerca. Ese es el seguro
     * contra el agujero en el horizonte, y es por construccion, no por confianza.</p>
     */
    private static final float NEAR_SQ = cuadrado(chunks("organellium.lod.desde", 64) * 16.0f
            - LOD_SOLAPE);
    private static final float FAR_SQ = LOD_DISTANCE
            ? cuadrado(chunks("organellium.lod.desde", 64) * 16.0f + LOD_SOLAPE)
            : Float.POSITIVE_INFINITY;

    private static ComputePipeline pipeline;
    private static boolean pipelineFailed;
    // [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): kernel que emite los comandos ordenados (sin atomico). (o_-)
    private static ComputePipeline pipelineTranslucido;
    private static boolean pipelineTranslucidoFailed;
    private static final int PUSH_TRANSLUCIDO_BYTES = 32;

    private static StorageBuffer[] outBuffers;
    private static StorageBuffer[] countBuffers;
    private static StorageBuffer[] statBuffers;
    private static int[] countUsed;
    private static int lastFrame = -1;

    private static ByteBuffer statReadback;
    private static net.vulkanmod.vulkan.texture.VulkanImage fallbackPyramid;
    private static boolean loggedNoPyramid;

    private static final Matrix4f VIEW_PROJ = new Matrix4f();

    private static int calls;
    private static int overflows;
    private static int failures;
    private static boolean loggedFirst;

    private TableDraw() {
    }

    public static boolean isUsable() {
        return ENABLED && DeviceManager.supportsCoreDrawIndirectCount() && ensurePipeline();
    }

    // [DELTA] LUMINA PERF (2026-12-21): TABLA GLOBAL + 1 DISPATCH (G1-bis paso 1). Las SectionTable
    // de todas las areas viven como slices de UN SSBO (offset = area.index * stride, alineado a
    // 256 B) y la metadata de area (origen relativo a camara, out/count, visibles) en otro SSBO
    // por frame. La lista de visibles es global y cada entrada empaqueta (area<<16 | slot). El
    // kernel hace UN dispatch para todas las areas (grupos = ceil(totalVisibles/64)) con reparto
    // main/fade: se van los ~9 us/dispatch fijos (15-18 por frame) y los vkUpdateDescriptorSets /
    // push constants por area. (o_-)
    private static final int LOTE_MAX = 1024;
    private static final int META_UINTS = 8;
    // [DELTA] TAMIZ SOMBRAS (2026-12-25): un frame puede grabar varios lotes (hasta 3 cascadas x
    // 3 tipos de sombra + capas opacas del pase principal). Cada lote usa su propia capa de
    // metadata y su propio tramo de la lista de visibles para que la GPU no lea datos pisados
    // mientras ejecuta lotes anteriores del mismo frame. Antes 2 alcanzaba solo para el pase
    // principal; con las sombras en tabla se sube a 16. (o_-)
    private static final int META_LAYERS = 24;
    private static final int META_ORIGEN_X = 0;
    private static final int META_ORIGEN_Y = 1;
    private static final int META_ORIGEN_Z = 2;
    private static final ChunkArea[] LOTE_AREA = new ChunkArea[LOTE_MAX];
    private static final TerrainRenderType[] LOTE_TIPO = new TerrainRenderType[LOTE_MAX];
    private static final boolean[] LOTE_FADE = new boolean[LOTE_MAX];
    private static final boolean[] LOTE_FADE_PEND = new boolean[LOTE_MAX];

    private static int loteN;
    private static int loteFadeMs;
    private static long loteMinOut;
    private static long loteMaxOut;
    private static int loteCountMax;
    // [DELTA] TAMIZ T3 (2026-12-21): UNA salida global y DOS contadores (principal y fade) por
    // pasada; el draw indirecto se graba UNA vez por pase con `loteTotalVisible` como maximo. (o_-)
    private static long loteOutOffset = -1L;
    private static int loteMainCount = -1;
    private static int loteFadeCount = -1;
    private static int loteTotalVisible;
    private static int loteVisBase;
    private static int loteVisCursor;
    private static int loteMetaBase;
    private static int loteAreaCount;
    private static int loteAreaStrideUints;
    private static boolean loteForzarTabla;
    private static float loteCamX, loteCamY, loteCamZ;
    private static StorageBuffer loteOut;
    private static StorageBuffer loteCounts;
    private static StorageBuffer loteStats;
    private static StorageBuffer loteVis;
    private static StorageBuffer loteMeta;
    private static ByteBuffer loteVisVista;
    private static ByteBuffer loteMetaVista;
    private static long loteVisAddr;
    private static long loteMetaAddr;

    // Tabla global persistente (estado de mundo, no por frame) y buffers por frame.
    private static StorageBuffer tablaGlobal;
    private static ByteBuffer tablaVista;
    private static long tablaBaseAddr;
    private static int tablaAreaCount = -1;
    private static int tablaSlots = -1;
    private static int tablaStrideBytes;
    private static int tablaStrideUints;
    private static boolean forzarTabla;
    private static StorageBuffer[] visBuffers;
    private static StorageBuffer[] metaBuffers;
    private static int[] visUsed;
    private static int[] metaLayerUsed;
    private static int visCapEntries = -1;
    private static int metaCapAreas = -1;

    /** true si esta capa puede ir por el lote de tabla (opaco y con GPU indirect). (o_-) */
    public static boolean puedeLote(TerrainRenderType renderType) {
        if (renderType == TerrainRenderType.TRANSLUCENT || !isUsable()) {
            return false;
        }
        // [DELTA] CULLING 2.0 F6 (2026-12-20): con shaderpack/radiance manda el camino CPU. (o_-)
        return !net.vulkanmod.render.culling.VisibilityState.conservative();
    }

    /**
     * [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): el TRANSLUCENT tambien puede ir por la tabla global,
     * con su kernel de emision ordenada (sin atomico) y UN `vkCmdDrawIndexedIndirect`. (o_-)
     */
    public static boolean puedeLoteTranslucido() {
        return ENABLED && DeviceManager.supportsCoreDrawIndirectCount() && ensurePipelineTranslucido()
                && !net.vulkanmod.render.culling.VisibilityState.conservative();
    }

    /**
     * [DELTA] TAMIZ SOMBRAS TINTE (2026-12-25): el translucido de sombras (camino vendor/radiance)
     * usa el modo conservador de visibilidad por diseno, pero su lote NO lee visibilidad de
     * camara (lista de sombra + copia de registros de la tabla), asi que si puede ir por la
     * tabla. (o_-)
     */
    public static boolean puedeLoteTranslucidoSombra() {
        return ENABLED && DeviceManager.supportsCoreDrawIndirectCount() && ensurePipelineTranslucido();
    }

    /** [DELTA] TAMIZ SOMBRAS (2026-12-25): true si el lote actual es del pase de sombras. (o_-) */
    private static boolean loteSombra;
    /** [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): true si el lote actual es el translucido ordenado. (o_-) */
    private static boolean loteTranslucido;

    /** Abre el lote de la capa y prepara los buffers del frame. (o_-) */
    public static void iniciarLote(VkCommandBuffer commandBuffer, int areaCount, int slots, int maxVisibles) {
        iniciarLoteInterno(commandBuffer, areaCount, slots, maxVisibles, false, false);
    }

    /**
     * [DELTA] TAMIZ SOMBRAS (2026-12-25): abre un lote para el pase de sombras. Usa el MISMO MVP
     * que `VRenderSystem` tiene cargado en ese momento (el de la cascada de luz, ver
     * `ShadowMap.render`), pero con las puertas de cull de camara APAGADAS (sin Hi-Z, sin LOD, sin
     * fade, sin stats): el kernel solo hace frustum contra la matriz de luz. (o_-)
     */
    public static void iniciarLoteSombra(VkCommandBuffer commandBuffer, int areaCount, int slots,
                                         int maxVisibles) {
        iniciarLoteInterno(commandBuffer, areaCount, slots, maxVisibles, true, false);
    }

    /** [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): abre el lote ordenado del translucido. (o_-) */
    public static void iniciarLoteTranslucido(VkCommandBuffer commandBuffer, int areaCount, int slots,
                                              int maxVisibles) {
        iniciarLoteInterno(commandBuffer, areaCount, slots, maxVisibles, false, true);
    }

    private static void iniciarLoteInterno(VkCommandBuffer commandBuffer, int areaCount, int slots,
                                           int maxVisibles, boolean sombra, boolean translucido) {
        prepareFrame();
        loteSombra = sombra;
        loteTranslucido = translucido;
        loteN = 0;
        loteOut = outForFrame();
        loteCounts = countsForFrame();
        loteStats = statsForFrame();
        loteMinOut = Long.MAX_VALUE;
        loteMaxOut = 0L;
        loteCountMax = 0;
        loteFadeMs = 0;
        loteOutOffset = -1L;
        loteMainCount = -1;
        loteFadeCount = -1;
        loteTotalVisible = 0;
        prepararGlobal(Renderer.getFramesNum(), areaCount, slots, maxVisibles);

        int frame = Renderer.getCurrentFrame();
        loteVis = visBuffers[frame];
        loteMeta = metaBuffers[frame];
        loteVisVista = loteVis.view();
        loteMetaVista = loteMeta.view();
        loteVisAddr = MemoryUtil.memAddress(loteVisVista);
        loteMetaAddr = MemoryUtil.memAddress(loteMetaVista);
        loteVisBase = visUsed[frame];
        loteVisCursor = 0;
        loteAreaCount = areaCount;
        int capa = metaLayerUsed[frame]++;
        loteMetaBase = (capa < META_LAYERS ? capa : 0) * areaCount * META_UINTS;
        loteAreaStrideUints = tablaStrideUints;
        loteForzarTabla = forzarTabla;
        loteCamX = TableCull.cameraX();
        loteCamY = TableCull.cameraY();
        loteCamZ = TableCull.cameraZ();

        FloatBuffer mvp = VRenderSystem.getMVP().buffer.asFloatBuffer();
        mvp.position(0);
        VIEW_PROJ.set(mvp);

        // [DELTA] CULLING 2.0 F6 (2026-12-20): declara que lee el Hi-Z del FrameDepth. (o_-)
        if (!sombra) {
            net.vulkanmod.render.culling.FrameDepth.usar("table_draw",
                    net.vulkanmod.render.culling.FrameDepth.Fuente.FRAME_DEPTH,
                    "cull GPU lee HiZPyramid construida en el frame publicado por CalderaBridge");
        }
    }

    /**
     * [DELTA] TAMIZ SOMBRAS (2026-12-25): lista de visibles para el pase de sombras. A diferencia
     * de `marcarVisibles(ChunkArea)` no sale de la cola visible del grafo (que es la del frustum
     * de la camara y tira secciones que pueden proyectar sombra), sino de la lista de secciones
     * candidatas de la cascada; el kernel descarta las que caen fuera del frustum de LUZ. (o_-)
     */
    public static int marcarVisiblesSecciones(java.util.List<RenderSection> secciones) {
        if (loteVis == null || secciones == null) {
            return 0;
        }

        int base = loteVisBase + loteVisCursor;
        int cap = visCapEntries;
        int count = 0;

        for (int i = 0; i < secciones.size() && base + count < cap; i++) {
            RenderSection s = secciones.get(i);

            if (s == null) {
                continue;
            }

            int slot = s.tableSlot();

            if (slot < 0) {
                continue;
            }

            ChunkArea area = s.getChunkArea();

            if (area == null) {
                continue;
            }

            MemoryUtil.memPutInt(loteVisAddr + ((long) (base + count) << 2),
                    (area.index << 16) | (slot & 0xFFFF));
            count++; // (o_-)
        }

        loteVisCursor += count;

        return count;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): escribe en la lista GLOBAL de visibles las secciones de la
     * cola del area (empaquetadas area<<16 | slot) y devuelve cuantas son. (o_-)
     */
    public static int marcarVisibles(ChunkArea area) {
        if (loteVis == null || area == null) {
            return 0;
        }

        int base = loteVisBase + loteVisCursor;
        int cap = visCapEntries;
        var queue = area.sectionQueue;
        int n = queue.size();
        int count = 0;

        for (int i = 0; i < n && base + count < cap; i++) {
            int slot = queue.get(i).tableSlot();

            if (slot >= 0) {
                MemoryUtil.memPutInt(loteVisAddr + ((long) (base + count) << 2),
                        (area.index << 16) | (slot & 0xFFFF));
                count++;
            }
        }

        loteVisCursor += count;
        return count;
    }

    /** Crea/redimensiona la tabla global, la lista de visibles y la metadata de areas. (o_-) */
    private static void prepararGlobal(int frames, int areaCount, int slots, int maxVisibles) {
        int types = TerrainRenderType.VALUES.length;
        int bytesTabla = slots * types * net.vulkanmod.render.chunk.buffer.SectionTable.STRIDE;
        int stride = Math.max(256, ((bytesTabla + 255) / 256) * 256);

        if (tablaGlobal == null || tablaAreaCount != areaCount || tablaSlots != slots) {
            if (tablaGlobal != null) {
                tablaGlobal.freeBuffer();
            }

            tablaGlobal = new StorageBuffer(areaCount * stride, MemoryTypes.HOST_MEM);
            tablaVista = tablaGlobal.view();
            tablaBaseAddr = MemoryUtil.memAddress(tablaVista);
            tablaAreaCount = areaCount;
            tablaSlots = slots;
            tablaStrideBytes = stride;
            tablaStrideUints = stride / 4;
            forzarTabla = true;
        }

        // [DELTA] TAMIZ T3 (2026-12-21): la condicion comparaba contra `maxVisibles` crudo mientras
        // el valor guardado llevaba `* META_LAYERS`: recreaba los buffers en CADA frame. (x_x)
        int visCap = Math.max(1, maxVisibles) * META_LAYERS;
        int visBytes = Math.max(256, ((visCap * 4 + 255) / 256) * 256);

        if (visBuffers == null || visBuffers.length != frames || visCapEntries != visCap) {
            if (visBuffers != null) {
                for (StorageBuffer buffer : visBuffers) {
                    buffer.freeBuffer();
                }
            }

            visBuffers = new StorageBuffer[frames];
            visUsed = new int[frames];
            visCapEntries = visCap;

            for (int i = 0; i < frames; i++) {
                visBuffers[i] = new StorageBuffer(visBytes, MemoryTypes.HOST_MEM);
            }
        }

        int metaBytes = Math.max(256, areaCount * META_LAYERS * META_UINTS * 4);

        if (metaBuffers == null || metaBuffers.length != frames || metaCapAreas != areaCount) {
            if (metaBuffers != null) {
                for (StorageBuffer buffer : metaBuffers) {
                    buffer.freeBuffer();
                }
            }

            metaBuffers = new StorageBuffer[frames];
            metaLayerUsed = new int[frames];
            metaCapAreas = areaCount;

            for (int i = 0; i < frames; i++) {
                metaBuffers[i] = new StorageBuffer(metaBytes, MemoryTypes.HOST_MEM);
            }
        }
    }

    private static void verificarTabla(ChunkArea area, net.vulkanmod.render.chunk.buffer.SectionTable table, int bytes) {
        int off = area.index * tablaStrideBytes;
        ByteBuffer cpu = MemoryUtil.memByteBuffer(table.pointer(), bytes);

        for (int i = 0; i < bytes; i++) {
            if (tablaVista.get(off + i) != cpu.get(i)) {
                TableSsb.recordMismatch(i, bytes);

                return;
            }
        }

        TableSsb.recordVerified(bytes);
    }

    /**
     * Reserva el hueco de una (area, tipo) en el lote: offset de salida, contador a cero y la
     * tabla subida a VRAM si estaba sucia. NO graba comandos: si algo falla el llamante cae al
     * camino de CPU sin dibujos a medias. Devuelve el indice del item o -1. (o_-)
     */
    public static int reservar(ChunkArea area, TerrainRenderType renderType, long fadeNow, int visibleCount) {
        if (loteN >= LOTE_MAX || area == null || visibleCount <= 0) {
            return -1;
        }

        // [DELTA] TAMIZ T3 (2026-12-21): el hueco de salida y los contadores son GLOBALES del pase
        // (se reservan en `despacharLote` con el total de visibles). Aqui solo se sube la tabla
        // sucia a su slice y se deja la metadata de ESTA area (origen relativo). (o_-)
        var table = area.sectionTable();

        if (loteForzarTabla || table.isDirty()) {
            int bytesT = table.bytes();
            long dst = tablaBaseAddr + (long) area.index * tablaStrideBytes;
            MemoryUtil.memCopy(table.pointer(), dst, bytesT);
            table.clearDirty();
            TableSsb.recordUpload(bytesT);

            if (TableSsb.shouldVerify()) {
                verificarTabla(area, table, bytesT);
            }
        }

        int mb = loteMetaBase + area.index * META_UINTS;
        var origin = area.getPosition();
        MemoryUtil.memPutInt(loteMetaAddr + ((long) (mb + META_ORIGEN_X) << 2),
                Float.floatToRawIntBits(origin.x - loteCamX));
        MemoryUtil.memPutInt(loteMetaAddr + ((long) (mb + META_ORIGEN_Y) << 2),
                Float.floatToRawIntBits(origin.y - loteCamY));
        MemoryUtil.memPutInt(loteMetaAddr + ((long) (mb + META_ORIGEN_Z) << 2),
                Float.floatToRawIntBits(origin.z - loteCamZ));

        boolean split = fadeNow != 0L;
        int i = loteN++;
        LOTE_AREA[i] = area;
        LOTE_TIPO[i] = renderType;
        LOTE_FADE[i] = split;
        LOTE_FADE_PEND[i] = split && area.tieneFade(fadeNow);

        if (split) {
            loteFadeMs = RenderSection.aMs(fadeNow);
        }

        return i;
    }

    /**
     * [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): UN dispatch que copia los registros de la tabla a
     * la lista de comandos EN EL ORDEN de la lista de visibles (sin atomico), y el draw lee esa
     * lista directa con `vkCmdDrawIndexedIndirect` (drawCount = entradas). Sin contador GPU y sin
     * bucle de CPU por area. (o_-)
     */
    private static boolean despacharLoteTranslucido(VkCommandBuffer commandBuffer, MemoryStack stack) {
        int totalVisible = loteVisCursor;

        loteOutOffset = -1L;
        loteMainCount = -1;
        loteFadeCount = -1;
        loteTotalVisible = totalVisible;

        if (totalVisible <= 0) {
            return true;
        }

        long bytes = (long) totalVisible * COMMAND_BYTES;
        long outOffset = loteOut.reserve((int) bytes);

        if (outOffset < 0) {
            overflows++;

            return false;
        }

        // Contador de relleno: el kernel ordenado no lo usa, pero las barreras del lote y el
        // `computeToIndirectBarrier` esperan un slot valido; se reserva y se deja a cero.
        int mainCount = reserveCount();

        if (mainCount < 0) {
            overflows++;

            return false;
        }

        vkCmdFillBuffer(commandBuffer, loteCounts.getId(), (long) mainCount * COUNT_STRIDE,
                COUNT_STRIDE, 0);

        loteOutOffset = outOffset;
        loteMainCount = mainCount;
        loteMinOut = outOffset;
        loteMaxOut = outOffset + bytes;
        loteCountMax = mainCount + 1;

        hostToComputeBarrierLote(commandBuffer, stack);

        pipelineTranslucido.bind(commandBuffer);
        pipelineTranslucido.bindResourcesCached(commandBuffer,
                new ComputePipeline.BufferResource(tablaGlobal.getId(), 0, VK_WHOLE_SIZE),
                new ComputePipeline.BufferResource(loteOut.getId(), 0, VK_WHOLE_SIZE),
                new ComputePipeline.BufferResource(loteVis.getId(), 0, VK_WHOLE_SIZE));

        ByteBuffer push = stack.malloc(PUSH_TRANSLUCIDO_BYTES);
        push.putInt(0, totalVisible);
        push.putInt(4, loteVisBase);
        push.putInt(8, (int) (outOffset >> 2));
        push.putInt(12, loteAreaStrideUints);
        push.putInt(16, TerrainRenderType.VALUES.length);
        push.putInt(20, TerrainRenderType.TRANSLUCENT.ordinal());
        push.putInt(24, 0);
        push.putInt(28, 0);

        pipelineTranslucido.pushConstants(commandBuffer, push);
        pipelineTranslucido.dispatch(commandBuffer, (totalVisible + WORKGROUP - 1) / WORKGROUP, 1, 1);

        computeToIndirectBarrier(commandBuffer, stack, loteOut.getId(), loteMinOut,
                loteMaxOut - loteMinOut, loteCounts.getId(), 0L, (long) loteCountMax * COUNT_STRIDE);

        int frame = Renderer.getCurrentFrame();
        visUsed[frame] = loteVisBase + loteVisCursor;

        if (loteForzarTabla) {
            forzarTabla = false;
            loteForzarTabla = false;
        }

        return true; // (^-^)
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): UN dispatch para TODAS las areas (tabla global). Fases:
     * barrera host->compute, UNA bind de recursos, push global, UN dispatch, barrera
     * compute->indirect. La lista de visibles global trae (area, slot) por invocacion. (o_-)
     */
    public static boolean despacharLote(VkCommandBuffer commandBuffer) {
        if (loteN == 0) {
            return true;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): el translucido tiene su propio kernel sin
            // cull ni Hi-Z (lista ya ordenada); no necesita piramide de profundidad. (o_-)
            if (loteTranslucido) {
                return despacharLoteTranslucido(commandBuffer, stack);
            }

            VulkanImage pyramid = pyramidFor(commandBuffer, stack);

            if (pyramid == null) {
                return false;
            }

            boolean algunFade = false;

            for (int i = 0; i < loteN; i++) {
                if (LOTE_FADE[i]) {
                    algunFade = true;
                    break;
                }
            }

            // [DELTA] TAMIZ T3 (2026-12-21): TODAS las areas escriben a UNA lista de salida con UN
            // contador global por pase (principal y fade) => el pase graba UN solo draw indirecto.
            // El fade ocupa la segunda mitad del hueco (offset + totalVisible comandos). (o_-)
            int totalVisible = loteVisCursor;

            loteOutOffset = -1L;
            loteMainCount = -1;
            loteFadeCount = -1;
            loteTotalVisible = totalVisible;

            if (totalVisible <= 0) {
                return true;
            }

            long bytes = (long) totalVisible * COMMAND_BYTES * (algunFade ? 2L : 1L);
            long outOffset = loteOut.reserve((int) bytes);

            if (outOffset < 0) {
                overflows++;

                return false;
            }

            int mainCount = reserveCount();

            if (mainCount < 0) {
                overflows++;

                return false;
            }

            int fadeCount = mainCount;

            if (algunFade) {
                fadeCount = reserveCount();

                if (fadeCount < 0) {
                    overflows++;

                    return false;
                }
            }

            // [DELTA] TAMIZ T3 (2026-12-21): contadores en VRAM (GPU_MEM). La CPU no puede tocarlos:
            // se ponen a cero con `vkCmdFillBuffer` (los buffers de GPU llevan TRANSFER_DST) y la
            // barrera del lote cambia TRANSFER_WRITE -> SHADER. Atomicar sobre HOST_MEM costaba
            // ~0.27 ms en vista 20: 1800 atomicAdd serializados por PCIe. (o_-)
            vkCmdFillBuffer(commandBuffer, loteCounts.getId(), (long) mainCount * COUNT_STRIDE,
                    COUNT_STRIDE, 0);

            if (algunFade) {
                vkCmdFillBuffer(commandBuffer, loteCounts.getId(), (long) fadeCount * COUNT_STRIDE,
                        COUNT_STRIDE, 0);
            }

            loteOutOffset = outOffset;
            loteMainCount = mainCount;
            loteFadeCount = fadeCount;
            loteMinOut = outOffset;
            loteMaxOut = outOffset + bytes;
            loteCountMax = Math.max(mainCount, fadeCount) + 1;

            hostToComputeBarrierLote(commandBuffer, stack);

            // [DELTA] TAMIZ SOMBRAS (2026-12-25): en sombras no se activa ninguna puerta de camara
            // (ni Hi-Z, ni LOD, ni fade, ni stats); el kernel solo hace frustum contra el MVP de
            // luz que ya venia en el push. (o_-)
            int flags = loteSombra ? 0 : cullFlags(pyramid);

            if (algunFade && !loteSombra) {
                flags |= CULL_FADE;
            }

            int renderType = LOTE_TIPO[0].ordinal();

            pipeline.bind(commandBuffer);
            pipeline.bindResourcesCached(commandBuffer,
                    new ComputePipeline.BufferResource(tablaGlobal.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(loteOut.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(loteCounts.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(loteStats.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.SamplerResource(pyramid.getImageView(), pyramid.getSampler(),
                            VK_IMAGE_LAYOUT_GENERAL),
                    new ComputePipeline.BufferResource(loteVis.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(loteMeta.getId(), 0, VK_WHOLE_SIZE));

            pushLote(commandBuffer, stack, TerrainRenderType.VALUES.length, renderType, flags,
                    algunFade ? loteFadeMs : 0, totalVisible, loteVisBase, loteMetaBase, loteAreaStrideUints,
                    (int) (outOffset >> 2), mainCount, fadeCount);

            pipeline.dispatch(commandBuffer, (totalVisible + WORKGROUP - 1) / WORKGROUP, 1, 1);

            computeToIndirectBarrier(commandBuffer, stack, loteOut.getId(), loteMinOut,
                    loteMaxOut - loteMinOut, loteCounts.getId(), 0L, (long) loteCountMax * COUNT_STRIDE);

            int frame = Renderer.getCurrentFrame();
            visUsed[frame] = loteVisBase + loteVisCursor;

            if (loteForzarTabla) {
                forzarTabla = false;
                loteForzarTabla = false;
            }

            if (!loggedFirst) {
                loggedFirst = true;
                Initializer.LOGGER.info(
                        "[table-draw] primer draw desde la tabla: global areaStride={}B visibles={} tipo={} (1 draw/pase)",
                        tablaStrideBytes, totalVisible, LOTE_TIPO[0]);
                Initializer.LOGGER.info(
                        "[table-cull] puertas: occlusion={} lod={} stats={} radioFino={}m radioGrueso={}m solape={}m",
                        OCCLUSION, LOD_DISTANCE, CULL_STATS,
                        Math.sqrt(NEAR_SQ), Math.sqrt(FAR_SQ), LOD_SOLAPE);
            }

            return true;
        } catch (Throwable t) {
            failures++;
            Initializer.LOGGER.error("[table-draw] fallo el lote de la tabla; se sigue por CPU", t);

            return false;
        }
    }

    /**
     * [DELTA] TAMIZ SOMBRAS (2026-12-25): fotografia de un lote ya despachado para grabarlo mas
     * tarde SIN volver a tocar el estado estatico de `TableDraw`. Necesario en sombras: el compute
     * de cull NO puede grabarse dentro del render pass de la cascada (Vulkan prohibe `vkCmdDispatch`
     * dentro de un render pass), asi que se prepara fuera y el draw se graba dentro. (o_-)
     */
    public static final class LoteSnap {
        public final long outBuffer;
        public final long countBuffer;
        public final long outOffset;
        public final int countIndex;
        public final int maxCommands;

        LoteSnap(long outBuffer, long countBuffer, long outOffset, int countIndex, int maxCommands) {
            this.outBuffer = outBuffer;
            this.countBuffer = countBuffer;
            this.outOffset = outOffset;
            this.countIndex = countIndex;
            this.maxCommands = maxCommands; // (o_-)
        }
    }

    /** Captura el lote actual ya despachado, o null si no hay comandos que dibujar. (o_-) */
    public static LoteSnap capturarLote() {
        if (loteOut == null || loteOutOffset < 0 || loteTotalVisible <= 0 || loteMainCount < 0) {
            return null;
        }

        return new LoteSnap(loteOut.getId(), loteCounts.getId(), loteOutOffset, loteMainCount,
                loteTotalVisible); // (o_-)
    }

    /** Graba el draw indirecto de un lote capturado (mismo contrato que `dibujar`). (o_-) */
    public static void dibujarLote(VkCommandBuffer commandBuffer, LoteSnap lote) {
        if (lote == null) {
            return;
        }

        vkCmdDrawIndexedIndirectCount(commandBuffer, lote.outBuffer, lote.outOffset,
                lote.countBuffer, (long) lote.countIndex * COUNT_STRIDE, lote.maxCommands,
                COMMAND_BYTES);
        llamada();
    }

    /**
     * [DELTA] TAMIZ SOMBRAS TINTE (2026-12-25): graba el draw de un lote capturado del kernel
     * ordenado (`translucent_cull`): sin contador GPU, drawCount = entradas (las vacias llevan
     * indexCount=0). (o_-)
     */
    public static void dibujarOrdenadoLote(VkCommandBuffer commandBuffer, LoteSnap lote) {
        if (lote == null) {
            return;
        }

        vkCmdDrawIndexedIndirect(commandBuffer, lote.outBuffer, lote.outOffset, lote.maxCommands,
                COMMAND_BYTES);
        llamada();
    }

    /**
     * [DELTA] TAMIZ TRANSLUCIDO (2026-12-25): UN draw indirecto que lee la lista ordenada que
     * acaba de escribir el kernel; drawCount es el numero de entradas (conocido por la CPU) y las
     * entradas vacias llevan indexCount=0. (o_-)
     */
    public static void dibujarOrdenado(VkCommandBuffer commandBuffer) {
        if (loteOut == null || loteOutOffset < 0 || loteTotalVisible <= 0) {
            return;
        }

        vkCmdDrawIndexedIndirect(commandBuffer, loteOut.getId(), loteOutOffset, loteTotalVisible,
                COMMAND_BYTES);
        llamada();
    }

    /** Graba UN draw indirecto del pase principal (todas las areas juntas). (o_-) */
    public static void dibujar(VkCommandBuffer commandBuffer) {
        if (loteOut == null || loteOutOffset < 0 || loteTotalVisible <= 0 || loteMainCount < 0) {
            return;
        }

        vkCmdDrawIndexedIndirectCount(commandBuffer, loteOut.getId(), loteOutOffset,
                loteCounts.getId(), (long) loteMainCount * COUNT_STRIDE, loteTotalVisible, COMMAND_BYTES);
        llamada();
    }

    /** Graba UN draw indirecto del pase de fade (segunda mitad del hueco global). (o_-) */
    public static void dibujarFade(VkCommandBuffer commandBuffer) {
        if (loteOut == null || loteOutOffset < 0 || loteTotalVisible <= 0 || loteFadeCount < 0) {
            return;
        }

        long baseFade = loteOutOffset + (long) loteTotalVisible * COMMAND_BYTES;
        vkCmdDrawIndexedIndirectCount(commandBuffer, loteOut.getId(), baseFade,
                loteCounts.getId(), (long) loteFadeCount * COUNT_STRIDE, loteTotalVisible, COMMAND_BYTES);
        llamada();
    }

    private static void llamada() {
        calls++;

        // [DELTA] (2026-10-29) Linea periodica: cuantos draws van por el camino nuevo tiene que
        // estar EN EL LOG del brazo. Ahora un draw = un pase entero (main o fade). (o_-)
        if (calls % 4096 == 0) {
            Initializer.LOGGER.info("[table-draw] {}", describe());
        }
    }

    public static int loteSize() {
        return loteN;
    }

    public static int loteTotalVisible() {
        return loteTotalVisible;
    }

    public static boolean loteHayFade() {
        for (int i = 0; i < loteN; i++) {
            if (LOTE_FADE_PEND[i]) {
                return true;
            }
        }

        return false;
    }

    /**
     * Push GLOBAL del lote (128 B). Mismo layout que el struct `CullData` del kernel:
     *   0..64 viewProj | 64..80 lod | 80..96 cull (flags, mips, fadeNowMs, bias)
     *   96..112 lote (totalVisible, visBase, metaBase, areaStrideUints) | 112..128 bases
     * (types, outBaseUint, mainCount | fadeCount<<16, renderType). (o_-)
     */
    private static void pushLote(VkCommandBuffer commandBuffer, MemoryStack stack, int types, int renderType,
                                 int cullFlags, int fadeNowMs, int totalVisible, int visBase, int metaBase,
                                 int areaStrideUints, int outBaseUint, int mainCount, int fadeCount) {
        ByteBuffer push = stack.malloc(PUSH_BYTES);
        VIEW_PROJ.get(0, push);

        push.putFloat(64, NEAR_SQ);
        push.putFloat(68, FAR_SQ);
        push.putFloat(72, HiZPyramid.getWidth());
        push.putFloat(76, HiZPyramid.getHeight());

        push.putInt(80, cullFlags);
        push.putInt(84, HiZPyramid.getMipCount());
        push.putInt(88, fadeNowMs);
        push.putInt(92, Float.floatToRawIntBits(DEPTH_BIAS));

        push.putInt(96, totalVisible);
        push.putInt(100, visBase);
        push.putInt(104, metaBase);
        push.putInt(108, areaStrideUints);

        // [DELTA] TAMIZ T3 (2026-12-21): bases = (types, outBaseUint, mainCount | fadeCount<<16,
        // renderType). Un push para todo el pase: un solo draw lee la lista global. (o_-)
        push.putInt(112, types);
        push.putInt(116, outBaseUint);
        push.putInt(120, (mainCount & 0xFFFF) | ((fadeCount & 0xFFFF) << 16));
        push.putInt(124, renderType);

        pipeline.pushConstants(commandBuffer, push);
    }

    /**
     * [DELTA] (2026-10-29) F5: QUE PUERTAS SE ENCIENDEN ESTE FRAME.
     *
     * <p>El Hi-Z se cae solo si la piramide no esta lista: una oclusion calculada sobre una piramide
     * a medias tapa chunks que si se ven, y ese fallo no se nota hasta que el jugador gira la
     * camara. Preferir "no cullo" a "cullo mal" es la unica politica defendible aqui. (x_x)</p>
     */
    private static int cullFlags(VulkanImage pyramid) {
        int flags = 0;

        if (CULL_STATS) {
            flags |= CULL_STATS_FLAG;
        }

        if (LOD_DISTANCE) {
            flags |= CULL_DISTANCE;
        }

        if (OCCLUSION) {
            // [DELTA] CULLING 2.0 F6: la piramide solo decide si el FrameDepth es del frame actual. (o_-)
            boolean delFrame = net.vulkanmod.render.culling.FrameDepth.esDelFrame(Renderer.getCurrentFrame());
            if (delFrame && pyramid != null && HiZPyramid.isReady() && HiZPyramid.getMipCount() > 0) {
                flags |= CULL_OCCLUSION;
            } else if (!loggedNoPyramid) {
                loggedNoPyramid = true;
                Initializer.LOGGER.info(
                        "[table-draw] Hi-Z pedido pero la piramide no esta lista: este frame va sin oclusion");
            }
        }

        return flags;
    }

    /**
     * [DELTA] (2026-10-29) F5: la imagen que se ata al descriptor 4.
     *
     * <p>Se ata SIEMPRE, tambien con la oclusion apagada, porque el descriptor existe en el pipeline
     * y un view nulo es invalido. Con la oclusion apagada no se lee ni un texel: es una imagen de
     * reserva de 1x1 y su profundidad es 1.0, o sea que si alguien la leyera diria "no tapado".</p>
     *
     * <p><b>La reserva se pide UNA vez y se guarda.</b> Esto se llama una vez por (area, tipo), o sea
     * ~68 veces por frame: pedirla cada vez era pedirle a {@code HiZPyramid} que construya la imagen de
     * reserva 68 veces por frame, y esa funcion recibe el command buffer (puede grabar comandos) — o
     * sea, trabajo y comandos DENTRO del pase principal, que es justo lo que no se puede hacer. Con la
     * cache, la primera vez y nunca mas. (x_x)</p>
     */
    private static VulkanImage pyramidFor(VkCommandBuffer commandBuffer, MemoryStack stack) {
        try {
            VulkanImage image = HiZPyramid.getSampleImage();

            if (image != null) {
                return image;
            }

            if (fallbackPyramid != null) {
                return fallbackPyramid;
            }

            fallbackPyramid = HiZPyramid.getOrCreateFallback(commandBuffer, stack);

            return fallbackPyramid;
        } catch (Throwable t) {
            if (!loggedNoPyramid) {
                loggedNoPyramid = true;
                Initializer.LOGGER.error("[table-draw] no se pudo obtener la piramide de profundidad", t);
            }

            return null;
        }
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-21): UNA barrera host->compute para todo el lote: contadores,
     * sonda, lista de visibles, metadata de areas y la tabla global. (o_-)
     */
    private static void hostToComputeBarrierLote(VkCommandBuffer commandBuffer, MemoryStack stack) {
        VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(5, stack);
        int n = 0;

        // [DELTA] TAMIZ T3 (2026-12-21): contadores = fill en TRANSFER; el resto = escritura CPU. (o_-)
        n = addBarrier(barrier, n, loteCounts.getId(), 0L, (long) loteCountMax * COUNT_STRIDE,
                VK_ACCESS_TRANSFER_WRITE_BIT);
        n = addBarrier(barrier, n, loteStats.getId(), 0L, STAT_COUNT * 4L, VK_ACCESS_HOST_WRITE_BIT);
        n = addBarrier(barrier, n, loteVis.getId(), 0L, (long) visCapEntries * 4L, VK_ACCESS_HOST_WRITE_BIT);
        n = addBarrier(barrier, n, loteMeta.getId(), 0L,
                (long) loteAreaCount * META_UINTS * META_LAYERS * 4L, VK_ACCESS_HOST_WRITE_BIT);
        n = addBarrier(barrier, n, tablaGlobal.getId(), 0L, (long) tablaAreaCount * tablaStrideBytes,
                VK_ACCESS_HOST_WRITE_BIT);

        barrier.limit(n);
        vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, barrier, null);
    }

    private static int addBarrier(VkBufferMemoryBarrier.Buffer barrier, int index, long buffer,
                                  long offset, long size, int srcAccess) {
        VkBufferMemoryBarrier entry = barrier.get(index);
        entry.sType$Default();
        entry.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        entry.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        entry.srcAccessMask(srcAccess);
        entry.dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        entry.buffer(buffer);
        entry.offset(offset);
        entry.size(size);

        return index + 1;
    }

    private static void computeToIndirectBarrier(VkCommandBuffer commandBuffer, MemoryStack stack,
                                                 long bufferA, long offsetA, long sizeA,
                                                 long bufferB, long offsetB, long sizeB) {
        VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(2, stack);

        for (int i = 0; i < 2; i++) {
            VkBufferMemoryBarrier entry = barrier.get(i);
            entry.sType$Default();
            entry.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            entry.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            entry.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
            entry.dstAccessMask(VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
        }

        barrier.get(0).buffer(bufferA).offset(offsetA).size(sizeA);
        barrier.get(1).buffer(bufferB).offset(offsetB).size(sizeB);

        vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT, 0, null, barrier, null);
    }

    // [DELTA] (2026-10-29) Se lee el CAMPO despues de prepareFrame, no un parametro: prepareFrame crea
    // arrays NUEVOS, asi que un parametro se queda con el viejo (null la primera vez) y eso fue un
    // NullPointerException en el hilo de render que se llevo el cliente por delante. (x_x)
    private static StorageBuffer outForFrame() {
        prepareFrame();

        return outBuffers[Renderer.getCurrentFrame()];
    }

    private static StorageBuffer countsForFrame() {
        prepareFrame();

        return countBuffers[Renderer.getCurrentFrame()];
    }

    /** [DELTA] (2026-10-29) F5: contadores del cull del frame (los escribe la GPU). (o_o) */
    private static StorageBuffer statsForFrame() {
        prepareFrame();

        return statBuffers[Renderer.getCurrentFrame()];
    }

    private static void prepareFrame() {
        int frames = Renderer.getFramesNum();

        if (outBuffers == null || outBuffers.length != frames) {
            if (outBuffers != null) {
                for (StorageBuffer buffer : outBuffers) {
                    buffer.freeBuffer();
                }

                for (StorageBuffer buffer : countBuffers) {
                    buffer.freeBuffer();
                }

                for (StorageBuffer buffer : statBuffers) {
                    buffer.freeBuffer();
                }
            }

            outBuffers = new StorageBuffer[frames];
            countBuffers = new StorageBuffer[frames];
            statBuffers = new StorageBuffer[frames];
            countUsed = new int[frames];

            // [DELTA] TAMIZ T5-FIX (2026-12-25): la salida la lee el DRAW INDIRECTO y los contadores
            // se rellenan con `vkCmdFillBuffer` + se leen como contador indirecto. Sin
            // INDIRECT_BUFFER/TRANSFER_DST en el buffer eso es uso invalido: el driver podia no
            // rellenar los contadores o no ver los comandos (areas enteras sin dibujar / basura,
            // fluctuando). (x_x)
            final int usoIndirecto = VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
            for (int i = 0; i < frames; i++) {
                // [DELTA] TAMIZ T3 (2026-12-21): salida y contadores en VRAM (GPU escribe, GPU lee);
                // solo la sonda (stat) la lee la CPU y sigue en HOST_MEM. (o_-)
                outBuffers[i] = new StorageBuffer(OUT_BYTES_PER_FRAME, MemoryTypes.GPU_MEM, usoIndirecto);
                countBuffers[i] = new StorageBuffer(COUNT_BYTES_PER_FRAME, MemoryTypes.GPU_MEM, usoIndirecto);
                statBuffers[i] = new StorageBuffer(STAT_BYTES, MemoryTypes.HOST_MEM);
            }

            lastFrame = -1;
        }

        int frame = Renderer.getCurrentFrame();

        if (frame != lastFrame) {
            outBuffers[frame].reset();
            countBuffers[frame].reset();
            countUsed[frame] = 0;

            if (visUsed != null && frame < visUsed.length) {
                visUsed[frame] = 0;
            }

            if (metaLayerUsed != null && frame < metaLayerUsed.length) {
                metaLayerUsed[frame] = 0;
            }

            lastFrame = frame;

            // [DELTA] (2026-10-29) F5: los contadores arrancan en CERO en cada frame, incluso con la
            // sonda apagada. Cuesta 24 B de un memset y evita que un numero viejo se lea como si
            // fuera de este frame - que es exactamente como una sonda empieza a mentir. (x_x)
            statBuffers[frame].memSet0(0, STAT_COUNT * 4);
        }
    }

    private static int reserveCount() {
        int frame = Renderer.getCurrentFrame();
        int max = COUNT_BYTES_PER_FRAME / COUNT_STRIDE;

        if (countUsed[frame] >= max) {
            return -1;
        }

        return countUsed[frame]++;
    }

    private static boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }

        if (pipelineFailed) {
            return false;
        }

        try {
            pipeline = new ComputePipeline("basic/terrain_cull/terrain_cull",
                    new int[]{
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            // [DELTA] (2026-10-29) F5: la sonda (binding 3) y la piramide Hi-Z
                            // (binding 4). El ORDEN es el de los bindings del .csh; invertirlos ata
                            // la imagen donde va el buffer y el error que sale es del driver, no
                            // nuestro, que es la peor clase de error para depurar. (x_x)
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                            // [DELTA] LUMINA PERF (2026-12-21): binding 5 = lista global de visibles
                            // (area<<16 | slot) y binding 6 = metadata de areas (origen, out/count,
                            // visibles). (o_-)
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                    },
                    PUSH_BYTES);

            return true;
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[table-draw] no se pudo crear el pipeline de cull", t);

            return false;
        }
    }

    private static boolean ensurePipelineTranslucido() {
        if (pipelineTranslucido != null) {
            return true;
        }

        if (pipelineTranslucidoFailed) {
            return false;
        }

        try {
            pipelineTranslucido = new ComputePipeline("basic/translucent_cull/translucent_cull",
                    new int[]{
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                    },
                    PUSH_TRANSLUCIDO_BYTES);

            return true;
        } catch (Throwable t) {
            pipelineTranslucidoFailed = true;
            Initializer.LOGGER.error("[table-draw] no se pudo crear el pipeline del translucido", t);

            return false;
        }
    }

    public static int calls() {
        return calls;
    }

    public static int overflows() {
        return overflows;
    }

    public static int failures() {
        return failures;
    }

    public static String describe() {
        return String.format("draws=%d desbordes=%d fallos=%d%s", calls, overflows, failures,
                cullStats());
    }

    /**
     * [DELTA] (2026-10-29) F5: LO QUE LA GPU TIRO, leido del frame ANTERIOR.
     *
     * <p><b>Por que el anterior y no el actual.</b> Los contadores los escribe el compute; leer su
     * propio slot mientras la GPU lo esta escribiendo devuelve basura, y una sonda que devuelve
     * basura es peor que no tener sonda: se publicaria como dato. El slot del frame anterior ya
     * termino (triple buffer), asi que se lee ese.</p>
     *
     * <p><b>La memoria es HOST_VISIBLE | HOST_COHERENT</b> ({@code MemoryTypes.HOST_MEM}), o sea que
     * la lectura ve lo que la GPU escribio sin barrera. Lo que NO garantiza es que la GPU haya
     * TERMINADO el frame anterior; por eso la cifra es "lo ultimo cerrado", con un frame de retraso
     * como mucho, y se publica como total por frame y no por dispatch.</p>
     *
     * <p>Con {@code CULL_STATS} apagado devuelve cadena vacia: ni se lee ni se imprime.</p>
     */
    private static String cullStats() {
        if (!CULL_STATS || statBuffers == null || statBuffers.length == 0) {
            return "";
        }

        int frames = statBuffers.length;
        int prev = (Renderer.getCurrentFrame() + frames - 1) % frames;

        if (statReadback == null) {
            statReadback = BufferUtils.createByteBuffer(STAT_COUNT * 4);
        }

        statReadback.clear();

        try {
            // [DELTA] CULLING 2.0 F3 (2026-12-20): `readInto` copia del ByteBuffer AL buffer (lo dice
            // su propio javadoc); para leer lo que escribio la GPU se usa la VISTA mapeada. (o_-)
            java.nio.ByteBuffer vista = statBuffers[prev].view();
            vista.position(0);
            vista.limit(STAT_COUNT * 4);
            statReadback.put(vista);
            statReadback.flip();
        } catch (Throwable t) {
            return " stats=ilegible";
        }

        return String.format(" frustum=%d ocluidas=%d finoLejos=%d gruesoCerca=%d emitidas=%d",
                statReadback.getInt(0), statReadback.getInt(4), statReadback.getInt(8),
                statReadback.getInt(12), statReadback.getInt(16));
    }

    private static boolean bool(String key, boolean defaultValue) {
        String value = System.getProperty(key);

        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }

    /**
     * [DELTA] (2026-10-29) F5: una propiedad entera en CHUNKS, con el MISMO suelo que el productor del
     * LOD ({@code LodMotor}: {@code Math.max(2, ...)}). Un radio de 0 o negativo pondria el traspaso
     * pegado a la camara y tiraria el mundo entero, y ese fallo no se leeria como "mal valor" sino
     * como "desaparecio el terreno". El suelo es la defensa. (x_x)
     */
    private static int chunks(String key, int defaultValue) {
        Integer value = Integer.getInteger(key);

        return Math.max(2, value == null ? defaultValue : value);
    }

    private static float cuadrado(float value) {
        return value * value;
    }
}
