package net.vulkanmod.render.chunk.buffer;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Synchronization;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.Buffer;
import net.vulkanmod.vulkan.memory.StagingBuffer;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.queue.Queue;
import net.vulkanmod.vulkan.queue.TransferQueue;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;

import java.nio.ByteBuffer;

import team.visceral.organellium.render.bridge.cauce.vk.CauceFrameSync;
import team.visceral.organellium.render.bridge.cauce.vk.CauceVkConfig;
import team.visceral.organellium.render.bridge.cauce.vk.VkUploadCarousel;

import static org.lwjgl.vulkan.VK10.*;

public class UploadManager {
    public static UploadManager INSTANCE;

    public static void createInstance() {
        INSTANCE = new UploadManager();
    }

    Queue queue = DeviceManager.getTransferQueue();
    CommandPool.CommandBuffer commandBuffer;

    LongOpenHashSet dstBuffers = new LongOpenHashSet();

    // [DELTA] (2026-10-28) Cauce-V C2: carril de subida (memcpy fuera del hilo de render).
    // null = camino de siempre. (^_^)
    private final VkUploadCarousel uploadCarousel;

    private UploadManager() {
        this.uploadCarousel = VkUploadCarousel.enabled()
                ? new VkUploadCarousel(CauceVkConfig.UPLOAD_WORKERS, Renderer.getFramesNum(),
                        Math.max(1, CauceVkConfig.UPLOAD_ARENA_MB) * 1024 * 1024)
                : null;
    }

    /** true si las subidas se preparan en el carril (y por tanto el que entrega cede el ByteBuffer). */
    public boolean deferring() {
        return this.uploadCarousel != null;
    }

    public void submitUploads() {
        if (this.uploadCarousel != null) {
            // Union del carril + grabado de las copias ya staged en ESTE command buffer. (^_^)
            this.uploadCarousel.drain((long) (CauceVkConfig.UPLOAD_JOIN_MS * 1_000_000.0d));
            this.uploadCarousel.record(this::recordStagedCopy);
        }

        if (this.commandBuffer == null)
            return;

        // [DELTA] (2026-10-28) Cauce-V C0: registro por frame + semaforo transfer->graphics.
        // Sin bandera: submitCommands(cb, 0) y afterTransferSubmit delegan en Synchronization. (^_^)
        long semaphore = CauceFrameSync.acquireSemaphore();
        this.queue.submitCommands(this.commandBuffer, semaphore);
        CauceFrameSync.afterTransferSubmit(this.commandBuffer, semaphore);

        this.commandBuffer = null;
        this.dstBuffers.clear();
    }

    /** Recicla las arenas del carril para el frame que C0 acaba de declarar libre. */
    public void resetUploadFrame(int frame) {
        if (this.uploadCarousel != null) {
            this.uploadCarousel.resetFrame(frame);
        }
    }

    public void shutdownUploadLanes() {
        if (this.uploadCarousel != null) {
            this.uploadCarousel.shutdown();
        }
    }

    /** Entrega una subida al carril. Toma posesion de {@code src}. */
    public void deferUpload(long dstBufferId, long dstOffset, int size, ByteBuffer src) {
        this.uploadCarousel.submit(dstBufferId, dstOffset, size, src, true);
    }

    private void recordStagedCopy(long stagingBufferId, long stagingOffset, long dstBufferId, long dstOffset, int size) {
        beginCommands();
        recordCopy(this.commandBuffer.getHandle(), stagingBufferId, stagingOffset, dstBufferId, dstOffset, size);
    }

    public void recordUpload(Buffer buffer, long dstOffset, long bufferSize, ByteBuffer src) {
        beginCommands();

        VkCommandBuffer commandBuffer = this.commandBuffer.getHandle();

        StagingBuffer stagingBuffer = Vulkan.getStagingBuffer();
        stagingBuffer.copyBuffer((int) bufferSize, src);

        recordCopy(commandBuffer, stagingBuffer.getId(), stagingBuffer.getOffset(), buffer.getId(), dstOffset, bufferSize);
    }

    /**
     * [DELTA] (2026-10-28) Cauce-V C2: barrera entre escrituras de transferencia al mismo buffer
     * destino + {@code vkCmdCopyBuffer}. Es exactamente la logica que estaba dentro de
     * {@code recordUpload}, extraida para que la use tambien el carril. (o_o)
     */
    private void recordCopy(VkCommandBuffer commandBuffer, long srcBufferId, long srcOffset,
                            long dstBufferId, long dstOffset, long bufferSize) {
        if (!this.dstBuffers.add(dstBufferId)) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
                barrier.sType$Default();
                barrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                barrier.dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);

                vkCmdPipelineBarrier(commandBuffer,
                        VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                        0,
                        barrier,
                        null,
                        null);
            }

            this.dstBuffers.clear();
        }

        TransferQueue.uploadBufferCmd(commandBuffer, srcBufferId, srcOffset, dstBufferId, dstOffset, bufferSize);
    }

    public void copyBuffer(Buffer src, Buffer dst) {
        copyBuffer(src, 0, dst, 0, src.getBufferSize());
    }

    public void copyBuffer(Buffer src, int srcOffset, Buffer dst, int dstOffset, int size) {
        beginCommands();

        VkCommandBuffer commandBuffer = this.commandBuffer.getHandle();

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
            barrier.sType$Default();

            VkBufferMemoryBarrier.Buffer bufferMemoryBarriers = VkBufferMemoryBarrier.calloc(1, stack);
            VkBufferMemoryBarrier bufferMemoryBarrier = bufferMemoryBarriers.get(0);
            bufferMemoryBarrier.sType$Default();
            bufferMemoryBarrier.buffer(src.getId());
            bufferMemoryBarrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            bufferMemoryBarrier.dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
            bufferMemoryBarrier.size(VK_WHOLE_SIZE);

            vkCmdPipelineBarrier(commandBuffer,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0,
                    barrier,
                    bufferMemoryBarriers,
                    null);
        }

        this.dstBuffers.add(dst.getId());

        TransferQueue.uploadBufferCmd(commandBuffer, src.getId(), srcOffset, dst.getId(), dstOffset, size);
    }

    public void syncUploads() {
        submitUploads();

        // [DELTA] (2026-10-28) Cauce-V C0: con el marco por frame hay que drenar todos los frames
        // (el pool legacy ya no es el dueno de estas fences). Sin bandera: lo de siempre. (^_^)
        if (CauceFrameSync.enabled()) {
            CauceFrameSync.get().waitAllFrames();
        } else {
            Synchronization.INSTANCE.waitFences();
        }
    }

    private void beginCommands() {
        if (this.commandBuffer == null)
            this.commandBuffer = queue.beginCommands();
    }

}
