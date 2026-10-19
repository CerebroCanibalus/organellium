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
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;

public final class VoxelOccupancyProbe {

    private static final int WORKGROUP = 64;
    private static final int FLOATS_PER_SLOT = 3;
    private static final int RESULT_BYTES = VoxelOccupancyBuffer.SLOTS * FLOATS_PER_SLOT * Integer.BYTES;

    /** Sonda de verificacion: default OFF (es una comprobacion, no una feature de produccion). */
    public static final boolean PROBE = Boolean.getBoolean("organellium.light.occupancy.probe");

    /** Slots refrescados por frame. 256/64 = 4 => la caja entera se refresca en ~1 segundo a 60 fps. */
    private static final int SLOTS_PER_FRAME =
            Integer.getInteger("organellium.light.occupancy.slotsPerFrame", 4);

    private static ComputePipeline pipeline;
    private static boolean pipelineFailed;
    private static StorageBuffer result;

    private static final ByteBuffer READBACK =
            ByteBuffer.allocateDirect(RESULT_BYTES).order(ByteOrder.LITTLE_ENDIAN);

    private static int dispatchFrame = -1;
    private static boolean awaiting;
    private static long probes;
    private static long mismatches;

    private VoxelOccupancyProbe() {
    }

    /**
     * El trabajo por frame: refresco + subida (+ sonda si el flag esta encendido).
     *
     * @param cb command buffer del frame (fuera de render pass: este metodo lo suspende y lo reanuda)
     */
    public static void tick(VkCommandBuffer cb) {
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
            // 1) LEER PRIMERO el resultado del dispatch anterior (un ciclo de frames despues).
            if (awaiting && Renderer.getCurrentFrame() == dispatchFrame) {
                readback();
            }
            int sx = SectionPos.blockToSectionCoord(mc.player.getBlockX());
            int sy = SectionPos.blockToSectionCoord(mc.player.getBlockY());
            int sz = SectionPos.blockToSectionCoord(mc.player.getBlockZ());
            VoxelOccupancyBuffer.tick(mc.level, sx, sy, sz, cb, SLOTS_PER_FRAME);
            // 2) DESPUES disparar (deja `awaiting` armado para el proximo ciclo).
            if (PROBE) {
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
        pipeline.bind(cb);
        pipeline.bindResources(cb,
                new ComputePipeline.BufferResource(grid.getId(), 0, VK_WHOLE_SIZE),
                new ComputePipeline.BufferResource(result.getId(), 0, VK_WHOLE_SIZE));
        pipeline.dispatch(cb, VoxelOccupancyBuffer.SLOTS / WORKGROUP, 1, 1);
        dispatchFrame = Renderer.getCurrentFrame();
        awaiting = true;
    }

    /** Compara el checksum de la GPU contra el de la CPU. Es LA verificacion de L1. */
    private static void readback() {
        awaiting = false;
        result.readInto(READBACK, RESULT_BYTES);
        READBACK.rewind();
        long gpuSum = 0L;
        long gpuBits = 0L;
        long gpuNonZero = 0L;
        for (int i = 0; i < VoxelOccupancyBuffer.SLOTS; i++) {
            gpuSum += Integer.toUnsignedLong(READBACK.getInt());
            gpuBits += Integer.toUnsignedLong(READBACK.getInt());
            gpuNonZero += Integer.toUnsignedLong(READBACK.getInt());
        }
        long[] cpu = VoxelOccupancyBuffer.checksum();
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
                + " esperando=" + awaiting + " pipeline=" + (pipeline != null);
    }
}
