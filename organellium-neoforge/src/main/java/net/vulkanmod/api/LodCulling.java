package net.vulkanmod.api;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.HiZPyramid;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.Buffer;
import net.vulkanmod.vulkan.memory.IndirectBuffer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public final class LodCulling {

    public static final int FLAG_OCCLUSION = 1;
    public static final int FLAG_COMPACT = 2;

    public static final int AABB_STRIDE_BYTES = 32;
    public static final int INDIRECT_COMMAND_BYTES = 20;

    /**
     * [DELTA] (2026-10-31) LA COBERTURA MEDIDA: dos floats por celda (ancho y alto de su caja
     * proyectada, en PIXELES). El CPU se queda con el mayor de los dos. Ver el `.csh`. (o_-)
     */
    public static final int COVERAGE_STRIDE_BYTES = 8;

    private static final int WORKGROUP_SIZE = 64;
    private static final int PUSH_SIZE = 112;
    // [DELTA] MERMA (2026-12-23) item 1024: 2 MB (65.536 cajas por frame) para que la vista de
    // 1024 chunks (miles de teselas en el frustum, varios lotes) no redimensione a media lista. (o_-)
    private static final int AABB_BUFFER_BYTES = 2_097_152;
    private static final float DEPTH_BIAS = 1.0e-4f;

    /**
     * [DELTA] (2026-10-31) CELDAS DE COBERTURA POR FRAME.
     *
     * <p>Una celda son 8 B (dos floats) y un frame tiene a lo sumo unos cientos (el LOD del almacen
     * dibuja decenas de columnas y el externo otras tantas). 4.096 celdas son 32 KB por frame en
     * memoria de HOST: nada, y deja tres ordenes de magnitud de colchon. (o_-)</p>
     */
    // [DELTA] MERMA (2026-12-23) item 1024: 65.536 celdas/frame (512 KB en HOST) para medir la
    // cobertura de varios lotes de la vista de 1024 chunks sin quedarse corto. (o_-)
    private static final int COVERAGE_CAPACITY =
            Math.max(256, Integer.getInteger("organellium.lod.cobertura.max", 65_536));
    private static final int COVERAGE_BUFFER_BYTES = COVERAGE_CAPACITY * COVERAGE_STRIDE_BYTES;

    private static ComputePipeline cullPipeline;
    private static boolean pipelineFailed;

    private static StorageBuffer[] aabbBuffers;
    private static int lastAabbFrame = -1;

    // [DELTA] (2026-10-31) EL ANILLO DE COBERTURA. Uno por frame en vuelo, mapeado y COHERENTE: el
    // compute escribe ahi mismo y el CPU lo lee al principio del frame siguiente (cuando el fence de
    // ESE slot ya se espero, `Renderer` linea 234 antes de `onFrameBegin`). Es el patron de
    // `DepthSnapshot` y por eso no hace falta ni staging ni copia de vuelta. (o_-)
    private static StorageBuffer[] coverageBuffers;
    private static java.nio.FloatBuffer[] coverageViews;
    private static int[] coverageCounts;
    private static int lastCoverageFrame = -1;
    private static int coverageCursor;
    private static float[] coverageScratch = new float[0];

    private LodCulling() {
    }

    public static boolean isAvailable() {
        return ensurePipeline();
    }

    public static void writeAabb(ByteBuffer target, float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        target.putFloat(minX).putFloat(minY).putFloat(minZ).putFloat(0.0f)
                .putFloat(maxX).putFloat(maxY).putFloat(maxZ).putFloat(0.0f);
    }

    public static StorageBuffer getAabbBuffer() {
        prepareAabbFrame();
        return aabbBuffers[Renderer.getCurrentFrame()];
    }

    public static long uploadAabbs(ByteBuffer aabbData) {
        prepareAabbFrame();
        StorageBuffer buffer = aabbBuffers[Renderer.getCurrentFrame()];
        buffer.recordCopyCmd(aabbData);
        return buffer.getOffset();
    }

    /**
     * [DELTA] (2026-10-31) APARTA EL HUECO DE LA COBERTURA DE UN LOTE.
     *
     * <p>Se reserva ANTES del despacho porque el kernel necesita saber DONDE escribir (va en
     * `pyramid.w`), y se reserva en un cursor por frame: un frame puede tener varios lotes (cambio
     * de arena, tope de celdas por lote) y cada uno escribe detras del anterior. (o_-)</p>
     *
     * @return el indice de la primera celda, o -1 si no cabe (entonces ese lote no se mide)
     */
    public static int reserveCoverage(int cells) {
        prepareCoverageFrame();

        if (cells <= 0 || coverageCursor + cells > COVERAGE_CAPACITY) {
            return -1;
        }

        int base = coverageCursor;
        coverageCursor += cells;
        coverageCounts[Renderer.getCurrentFrame()] = coverageCursor;

        return base;
    }

    /** [DELTA] (2026-10-31) DESHACE UNA RESERVA: el despacho fallo y no escribio nada. (x_x) */
    public static void releaseCoverage(int cells) {
        if (coverageCounts == null || cells <= 0) {
            return;
        }

        coverageCursor = Math.max(0, coverageCursor - cells);
        int frame = Renderer.getCurrentFrame();

        if (frame >= 0 && frame < coverageCounts.length) {
            coverageCounts[frame] = coverageCursor;
        }
    }

    /** [DELTA] (2026-10-31) Celdas de cobertura escritas en ESTE slot de frame. (o_-) */
    public static int coverageCount(int frame) {
        if (coverageCounts == null || frame < 0 || frame >= coverageCounts.length) {
            return 0;
        }

        return coverageCounts[frame];
    }

    /**
     * [DELTA] (2026-10-31) LA COBERTURA MEDIDA DEL FRAME EN CURSO (dos floats por celda).
     *
     * <p>Se lee del slot del frame actual al PRINCIPIO del frame: el contenido es el de la ultima
     * vez que se uso ESE slot, o sea `framesNum` frames atras, y su fence ya se espero. Un frame de
     * latencia es invisible aqui (el terreno no se mueve y el nivel solo cambia en los bordes).</p>
     *
     * <p>El array devuelto es REUSABLE (no se copia por frame): el llamante lo consume en el acto.</p>
     *
     * @return los floats o `null` si no hay medida
     */
    public static float[] readCoverage(int cells) {
        if (coverageViews == null || cells <= 0) {
            return null;
        }

        int frame = Renderer.getCurrentFrame();

        if (frame < 0 || frame >= coverageViews.length) {
            return null;
        }

        int n = Math.min(cells, COVERAGE_CAPACITY);

        if (coverageScratch.length < n * 2) {
            coverageScratch = new float[n * 2];
        }

        java.nio.FloatBuffer vista = coverageViews[frame];
        vista.position(0);
        vista.get(coverageScratch, 0, n * 2);

        return coverageScratch;
    }

    /** [DELTA] (2026-10-31) La capacidad del buffer de cobertura, en celdas. (o_-) */
    public static int coverageCapacity() {
        return COVERAGE_CAPACITY;
    }

    public static boolean prepare(VkCommandBuffer commandBuffer, Buffer aabbBuffer, long aabbOffset,
                                  IndirectBuffer indirectBuffer, long indirectOffset, int drawCount,
                                  Matrix4f viewProj, int flags, int coverageBase) {
        if (drawCount <= 0 || commandBuffer == null || aabbBuffer == null || indirectBuffer == null
                || viewProj == null || !ensurePipeline()) {
            return false;
        }

        Renderer renderer = Renderer.getInstance();
        if (renderer == null || !Renderer.isRecording()) {
            return false;
        }

        boolean suspended = renderer.getBoundRenderPass() != null;
        if (suspended) {
            renderer.endRenderPass();
        }

        prepareCoverageFrame();

        // [DELTA] CULLING 2.0 F6 (2026-12-20): declara la fuente y no ocluye sin sello del frame. (o_-)
        net.vulkanmod.render.culling.FrameDepth.usar("lod_cull",
                net.vulkanmod.render.culling.FrameDepth.Fuente.FRAME_DEPTH,
                "cull GPU del LOD lee HiZPyramid publicada en FrameDepth");
        try (MemoryStack stack = stackPush()) {
            int effectiveFlags = flags & ~FLAG_COMPACT;

            VulkanImage pyramidImage = HiZPyramid.getSampleImage();
            if (pyramidImage == null) {
                pyramidImage = HiZPyramid.getOrCreateFallback(commandBuffer, stack);
                effectiveFlags &= ~FLAG_OCCLUSION;
            } else if (!HiZPyramid.isReady()
                    || !net.vulkanmod.render.culling.FrameDepth.esDelFrame(Renderer.getCurrentFrame())) {
                effectiveFlags &= ~FLAG_OCCLUSION;
            }

            cullPipeline.bind(commandBuffer);
            cullPipeline.bindResources(commandBuffer,
                    new ComputePipeline.BufferResource(aabbBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(indirectBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(indirectBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(indirectBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.SamplerResource(pyramidImage.getImageView(), pyramidImage.getSampler(),
                            VK_IMAGE_LAYOUT_GENERAL),
                    new ComputePipeline.BufferResource(coverageBuffers[Renderer.getCurrentFrame()].getId(),
                            0, VK_WHOLE_SIZE));

            pushCullData(commandBuffer, stack, viewProj, drawCount, effectiveFlags,
                    (int) (indirectOffset >> 2), (int) (aabbOffset / AABB_STRIDE_BYTES), 0, 0,
                    coverageBase);

            cullPipeline.dispatch(commandBuffer, (drawCount + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE, 1, 1);

            indirectReadBarrier(commandBuffer, stack, indirectBuffer.getId(), indirectOffset,
                    (long) drawCount * INDIRECT_COMMAND_BYTES);

            // [DELTA] (2026-10-31) Y LA COBERTURA, DE COMPUTE A HOST: sin esta barrera el CPU
            // puede leer el buffer antes de que el compute lo haya escrito (y la medida saldria
            // del frame anterior sin avisar). (x_x)
            if (coverageBase >= 0) {
                hostReadBarrier(commandBuffer, stack,
                        coverageBuffers[Renderer.getCurrentFrame()].getId(),
                        (long) coverageBase * COVERAGE_STRIDE_BYTES,
                        (long) drawCount * COVERAGE_STRIDE_BYTES);
            }

            return true;
        } catch (Throwable t) {
            Initializer.LOGGER.error("[LodCulling] prepare failed", t);
            return false;
        } finally {
            if (suspended) {
                renderer.getMainPass().rebindMainTarget();
            }
        }
    }

    public static boolean prepareCompact(VkCommandBuffer commandBuffer, Buffer aabbBuffer, long aabbOffset,
                                         Buffer srcCommands, long srcOffset, Buffer dstCommands, long dstOffset,
                                         Buffer countBuffer, long countOffset, int drawCount,
                                         Matrix4f viewProj, int flags) {
        return prepareCompact(commandBuffer, aabbBuffer, aabbOffset, srcCommands, srcOffset,
                dstCommands, dstOffset, countBuffer, countOffset, drawCount, viewProj, flags, -1);
    }

    /**
     * [DELTA] MERMA (2026-12-23) item 5: igual, pero midiendo la cobertura de cada celda en
     * `coverageBase` (>= 0) ademas de compactar: mismo kernel que el camino sin compactar. (o_-)
     */
    public static boolean prepareCompact(VkCommandBuffer commandBuffer, Buffer aabbBuffer, long aabbOffset,
                                         Buffer srcCommands, long srcOffset, Buffer dstCommands, long dstOffset,
                                         Buffer countBuffer, long countOffset, int drawCount,
                                         Matrix4f viewProj, int flags, int coverageBase) {
        if (drawCount <= 0 || commandBuffer == null || aabbBuffer == null || srcCommands == null
                || dstCommands == null || countBuffer == null || viewProj == null || !ensurePipeline()) {
            return false;
        }

        Renderer renderer = Renderer.getInstance();
        if (renderer == null || !Renderer.isRecording()) {
            return false;
        }

        boolean suspended = renderer.getBoundRenderPass() != null;
        if (suspended) {
            renderer.endRenderPass();
        }

        prepareCoverageFrame();

        net.vulkanmod.render.culling.FrameDepth.usar("lod_cull",
                net.vulkanmod.render.culling.FrameDepth.Fuente.FRAME_DEPTH,
                "cull GPU del LOD lee HiZPyramid publicada en FrameDepth");
        try (MemoryStack stack = stackPush()) {
            int effectiveFlags = flags | FLAG_COMPACT;

            VulkanImage pyramidImage = HiZPyramid.getSampleImage();
            if (pyramidImage == null) {
                pyramidImage = HiZPyramid.getOrCreateFallback(commandBuffer, stack);
                effectiveFlags &= ~FLAG_OCCLUSION;
            } else if (!HiZPyramid.isReady()
                    || !net.vulkanmod.render.culling.FrameDepth.esDelFrame(Renderer.getCurrentFrame())) {
                effectiveFlags &= ~FLAG_OCCLUSION;
            }

            vkCmdFillBuffer(commandBuffer, countBuffer.getId(), countOffset, 4, 0);

            VkBufferMemoryBarrier.Buffer fillBarrier = VkBufferMemoryBarrier.calloc(1, stack);
            fillBarrier.sType$Default();
            fillBarrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            fillBarrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
            fillBarrier.buffer(countBuffer.getId());
            fillBarrier.offset(countOffset);
            fillBarrier.size(4);
            fillBarrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            fillBarrier.dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, fillBarrier, null);

            cullPipeline.bind(commandBuffer);
            cullPipeline.bindResources(commandBuffer,
                    new ComputePipeline.BufferResource(aabbBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(srcCommands.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(dstCommands.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.BufferResource(countBuffer.getId(), 0, VK_WHOLE_SIZE),
                    new ComputePipeline.SamplerResource(pyramidImage.getImageView(), pyramidImage.getSampler(),
                            VK_IMAGE_LAYOUT_GENERAL),
                    // [DELTA] (2026-10-31) El compactado NO pide cobertura (`pyramid.w = -1`), pero
                    // el descriptor set exige las SEIS bindings o el pipeline no se puede usar. (o_-)
                    new ComputePipeline.BufferResource(coverageBuffers[Renderer.getCurrentFrame()].getId(),
                            0, VK_WHOLE_SIZE));

            pushCullData(commandBuffer, stack, viewProj, drawCount, effectiveFlags,
                    (int) (srcOffset >> 2), (int) (aabbOffset / AABB_STRIDE_BYTES),
                    (int) (dstOffset >> 2), (int) (countOffset >> 2), coverageBase);

            cullPipeline.dispatch(commandBuffer, (drawCount + WORKGROUP_SIZE - 1) / WORKGROUP_SIZE, 1, 1);

            VkBufferMemoryBarrier.Buffer drawBarriers = VkBufferMemoryBarrier.calloc(2, stack);
            fillBufferBarrier(drawBarriers.get(0), dstCommands.getId(), dstOffset,
                    (long) drawCount * INDIRECT_COMMAND_BYTES);
            fillBufferBarrier(drawBarriers.get(1), countBuffer.getId(), countOffset, 4);
            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    0, null, drawBarriers, null);

            if (coverageBase >= 0) {
                hostReadBarrier(commandBuffer, stack,
                        coverageBuffers[Renderer.getCurrentFrame()].getId(),
                        (long) coverageBase * COVERAGE_STRIDE_BYTES,
                        (long) drawCount * COVERAGE_STRIDE_BYTES);
            }
            return true;
        } catch (Throwable t) {
            Initializer.LOGGER.error("[LodCulling] prepareCompact failed", t);
            return false;
        } finally {
            if (suspended) {
                renderer.getMainPass().rebindMainTarget();
            }
        }
    }

    private static void pushCullData(VkCommandBuffer commandBuffer, MemoryStack stack, Matrix4f viewProj,
                                     int drawCount, int flags, int cmdBaseUint, int aabbBaseRecord,
                                     int outCmdBaseUint, int countIndexUint, int coverageBase) {
        ByteBuffer push = stack.malloc(PUSH_SIZE);
        viewProj.get(0, push);
        push.putInt(64, drawCount);
        push.putInt(68, flags);
        push.putInt(72, HiZPyramid.getMipCount());
        push.putInt(76, cmdBaseUint);
        push.putInt(80, aabbBaseRecord);
        push.putInt(84, outCmdBaseUint);
        push.putInt(88, countIndexUint);
        push.putInt(92, 0);
        push.putFloat(96, HiZPyramid.getWidth());
        push.putFloat(100, HiZPyramid.getHeight());
        push.putFloat(104, DEPTH_BIAS);
        // [DELTA] (2026-10-31) `pyramid.w` era el unico campo sin usar y ahora lleva la BASE DE LA
        // COBERTURA (en celdas). Negativo = "no midas" (el camino compactado). (o_-)
        push.putFloat(108, coverageBase);
        cullPipeline.pushConstants(commandBuffer, push);
    }

    /** [DELTA] (2026-10-31) COMPUTE -> HOST: hace visible al CPU lo que escribio el compute. (o_-) */
    private static void hostReadBarrier(VkCommandBuffer commandBuffer, MemoryStack stack,
                                        long buffer, long offset, long size) {
        VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack);
        VkBufferMemoryBarrier b = barrier.get(0);
        b.sType$Default();
        b.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.buffer(buffer);
        b.offset(offset);
        b.size(size);
        b.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
        b.dstAccessMask(VK_ACCESS_HOST_READ_BIT);
        vkCmdPipelineBarrier(commandBuffer,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_HOST_BIT,
                0, null, barrier, null);
    }

    private static void indirectReadBarrier(VkCommandBuffer commandBuffer, MemoryStack stack,
                                            long buffer, long offset, long size) {
        VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack);
        fillBufferBarrier(barrier.get(0), buffer, offset, size);
        vkCmdPipelineBarrier(commandBuffer,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                0, null, barrier, null);
    }

    private static void fillBufferBarrier(VkBufferMemoryBarrier barrier, long buffer, long offset, long size) {
        barrier.sType$Default();
        barrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.buffer(buffer);
        barrier.offset(offset);
        barrier.size(size);
        barrier.srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT);
        barrier.dstAccessMask(VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
    }

    private static void prepareAabbFrame() {
        int framesNum = Renderer.getFramesNum();
        if (aabbBuffers == null || aabbBuffers.length != framesNum) {
            if (aabbBuffers != null) {
                for (StorageBuffer buffer : aabbBuffers) {
                    buffer.freeBuffer();
                }
            }
            aabbBuffers = new StorageBuffer[framesNum];
            for (int i = 0; i < framesNum; i++) {
                aabbBuffers[i] = new StorageBuffer(AABB_BUFFER_BYTES, MemoryTypes.HOST_MEM);
            }
            lastAabbFrame = -1;
        }

        int frame = Renderer.getCurrentFrame();
        if (frame != lastAabbFrame) {
            aabbBuffers[frame].reset();
            lastAabbFrame = frame;
        }
    }

    /**
     * [DELTA] (2026-10-31) EL ANILLO DE COBERTURA: uno por frame y el CURSOR a cero al empezar.
     *
     * <p>El cursor NO es un contador global: cada slot de frame tiene su hueco, y el CPU lo lee al
     * principio del frame cuando el fence de ESE slot ya se espero (ver `readCoverage`). (o_-)</p>
     */
    private static void prepareCoverageFrame() {
        int framesNum = Renderer.getFramesNum();

        if (coverageBuffers == null || coverageBuffers.length != framesNum) {
            if (coverageBuffers != null) {
                for (StorageBuffer buffer : coverageBuffers) {
                    buffer.freeBuffer();
                }
            }

            coverageBuffers = new StorageBuffer[framesNum];
            coverageViews = new java.nio.FloatBuffer[framesNum];
            coverageCounts = new int[framesNum];

            for (int i = 0; i < framesNum; i++) {
                coverageBuffers[i] = new StorageBuffer(COVERAGE_BUFFER_BYTES, MemoryTypes.HOST_MEM);
                // La vista se guarda UNA vez (L29: dos `asFloatBuffer` = dos buffers). (o_-)
                coverageViews[i] = coverageBuffers[i].view().asFloatBuffer();
                coverageCounts[i] = 0;
            }

            lastCoverageFrame = -1;
        }

        int frame = Renderer.getCurrentFrame();

        if (frame != lastCoverageFrame) {
            lastCoverageFrame = frame;
            coverageCursor = 0;
        }
    }

    private static boolean ensurePipeline() {
        if (cullPipeline != null) {
            return true;
        }
        if (pipelineFailed) {
            return false;
        }
        try {
            cullPipeline = new ComputePipeline("basic/lod_cull/lod_cull",
                    new int[]{
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                            // [DELTA] (2026-10-31) binding 5: la cobertura medida (dos floats/celda). (o_-)
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                    },
                    PUSH_SIZE);
            return true;
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[LodCulling] failed to create culling pipeline", t);
            return false;
        }
    }
}
