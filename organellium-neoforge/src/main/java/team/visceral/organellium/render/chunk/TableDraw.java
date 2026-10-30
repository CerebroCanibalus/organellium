// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.HiZPyramid;
import net.vulkanmod.render.chunk.ChunkArea;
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
    public static final boolean ENABLED = bool("organellium.render.table.draw", false);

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
    public static final boolean OCCLUSION = bool("organellium.render.table.occlusion", false);
    public static final boolean LOD_DISTANCE = bool("organellium.render.table.lod", false);
    public static final boolean CULL_STATS = bool("organellium.render.table.cullstats", false);

    /** Banderas del push constant. Tienen que coincidir con las del .csh, bit a bit. (x_x) */
    private static final int CULL_OCCLUSION = 1;
    private static final int CULL_DISTANCE = 2;
    private static final int CULL_STATS_FLAG = 4;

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

    private static final int OUT_BYTES_PER_FRAME = 4 * 1024 * 1024;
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

    /**
     * Intenta dibujar esta (area, tipo) desde la tabla. Devuelve true si YA dejo el draw grabado y el
     * llamante no debe hacer nada mas; false si hay que seguir por el camino de CPU. (o_o)
     */
    public static boolean draw(VkCommandBuffer commandBuffer, ChunkArea area, TerrainRenderType renderType) {
        if (!isUsable() || commandBuffer == null || area == null) {
            return false;
        }

        // El translucido NO entra: su orden es atras->delante y aqui la lista queda por slot. (x_x)
        if (renderType == TerrainRenderType.TRANSLUCENT) {
            return false;
        }

        try {
            return drawInternal(commandBuffer, area, renderType);
        } catch (Throwable t) {
            failures++;
            Initializer.LOGGER.error("[table-draw] fallo el dibujo desde la tabla; se sigue por CPU", t);

            return false;
        }
    }

    private static boolean drawInternal(VkCommandBuffer commandBuffer, ChunkArea area,
                                        TerrainRenderType renderType) {
        int slots = area.sectionTable().slots();
        int types = area.sectionTable().types();

        if (slots <= 0) {
            return false;
        }

        StorageBuffer out = outForFrame();
        long outOffset = out.reserve(slots * COMMAND_BYTES);

        if (outOffset < 0) {
            overflows++;

            return false;
        }

        // [DELTA] (2026-10-29) YA NO se pone a cero la region de salida. Fue la red de seguridad del
        // primer encendido (un contador que dijera de mas dibujaria un comando viejo con indexCount
        // basura), pero MEDIDO costaba 30 KB de memset POR LLAMADA, y con el camino ya probado
        // (suite 34/34, 176k cajas, paisaje completo) su precio era la mitad del ahorro que venia a
        // buscar. El limite real es maxDrawCount, que se pasa al draw. (o_o)

        StorageBuffer counts = countsForFrame();
        int countIndex = reserveCount();

        if (countIndex < 0) {
            overflows++;

            return false;
        }

        // [DELTA] (2026-10-29) F5: los contadores del cull viven por frame y se ponen a cero al
        // entrar en el slot (prepareFrame), o sea UNA vez por frame, no por dispatch: lo que publica
        // la sonda es el total del frame sumando areas y capas. (o_o)
        StorageBuffer stats = statsForFrame();

        // La tabla, en VRAM (la sube si esta sucia). (o_o)
        StorageBuffer tableBuffer = area.sectionTableGpu();
        long countOffset = (long) countIndex * COUNT_STRIDE;

        // Se pone a cero DESDE LA CPU: el buffer es host-visible, asi que no hace falta un
        // vkCmdFillBuffer ni pedir TRANSFER_DST (que un StorageBuffer de HOST_MEM podria no tener). (o_o)
        counts.putInt(countIndex * COUNT_STRIDE, 0);

        FloatBuffer mvp = VRenderSystem.getMVP().buffer.asFloatBuffer();
        mvp.position(0);
        VIEW_PROJ.set(mvp);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // [DELTA] (2026-10-29) F5: la imagen de la piramide se resuelve ANTES del bind porque el
            // descriptor 4 no admite un view nulo. Si no hay imagen (driver raro, piramide no
            // construida todavia) se sigue por el camino de CPU: esta clase promete que un fallo suyo
            // no deja el terreno sin dibujar, y esa promesa se cumple en el codigo. (x_x)
            VulkanImage pyramid = pyramidFor(commandBuffer, stack);

            if (pyramid == null) {
                return false;
            }

            int gateFlags = cullFlags(pyramid);

            // [DELTA] (2026-10-29) UNA barrera para los TRES rangos de CPU->compute. Lo que la CPU
            // acaba de escribir (contador, sonda y, si hubo, la tabla) tiene que ser visible para el
            // compute; sin esto la GPU puede leer memoria vieja y salen comandos de otro frame. Tres
            // barreras seguidas serian tres viajes al driver para el mismo trabajo. (o_o)
            hostToComputeBarrier(commandBuffer, stack, tableBuffer.getId(), 0, area.sectionTable().bytes(),
                    counts.getId(), countOffset, COUNT_STRIDE,
                    stats.getId(), 0, STAT_COUNT * 4);

            pipeline.bind(commandBuffer);
            pipeline.bindResourcesCached(commandBuffer,
                    new ComputePipeline.BufferResource(tableBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(out.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(counts.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(stats.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.SamplerResource(pyramid.getImageView(), pyramid.getSampler(),
                            VK_IMAGE_LAYOUT_GENERAL));

            pushCullData(commandBuffer, stack, area, types, renderType, slots,
                    (int) (outOffset >> 2), countIndex, gateFlags);

            pipeline.dispatch(commandBuffer, (slots + WORKGROUP - 1) / WORKGROUP, 1, 1);

            // El draw lee las dos cosas que acaba de escribir el compute: tambien en UNA barrera. (o_o)
            computeToIndirectBarrier(commandBuffer, stack, out.getId(), outOffset,
                    (long) slots * COMMAND_BYTES, counts.getId(), countOffset, COUNT_STRIDE);

            vkCmdDrawIndexedIndirectCount(commandBuffer, out.getId(), outOffset,
                    counts.getId(), countOffset, slots, COMMAND_BYTES);
        }

        calls++;

        // [DELTA] (2026-10-29) Linea periodica: cuantos draws van por el camino nuevo tiene que estar
        // EN EL LOG del brazo. Si no aparece, "F4-B corre" es una suposicion y no un dato. (o_o)
        if (calls % 4096 == 0) {
            Initializer.LOGGER.info("[table-draw] {}", describe());
        }

        if (!loggedFirst) {
            loggedFirst = true;
            Initializer.LOGGER.info("[table-draw] primer draw desde la tabla: slots={} tipos={} tipo={}",
                    slots, types, renderType);

            // [DELTA] (2026-10-29) F5: L9 en acto. Un brazo de A/B se distingue por lo que DICE su
            // log, no por lo que uno recuerda haber puesto en la linea de comandos. Si esta linea no
            // aparece en el log del brazo, el cull de verdad no corrio y no hay nada que comparar.
            Initializer.LOGGER.info(
                    "[table-cull] puertas: occlusion={} lod={} stats={} radioFino={}m radioGrueso={}m solape={}m",
                    OCCLUSION, LOD_DISTANCE, CULL_STATS,
                    Math.sqrt(NEAR_SQ), Math.sqrt(FAR_SQ), LOD_SOLAPE);
        }

        return true;
    }

    private static void pushCullData(VkCommandBuffer commandBuffer, MemoryStack stack, ChunkArea area,
                                     int types, TerrainRenderType renderType, int slots,
                                     int outBaseUint, int countIndex, int cullFlags) {
        ByteBuffer push = stack.malloc(PUSH_BYTES);

        // 32 B fijos del formato del comando + 4 de banderas se copian VERBATIM en el kernel. (o_o)
        VIEW_PROJ.get(0, push);

        // Origen del area RELATIVO A LA CAMARA, igual que el terreno se dibuja (terrain.vsh). (x_x)
        float camX = TableCull.cameraX();
        float camY = TableCull.cameraY();
        float camZ = TableCull.cameraZ();
        var origin = area.getPosition();

        push.putFloat(64, origin.x - camX);
        push.putFloat(68, origin.y - camY);
        push.putFloat(72, origin.z - camZ);
        push.putFloat(76, slots);

        push.putInt(80, types);
        push.putInt(84, outBaseUint);
        push.putInt(88, countIndex);
        push.putInt(92, renderType.ordinal());

        // [DELTA] (2026-10-29) F5: el bloque nuevo. Mismo ORDEN y mismo tamano que el .csh; si se
        // desalinea, OpenCL/Vulkan no se queja y el kernel lee un umbral que es un ancho de piramide.
        // Ese es el modo de fallo silencioso de un push constant y por eso el layout se copia a mano
        // en los dos lados con el comentario de los offsets en ambos. (x_x)
        push.putFloat(96, NEAR_SQ);
        push.putFloat(100, FAR_SQ);
        push.putFloat(104, HiZPyramid.getWidth());
        push.putFloat(108, HiZPyramid.getHeight());

        push.putInt(112, cullFlags);
        push.putInt(116, HiZPyramid.getMipCount());
        push.putInt(120, 0);
        push.putInt(124, Float.floatToRawIntBits(DEPTH_BIAS));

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
            if (pyramid != null && HiZPyramid.isReady() && HiZPyramid.getMipCount() > 0) {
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

    /** Una barrera con TRES rangos: mismo viaje al driver para el triple de trabajo. (o_o) */
    private static void hostToComputeBarrier(VkCommandBuffer commandBuffer, MemoryStack stack,
                                             long bufferA, long offsetA, long sizeA,
                                             long bufferB, long offsetB, long sizeB,
                                             long bufferC, long offsetC, long sizeC) {
        VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(3, stack);

        for (int i = 0; i < 3; i++) {
            VkBufferMemoryBarrier entry = barrier.get(i);
            entry.sType$Default();
            entry.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            entry.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            entry.srcAccessMask(VK_ACCESS_HOST_WRITE_BIT);
            entry.dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }

        barrier.get(0).buffer(bufferA).offset(offsetA).size(sizeA);
        barrier.get(1).buffer(bufferB).offset(offsetB).size(sizeB);
        barrier.get(2).buffer(bufferC).offset(offsetC).size(sizeC);

        vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_HOST_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, barrier, null);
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

            for (int i = 0; i < frames; i++) {
                outBuffers[i] = new StorageBuffer(OUT_BYTES_PER_FRAME, MemoryTypes.HOST_MEM);
                countBuffers[i] = new StorageBuffer(COUNT_BYTES_PER_FRAME, MemoryTypes.HOST_MEM);
                statBuffers[i] = new StorageBuffer(STAT_BYTES, MemoryTypes.HOST_MEM);
            }

            lastFrame = -1;
        }

        int frame = Renderer.getCurrentFrame();

        if (frame != lastFrame) {
            outBuffers[frame].reset();
            countBuffers[frame].reset();
            countUsed[frame] = 0;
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
                            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
                    },
                    PUSH_BYTES);

            return true;
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[table-draw] no se pudo crear el pipeline de cull", t);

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
            statBuffers[prev].readInto(statReadback, STAT_COUNT * 4);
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
