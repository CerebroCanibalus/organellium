// [DELTA] L1 (2026-10-19): LA VERIFICACION de L1 -- sube la grilla y la hace LEER por un compute.
// Ver docs/plans/luz-fases.md.
//
// QUE HACE, EN ORDEN:
//   1) Refresca unos pocos slots de la caja (incremental, round-robin) => la grilla sigue el mundo
//      sin pagar 256 secciones x 4096 bloques en un frame.
//   2) Sube el buffer entero (128 KB de memcpy: ~10 us, contra un frame de 16 ms = 0,06%).
//   3) [solo con el flag de sonda] dispara el compute, y UN CICLO DE FRAMES despues lee el resultado
//      y lo compara contra el checksum de la CPU. Si coinciden, los bytes llegaron INTACTOS.
//
// POR QUE "UN CICLO DE FRAMES DESPUES" Y NO EN EL ACTO: leer inmediatamente despues de disparar lee
// basura -- la GPU todavia no ejecuto. Con N frames en vuelo, cuando el indice de frame vuelve al
// mismo valor el trabajo de ese frame ya termino. Es la sincronizacion mas barata que existe y no
// necesita vkQueueWaitIdle (que frenaria el frame entero).
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_HOST_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_HOST_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;

public final class VoxelOccupancyProbe {

    private static final int WORKGROUP = 64;
    private static final int FLOATS_PER_SLOT = 3;
    private static final int RESULT_BYTES = VoxelOccupancyBuffer.SLOTS * FLOATS_PER_SLOT * Integer.BYTES;

    /** Sonda de verificacion: default OFF (es una comprobacion, no una feature de produccion). */
    public static final boolean PROBE = Boolean.getBoolean("organellium.light.occupancy.probe");

    /**
     * [DELTA] L2 (2026-10-19): SOMBRA REAL (march de voxeles). Kill-switch con el patron `?` del
     * proyecto: default TRUE (para poder verla) y `-Dorganellium.light.shadow=false` la apaga.
     *
     * <p>Encendida cuesta 1 texelFetch por bloque de distancia y por fuente con aporte: es el termino
     * mas caro de la luz y por eso tiene interruptor propio. Apagada, el fragment queda EXACTAMENTE
     * como estaba (el guard del shader mira {@code u_OrgGrid.w}).
     */
    public static final boolean SHADOW =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.shadow", "true"));

    /** Slots refrescados por frame. 256/64 = 4 => la caja entera se refresca en ~1 segundo a 60 fps. */
    private static final int SLOTS_PER_FRAME =
            Integer.getInteger("organellium.light.occupancy.slotsPerFrame", 4);

    private static ComputePipeline pipeline;
    private static boolean pipelineFailed;
    private static StorageBuffer result;

    private static final ByteBuffer READBACK =
            ByteBuffer.allocateDirect(RESULT_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    /**
     * Frames que faltan para poder leer el resultado.
     *
     * <p>Antes esto era {@code Renderer.getCurrentFrame() == dispatchFrame}, asumiendo que el indice
     * de frame VUELVE al mismo valor (frames en vuelo). Medido: la sonda disparaba, no habia excepcion
     * y el readback NUNCA ocurria => la suposicion era falsa (ese indice no vuelve, o no vuelve como
     * se creia). Un contador no depende de la semantica del indice: despues de {@code getFramesNum()}
     * frames, el frame que disparo ya paso su fence y la escritura de la GPU es visible.
     */
    private static int framesToReadback = -1;

    /** Checksum de lo que se SUBIO en el dispatch pendiente (no el de "ahora": el staging cambia). */
    private static long[] dispatchChecksum;
    private static long probes;
    private static long mismatches;

    /**
     * Traza del PRIMER tick, con el estado de cada gate.
     *
     * <p>Existe por una razon medida: la primera corrida de la sonda no logueo NADA, y "el flag no
     * llego", "el command buffer es null" y "no esta grabando" se ven <b>identico</b> en el log
     * (silencio). Es el mismo error que el proyecto ya pago con la luz en el camino que no se dibuja:
     * sin una linea que diga cual gate corto, no hay diagnostico, solo una ausencia. (o_o)
     */
    private static boolean tracedGate;

    private VoxelOccupancyProbe() {
    }

    /**
     * El trabajo por frame: refresco + subida (+ sonda si el flag esta encendido).
     *
     * @param cb command buffer del frame (fuera de render pass: este metodo lo suspende y lo reanuda)
     */
    public static void tick(VkCommandBuffer cb) {
        if (!tracedGate) {
            tracedGate = true;
            Initializer.LOGGER.info("[OccupancyProbe] primer tick: enabled={} probe={} cb={} recording={} "
                            + "nivel={} slotsPerFrame={}",
                    VoxelOccupancy.ENABLED, PROBE, cb != null, Renderer.isRecording(),
                    Minecraft.getInstance().level != null, SLOTS_PER_FRAME);
        }
        if (!VoxelOccupancy.ENABLED || cb == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        VoxelOccupancy.setViewer(mc.player.getX(), mc.player.getY(), mc.player.getZ());
        Renderer renderer = Renderer.getInstance();
        if (renderer == null || !Renderer.isRecording()) {
            return;
        }

        // La subida (vkCmdCopyBuffer) y el dispatch NO pueden ir dentro de un render pass. Es el mismo
        // patron que usa el vendor en LodCulling.prepare: suspender, hacer, reanudar.
        boolean suspended = renderer.getBoundRenderPass() != null;
        if (suspended) {
            renderer.endRenderPass();
        }
        try {
            // 1) LEER PRIMERO el resultado de un dispatch ANTERIOR (ya paso su fence).
            if (framesToReadback > 0) {
                framesToReadback--;
                if (framesToReadback == 0) {
                    readback();
                }
            }
            int sx = SectionPos.blockToSectionCoord(mc.player.getBlockX());
            int sy = SectionPos.blockToSectionCoord(mc.player.getBlockY());
            int sz = SectionPos.blockToSectionCoord(mc.player.getBlockZ());
            VoxelOccupancyBuffer.tick(mc.level, sx, sy, sz, cb, SLOTS_PER_FRAME);
            // [DELTA] C1c (2026-10-19): los EMISORES por seccion, en el MISMO tick y DESPUES: comparten
            // el recorrido por seccion y el origen de la caja lo acaba de fijar `ensureAnchor`. El orden
            // importa -- antes del tick, la caja podria ser la vieja y los emisores quedarian corridos.
            SectionEmitters.tick(mc.level, VoxelOccupancyBuffer.originSx(), VoxelOccupancyBuffer.originSy(),
                    VoxelOccupancyBuffer.originSz(), cb, SLOTS_PER_FRAME);
            // [DELTA] L2 (2026-10-19): la MISMA grilla, ahora tambien como TEXTURA para el DDA del
            // fragment. No hay conversion: el staging (4 bytes por palabra) ES el contenido de la
            // textura R8G8B8A8_UINT (4 bytes por texel). El SSBO sirve al compute; el fragment del
            // terreno NO puede leer storage buffers (el camino grafico no los declara).
            VoxelOccupancyTexture.upload(VoxelOccupancyBuffer.staging());
            Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
            VoxelOccupancyTexture.setOrigin(
                    VoxelOccupancyBuffer.originSx() * 16.0,
                    VoxelOccupancyBuffer.originSy() * 16.0,
                    VoxelOccupancyBuffer.originSz() * 16.0,
                    cam.x, cam.y, cam.z, SHADOW);
            // 2) DESPUES disparar -- pero SOLO si no hay una lectura pendiente.
            //
            // MEDIDO (costo 2 corridas): disparar cada frame REINICIA el contador a N, asi que va
            // N-1, N, N-1, N... y NUNCA llega a cero => el readback no ocurre JAMAS. Sintoma: la sonda
            // disparaba, no habia excepcion y no habia ninguna linea. El ciclo correcto es
            // disparo -> N frames -> LECTURA -> disparo de nuevo. (o_O)
            if (PROBE && framesToReadback <= 0) {
                dispatch(cb);
            }
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[OccupancyProbe] tick fallo", t);
        } finally {
            if (suspended) {
                renderer.getMainPass().rebindMainTarget();
            }
        }
    }

    private static boolean ensurePipeline() {
        if (pipeline != null) {
            return true;
        }
        if (pipelineFailed) {
            return false;
        }
        try {
            if (VoxelOccupancyBuffer.SLOTS != 256) {
                // El shader hardcodea SLOTS=256. Si la caja cambia, hay que cambiarlo en los DOS
                // lados; fallar fuerte y temprano es mejor que leer fuera de rango en silencio.
                throw new IllegalStateException("SLOTS=" + VoxelOccupancyBuffer.SLOTS
                        + " pero occupancy_probe.csh hardcodea 256");
            }
            pipeline = new ComputePipeline("basic/occupancy_probe/occupancy_probe",
                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                    0);
            return true;
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[OccupancyProbe] no se pudo crear el pipeline", t);
            return false;
        }
    }

    private static void dispatch(VkCommandBuffer cb) {
        if (!ensurePipeline()) {
            return;
        }
        if (result == null) {
            result = new StorageBuffer(RESULT_BYTES, net.vulkanmod.vulkan.memory.MemoryTypes.HOST_MEM);
        }
        StorageBuffer grid = VoxelOccupancyBuffer.buffer();

        // [DELTA] L1: BARRERA entre la subida (transferencia) y el compute.
        //
        // MEDIDO (costo 1 corrida): sin esta barrera el compute leyo TODO CEROS --
        //   gpu=(sum=0, bits=0, nonZero=0)  cpu=(sum=2102177043282, bits=15552, nonZero=512)
        // o sea: los datos existian, a un memcpy de distancia, y la GPU no los vio. NO es un detalle
        // de rendimiento: una escritura por transferencia NO es visible a un shader hasta que una
        // barrera lo declare. Es requisito de Vulkan, y su ausencia se ve como ceros, no como error.
        try (MemoryStack stack = stackPush()) {
            VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(barrier.get(0), grid.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, barrier, null);

            pipeline.bind(cb);
            pipeline.bindResources(cb,
                    new ComputePipeline.BufferResource(grid.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(result.getId(), 0, VK_WHOLE_SIZE));
            pipeline.dispatch(cb, VoxelOccupancyBuffer.SLOTS / WORKGROUP, 1, 1);

            // Y la simetrica: lo que el compute ESCRIBIO tiene que ser visible a la LECTURA DE LA CPU
            // (que es un memcpy del buffer mapeado). Sin esto la lectura puede tomar el valor viejo.
            VkBufferMemoryBarrier.Buffer outBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier(outBarrier.get(0), result.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_SHADER_WRITE_BIT, VK_ACCESS_HOST_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_HOST_BIT, 0, null, outBarrier, null);
        }
        // Un ciclo COMPLETO de frames: mas es esperar de mas, menos es leer antes de que la GPU escriba.
        framesToReadback = Math.max(1, Renderer.getFramesNum());
        // Y el checksum se toma ACA, no en la lectura: el staging sigue refrescandose cada frame, asi
        // que comparar contra el de "ahora" daria un desajuste FALSO aunque el transporte sea perfecto.
        // Se compara contra lo que se subio, que es lo unico que tiene sentido.
        dispatchChecksum = VoxelOccupancyBuffer.checksum();
    }

    /** Estructura de barrera de buffer: misma forma que usa el vendor en LodCulling.fillBufferBarrier. */
    private static void fillBarrier(VkBufferMemoryBarrier barrier, long buffer, long offset, long size,
                                    int srcAccess, int dstAccess) {
        barrier.sType$Default();
        barrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.buffer(buffer);
        barrier.offset(offset);
        barrier.size(size);
        barrier.srcAccessMask(srcAccess);
        barrier.dstAccessMask(dstAccess);
    }

    /** Compara el checksum de la GPU contra el de la CPU. Es LA verificacion de L1. */
    private static void readback() {
        result.readInto(READBACK, RESULT_BYTES);
        READBACK.rewind();
        // La suma de los parciales tambien en 32 bits: el shader escribe un `uint` por slot (con
        // vuelta) y sumarlos en 64 bits daria otro numero. Misma aritmetica en los DOS lados o no es
        // una comparacion.
        int gpuSum32 = 0;
        long gpuBits = 0L;
        long gpuNonZero = 0L;
        for (int i = 0; i < VoxelOccupancyBuffer.SLOTS; i++) {
            gpuSum32 += READBACK.getInt();
            gpuBits += Integer.toUnsignedLong(READBACK.getInt());
            gpuNonZero += Integer.toUnsignedLong(READBACK.getInt());
        }
        long gpuSum = Integer.toUnsignedLong(gpuSum32);
        long[] cpu = dispatchChecksum != null ? dispatchChecksum : VoxelOccupancyBuffer.checksum();
        probes++;
        boolean ok = cpu[0] == gpuSum && cpu[1] == gpuBits && cpu[2] == gpuNonZero;
        if (!ok) {
            mismatches++;
            // Se loguea el PRIMERO y despues uno cada 600: un desajuste permanente no debe inundar el
            // log, pero tampoco debe poder desaparecer sin que nadie lo vea.
            if (mismatches == 1 || mismatches % 600 == 0) {
                Initializer.LOGGER.warn("[OccupancyProbe] DESAJUSTE gpu=(sum={}, bits={}, nonZero={}) "
                                + "cpu=(sum={}, bits={}, nonZero={}) -- los bytes NO llegaron intactos",
                        gpuSum, gpuBits, gpuNonZero, cpu[0], cpu[1], cpu[2]);
            }
        } else if (probes == 1 || probes % 600 == 0) {
            Initializer.LOGGER.info("[OccupancyProbe] OK: la GPU LEYO la grilla. sum={} bits={} "
                            + "palabrasNoCero={} sondas={} origen=({},{},{}) {}",
                    gpuSum, gpuBits, gpuNonZero, probes,
                    VoxelOccupancyBuffer.originSx(), VoxelOccupancyBuffer.originSy(),
                    VoxelOccupancyBuffer.originSz(), VoxelOccupancyBuffer.stats());
        }
    }

    public static String stats() {
        return "sonda grilla: disparos=" + probes + " desajustes=" + mismatches
                + " framesParaLeer=" + framesToReadback + " pipeline=" + (pipeline != null);
    }
}
