// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.ChunkArea;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import org.joml.Matrix4f;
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

    /** F4-B: dibujar leyendo la tabla y el contador de la GPU. (o_o) */
    public static final boolean ENABLED = bool("organellium.render.table.draw", false);

    private static final int OUT_BYTES_PER_FRAME = 4 * 1024 * 1024;
    private static final int COUNT_BYTES_PER_FRAME = 64 * 1024;
    private static final int COUNT_STRIDE = 4;
    private static final int WORKGROUP = 64;
    private static final int PUSH_BYTES = 96;
    private static final int COMMAND_BYTES = 20;

    private static ComputePipeline pipeline;
    private static boolean pipelineFailed;

    private static StorageBuffer[] outBuffers;
    private static StorageBuffer[] countBuffers;
    private static int[] countUsed;
    private static int lastFrame = -1;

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
            // [DELTA] (2026-10-29) UNA barrera para los DOS rangos de CPU->compute. Lo que la CPU acaba
            // de escribir (contador y, si hubo, la tabla) tiene que ser visible para el compute; sin
            // esto la GPU puede leer memoria vieja y salen comandos de otro frame. Dos barreras iguales
            // seguidas son dos viajes al driver para el mismo trabajo. (o_o)
            hostToComputeBarrier(commandBuffer, stack, tableBuffer.getId(), 0, area.sectionTable().bytes(),
                    counts.getId(), countOffset, COUNT_STRIDE);

            pipeline.bind(commandBuffer);
            pipeline.bindResourcesCached(commandBuffer,
                    new ComputePipeline.BufferResource(tableBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(out.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(counts.getId(), 0, VK_WHOLE_SIZE));

            pushCullData(commandBuffer, stack, area, types, renderType, slots,
                    (int) (outOffset >> 2), countIndex);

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
        }

        return true;
    }

    private static void pushCullData(VkCommandBuffer commandBuffer, MemoryStack stack, ChunkArea area,
                                     int types, TerrainRenderType renderType, int slots,
                                     int outBaseUint, int countIndex) {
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

        pipeline.pushConstants(commandBuffer, push);
    }

    /** Una barrera con DOS rangos: mismo viaje al driver para el doble de trabajo. (o_o) */
    private static void hostToComputeBarrier(VkCommandBuffer commandBuffer, MemoryStack stack,
                                             long bufferA, long offsetA, long sizeA,
                                             long bufferB, long offsetB, long sizeB) {
        VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(2, stack);

        for (int i = 0; i < 2; i++) {
            VkBufferMemoryBarrier entry = barrier.get(i);
            entry.sType$Default();
            entry.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            entry.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            entry.srcAccessMask(VK_ACCESS_HOST_WRITE_BIT);
            entry.dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        }

        barrier.get(0).buffer(bufferA).offset(offsetA).size(sizeA);
        barrier.get(1).buffer(bufferB).offset(offsetB).size(sizeB);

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
            }

            outBuffers = new StorageBuffer[frames];
            countBuffers = new StorageBuffer[frames];
            countUsed = new int[frames];

            for (int i = 0; i < frames; i++) {
                outBuffers[i] = new StorageBuffer(OUT_BYTES_PER_FRAME, MemoryTypes.HOST_MEM);
                countBuffers[i] = new StorageBuffer(COUNT_BYTES_PER_FRAME, MemoryTypes.HOST_MEM);
            }

            lastFrame = -1;
        }

        int frame = Renderer.getCurrentFrame();

        if (frame != lastFrame) {
            outBuffers[frame].reset();
            countBuffers[frame].reset();
            countUsed[frame] = 0;
            lastFrame = frame;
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
        return String.format("draws=%d desbordes=%d fallos=%d", calls, overflows, failures);
    }

    private static boolean bool(String key, boolean defaultValue) {
        String value = System.getProperty(key);

        return value == null ? defaultValue : Boolean.parseBoolean(value);
    }
}
