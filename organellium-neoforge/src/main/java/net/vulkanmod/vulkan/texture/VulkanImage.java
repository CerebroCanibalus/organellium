// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.texture;

import com.mojang.blaze3d.platform.NativeImage;
import net.vulkanmod.vulkan.Synchronization;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.StagingBuffer;
import net.vulkanmod.vulkan.queue.CommandPool;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;

import static net.vulkanmod.vulkan.texture.SamplerManager.*;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.VK10.*;

public class VulkanImage {
    public static int DefaultFormat = VK_FORMAT_R8G8B8A8_UNORM;

    private static final VkDevice DEVICE = Vulkan.getVkDevice();

    private long id;
    private long allocation;
    private long mainImageView;
    private long attachmentImageView = 0L;

    /**
     * [DELTA] S1 del atlas disperso (2026-12-15): si no es null, la imagen es de RESIDENCIA
     * DISPERSA (su memoria se ata por paginas, no es una allocation de VMA). (o_-)
     */
    private ImagenDispersa dispersa;

    private long[] levelImageViews;

    private long sampler;

    public final int format;
    public final int aspect;
    public final int mipLevels;
    public final int width;
    public final int height;
    public final int formatSize;
    private final int usage;

    private int currentLayout;

    public VulkanImage(long id, int format, int mipLevels, int width, int height, int formatSize, int usage, long imageView) {
        this.id = id;
        this.mainImageView = imageView;

        this.mipLevels = mipLevels;
        this.width = width;
        this.height = height;
        this.formatSize = formatSize;
        this.format = format;
        this.usage = usage;
        this.aspect = getAspect(this.format);

        this.sampler = SamplerManager.getTextureSampler((byte) this.mipLevels, (byte) 0);
    }

    private VulkanImage(Builder builder) {
        this.mipLevels = builder.mipLevels;
        this.width = builder.width;
        this.height = builder.height;
        this.formatSize = builder.formatSize;
        this.format = builder.format;
        this.usage = builder.usage;
        this.aspect = getAspect(this.format);
    }

    public static VulkanImage createTextureImage(Builder builder) {
        VulkanImage image = new VulkanImage(builder);

        // [DELTA] U1 R4: una imagen MSAA NO es sampleable - se quita SAMPLED del
        // usage (quien la crea decide el resto); samples pasa al createImage.
        // [DELTA v13] MSAA+seleccion: una imagen multi-sampled SI se puede leer con
        // sampler2DMS + texelFetch; el caller lo pide con setSampleableMsaa(true).
        int usage = (builder.samples > 1 && !builder.sampleableMsaa)
                ? builder.usage & ~VK_IMAGE_USAGE_SAMPLED_BIT
                : builder.usage;

        image.createImage(builder.mipLevels, builder.width, builder.height, builder.format, usage,
                builder.samples, builder.disperso);
        image.mainImageView = createImageView(image.id, builder.format, image.aspect, builder.mipLevels);

        image.sampler = SamplerManager.getTextureSampler(builder.mipLevels, builder.samplerFlags);

        if (builder.levelViews) {
            image.levelImageViews = new long[builder.mipLevels];

            for (int i = 0; i < builder.mipLevels; ++i) {
                image.levelImageViews[i] = createImageView(image.id, image.format, image.aspect, i, 1);
            }
        }

        return image;
    }

    public static VulkanImage createDepthImage(int format, int width, int height, int usage, boolean blur, boolean clamp) {
        VulkanImage image = VulkanImage.builder(width, height)
                .setFormat(format)
                .setUsage(usage)
                .setLinearFiltering(blur)
                .setClamp(clamp)
                .createVulkanImage();

        return image;
    }

    // [DELTA] U1 R4: sobrecarga MSAA (Gaussian AA) - la depth multi-sampled solo
    // lleva DEPTH_STENCIL_ATTACHMENT (no sampleable); quien la llama decide usage.
    public static VulkanImage createDepthImage(int format, int width, int height, int usage, int samples, boolean blur, boolean clamp) {
        VulkanImage image = VulkanImage.builder(width, height)
                .setFormat(format)
                .setUsage(usage)
                .setSamples(samples)
                // [DELTA v13] si el caller pide SAMPLED en una imagen multi-sampled, CONSERVARLO
                // (createTextureImage lo borra por defecto) => se puede leer con sampler2DMS.
                .setSampleableMsaa((usage & VK_IMAGE_USAGE_SAMPLED_BIT) != 0)
                .setLinearFiltering(blur)
                .setClamp(clamp)
                .createVulkanImage();

        return image;
    }

    public static VulkanImage createWhiteTexture() {
        try (MemoryStack stack = stackPush()) {
            int i = 0xFFFFFFFF;
            ByteBuffer buffer = stack.malloc(4);
            buffer.putInt(0, i);

            VulkanImage image = VulkanImage.builder(1, 1)
                    .setFormat(DefaultFormat)
                    .setUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .setLinearFiltering(false)
                    .setClamp(false)
                    .createVulkanImage();
            image.uploadSubTextureAsync(0, image.width, image.height, 0, 0, 0, 0, 0, buffer);
            return image;

        }
    }

    private void createImage(int mipLevels, int width, int height, int format, int usage, int samples,
                             boolean disperso) {

        // [DELTA] S1 (2026-12-15): la residencia dispersa pide su propio camino: la memoria no se
        // ata con VMA, se ata POR PAGINAS con vkQueueBindSparse (ver ImagenDispersa). Si el driver
        // no puede -o algo falla- se cae al camino de siempre (el atlas normal a plena calidad):
        // NUNCA se deja el campo a medias. (o_-)
        if (disperso && mipLevels == 1 && samples == 1) {
            ImagenDispersa d = null;
            try {
                d = ImagenDispersa.crear(width, height, format, usage);
            } catch (Throwable t) {
                net.vulkanmod.Initializer.LOGGER.warn(
                        "[atlas] la residencia dispersa fallo, se usa el atlas normal: {}", t.toString());
            }
            if (d != null) {
                this.dispersa = d;
                this.id = d.image();
                this.allocation = 0L;
                // `ImagenDispersa.crear` deja la imagen en GENERAL (escribe la pagina cero).
                this.currentLayout = VK_IMAGE_LAYOUT_GENERAL;
                return;                 // NO entra en MemoryManager: no es una allocation de VMA
            }
        }

        try (MemoryStack stack = stackPush()) {

            LongBuffer pTextureImage = stack.mallocLong(1);
            PointerBuffer pAllocation = stack.pointers(0L);

            // [DELTA] U1 R4: samples real (1 en el camino vanilla).
            MemoryManager.createImage(width, height, mipLevels,
                    format, VK_IMAGE_TILING_OPTIMAL,
                    usage,
                    VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                    samples,
                    pTextureImage,
                    pAllocation);

            id = pTextureImage.get(0);
            allocation = pAllocation.get(0);

            MemoryManager.addImage(this);
        }
    }

    public static int getAspect(int format) {
        return switch (format) {
            case VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D32_SFLOAT_S8_UINT ->
                    VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT;

            case VK_FORMAT_X8_D24_UNORM_PACK32, VK_FORMAT_D32_SFLOAT,
                 VK_FORMAT_D16_UNORM -> VK_IMAGE_ASPECT_DEPTH_BIT;

            default -> VK_IMAGE_ASPECT_COLOR_BIT;
        };
    }

    public static boolean isDepthFormat(int format) {
        return switch (format) {
            case VK_FORMAT_X8_D24_UNORM_PACK32, VK_FORMAT_D24_UNORM_S8_UINT,
                 VK_FORMAT_D32_SFLOAT, VK_FORMAT_D32_SFLOAT_S8_UINT,
                 VK_FORMAT_D16_UNORM -> true;
            default -> false;
        };
    }

    public static long createImageView(long image, int format, int aspectFlags, int mipLevels) {
        return createImageView(image, format, aspectFlags, 0, mipLevels);
    }

    public static long createImageView(long image, int format, int aspectFlags, int baseMipLevel, int mipLevels) {

        try (MemoryStack stack = stackPush()) {

            VkImageViewCreateInfo viewInfo = VkImageViewCreateInfo.calloc(stack);
            viewInfo.sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO);
            viewInfo.image(image);
            viewInfo.viewType(VK_IMAGE_VIEW_TYPE_2D);
            viewInfo.format(format);
            viewInfo.subresourceRange().aspectMask(aspectFlags);
            viewInfo.subresourceRange().baseMipLevel(baseMipLevel);
            viewInfo.subresourceRange().levelCount(mipLevels);
            viewInfo.subresourceRange().baseArrayLayer(0);
            viewInfo.subresourceRange().layerCount(1);

            LongBuffer pImageView = stack.mallocLong(1);

            if (vkCreateImageView(DEVICE, viewInfo, null, pImageView) != VK_SUCCESS) {
                throw new RuntimeException("Failed to create texture image view");
            }

            return pImageView.get(0);
        }
    }

    public void uploadSubTextureAsync(int mipLevel, int width, int height, int xOffset, int yOffset, int unpackSkipRows, int unpackSkipPixels, int unpackRowLength, ByteBuffer buffer) {
        long imageSize = buffer.limit();

        if (net.vulkanmod.compat.observer.CompatProfiler.ENABLED) {
            net.vulkanmod.compat.observer.CompatProfiler.textureUploadBytes += imageSize;
        }

        CommandPool.CommandBuffer commandBuffer = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (MemoryStack stack = stackPush()) {
            transferDstLayout(stack, commandBuffer.getHandle());
        }

        StagingBuffer stagingBuffer = Vulkan.getStagingBuffer();
        stagingBuffer.align(this.formatSize);

        stagingBuffer.copyBuffer((int) imageSize, buffer);

        ImageUtil.copyBufferToImageCmd(commandBuffer.getHandle(), stagingBuffer.getId(), id, mipLevel, width, height, xOffset, yOffset,
                (int) (stagingBuffer.getOffset() + (unpackRowLength * unpackSkipRows + unpackSkipPixels) * this.formatSize), unpackRowLength, height);

        long fence = DeviceManager.getGraphicsQueue().endIfNeeded(commandBuffer);
        if (fence != VK_NULL_HANDLE)

            Synchronization.INSTANCE.addCommandBuffer(commandBuffer);
    }

    private void transferDstLayout(MemoryStack stack, VkCommandBuffer commandBuffer) {
        transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
    }

    public void readOnlyLayout() {
        if (this.currentLayout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            return;

        CommandPool.CommandBuffer commandBuffer = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            readOnlyLayout(stack, commandBuffer.getHandle());
        }
        DeviceManager.getGraphicsQueue().submitCommands(commandBuffer);
        Synchronization.INSTANCE.addCommandBuffer(commandBuffer);
    }

    public void readOnlyLayout(MemoryStack stack, VkCommandBuffer commandBuffer) {
        transitionImageLayout(stack, commandBuffer, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
    }

    public void updateTextureSampler(boolean blur, boolean clamp, boolean mipmaps) {
        byte flags = blur ? LINEAR_FILTERING_BIT : 0;
        flags |= clamp ? CLAMP_BIT : 0;
        flags |= (byte) (mipmaps ? USE_MIPMAPS_BIT | MIPMAP_LINEAR_FILTERING_BIT : 0);

        this.updateTextureSampler(flags);
    }

    public void updateTextureSampler(byte flags) {
        updateTextureSampler(this.mipLevels - 1, flags);
    }

    public void updateTextureSampler(int maxLod, byte flags) {
        this.sampler = SamplerManager.getTextureSampler((byte) maxLod, flags);
    }

    public void transitionImageLayout(MemoryStack stack, VkCommandBuffer commandBuffer, int newLayout) {
        transitionImageLayout(stack, commandBuffer, this, newLayout);
    }

    public static void transitionImageLayout(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image, int newLayout) {
        if (image.currentLayout == newLayout) {

            return;
        }

        int sourceStage, srcAccessMask, destinationStage, dstAccessMask = 0;

        switch (image.currentLayout) {
            case VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR -> {
                srcAccessMask = 0;
                sourceStage = VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
            }
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> {
                srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                sourceStage = VK_PIPELINE_STAGE_TRANSFER_BIT;
            }
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> {
                srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
                sourceStage = VK_PIPELINE_STAGE_TRANSFER_BIT;
            }
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> {
                srcAccessMask = VK_ACCESS_SHADER_READ_BIT;
                sourceStage = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            }
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> {
                srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
                sourceStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            }
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> {
                srcAccessMask = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
                sourceStage = VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
            }
            // [DELTA v13] MSAA+seleccion: la depth multi-sampled se SAMPLEA con sampler2DMS,
            // asi que pasa por DEPTH_STENCIL_READ_ONLY_OPTIMAL (valor clasico 4, que el switch
            // no contemplaba -> "Unexpected value:4" al transicionarla).
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL -> {
                srcAccessMask = VK_ACCESS_SHADER_READ_BIT;
                sourceStage = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            }
            default -> throw new RuntimeException("Unexpected value:" + image.currentLayout);
        }

        switch (newLayout) {
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> {
                dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
                destinationStage = VK_PIPELINE_STAGE_TRANSFER_BIT;
            }
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> {
                dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
                destinationStage = VK_PIPELINE_STAGE_TRANSFER_BIT;
            }
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> {
                dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
                destinationStage = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            }
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> {
                dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT;
                destinationStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            }
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL -> {
                dstAccessMask = VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
                destinationStage = VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT;
            }
            // [DELTA v13] destino: leer la depth multi-sampled con sampler2DMS (fragment shader).
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL -> {
                dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
                destinationStage = VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            }
            case VK_IMAGE_LAYOUT_PRESENT_SRC_KHR -> {
                destinationStage = VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT;
            }
            default -> throw new RuntimeException("Unexpected value:" + newLayout);
        }

        transitionLayout(stack, commandBuffer, image, image.currentLayout, newLayout,
                sourceStage, srcAccessMask, destinationStage, dstAccessMask);
    }

    public static void transitionLayout(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image, int oldLayout, int newLayout,
                                        int sourceStage, int srcAccessMask, int destinationStage, int dstAccessMask) {
        transitionLayout(stack, commandBuffer, image, 0, oldLayout, newLayout,
                sourceStage, srcAccessMask, destinationStage, dstAccessMask);
    }

    public static void transitionLayout(MemoryStack stack, VkCommandBuffer commandBuffer, VulkanImage image, int baseLevel, int oldLayout, int newLayout,
                                        int sourceStage, int srcAccessMask, int destinationStage, int dstAccessMask) {

        // [DELTA v10] Diagnostico + guard: un barrier sobre una imagen LIBERADA (id==0) es un
        // handle invalido => vkCmdPipelineBarrier revienta el driver (medido en el gametest
        // Vulkan: path de screenshot, rebindMainTarget -> beginDynamicRendering). Se registra
        // el llamador (stack) y se OMITE el barrier para que el test siga y deje la evidencia.
        if (image.getId() == 0L) {
            net.vulkanmod.Initializer.LOGGER.warn("[transitionLayout] imagen LIBERADA (id=0, fmt={}, {}x{}) - barrier OMITIDO",
                    image.format, image.width, image.height, new Throwable("caller"));
            return;
        }

        // [DELTA v10] Traza de la transicion (caza el crash #2 del gametest Vulkan:
        // vkCmdPipelineBarrier revienta con imagen de id VALIDO). El ultimo log antes del
        // crash = los parametros culpables. -Dorganellium.debug.transitionTrace=true.
        if (Boolean.getBoolean("organellium.debug.transitionTrace")) {
            net.vulkanmod.Initializer.LOGGER.info("[transitionTrace] img={} fmt={} {}x{} aspect={} {}->{} stages {}/{} cmd={}",
                    Long.toHexString(image.getId()), image.format, image.width, image.height, image.aspect,
                    oldLayout, newLayout, sourceStage, destinationStage, commandBuffer);
        }

        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack);
        barrier.sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
        barrier.oldLayout(image.currentLayout);
        barrier.newLayout(newLayout);
        barrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.image(image.getId());

        barrier.subresourceRange().baseMipLevel(baseLevel);
        barrier.subresourceRange().levelCount(VK_REMAINING_MIP_LEVELS);
        barrier.subresourceRange().baseArrayLayer(0);
        barrier.subresourceRange().layerCount(VK_REMAINING_ARRAY_LAYERS);

        barrier.subresourceRange().aspectMask(image.aspect);

        barrier.srcAccessMask(srcAccessMask);
        barrier.dstAccessMask(dstAccessMask);

        vkCmdPipelineBarrier(commandBuffer,
                sourceStage, destinationStage,
                0,
                null,
                null,
                barrier);

        image.currentLayout = newLayout;
    }

    public static boolean hasStencilComponent(int format) {
        return format == VK_FORMAT_D32_SFLOAT_S8_UINT || format == VK_FORMAT_D24_UNORM_S8_UINT;
    }

    public void free() {
        // [DELTA] S1 atlas disperso: una imagen dispersa no tiene allocation de VMA (allocation=0)
        // pero SI tiene que destruirse: sin el `dispersa == null` se quedaria viva para siempre. (o_-)
        if (this.allocation == 0L && this.dispersa == null) {
            return;
        }

        MemoryManager.getInstance().addToFreeable(this);
    }

    public void doFree() {
        if (this.id == 0L)
            return;

        if (this.mainImageView != 0L) {
            vkDestroyImageView(Vulkan.getVkDevice(), this.mainImageView, null);
            this.mainImageView = 0L;
        }

        if (this.attachmentImageView != 0L) {
            vkDestroyImageView(Vulkan.getVkDevice(), this.attachmentImageView, null);
            this.attachmentImageView = 0L;
        }

        if (this.levelImageViews != null) {
            Arrays.stream(this.levelImageViews).forEach(
                    imageView -> vkDestroyImageView(Vulkan.getVkDevice(), imageView, null));
            this.levelImageViews = null;
        }

        // [DELTA] S1 atlas disperso: imagen + paginas, fuera (espera a la GPU dentro).
        if (this.dispersa != null) {
            this.dispersa.cerrar();
            this.dispersa = null;
            this.id = 0L;
            return;
        }

        if (this.allocation != 0L) {
            MemoryManager.freeImage(this.id, this.allocation);
        }

        this.id = 0L;
        this.allocation = 0L;
    }

    public int getCurrentLayout() {
        return currentLayout;
    }

    public void setCurrentLayout(int currentLayout) {
        this.currentLayout = currentLayout;
    }

    public long getId() {
        return id;
    }

    public long getAllocation() {
        return allocation;
    }

    public long getImageView() {
        return mainImageView;
    }

    /** [DELTA] S1: la residencia dispersa de esta imagen (null si es una imagen normal). (o_-) */
    public ImagenDispersa dispersa() {
        return dispersa;
    }

    public long getAttachmentView() {
        if (this.mipLevels <= 1)
            return this.mainImageView;
        if (this.levelImageViews != null && this.levelImageViews.length > 0)
            return this.levelImageViews[0];
        if (this.attachmentImageView == 0L)
            this.attachmentImageView = createImageView(this.id, this.format, this.aspect, 0, 1);
        return this.attachmentImageView;
    }

    public long getLevelImageView(int i) {
        return levelImageViews[i];
    }

    public long[] getLevelImageViews() {
        return levelImageViews;
    }

    public long getSampler() {
        return sampler;
    }

    // depth-only view for sampling depth-stencil attachments (main view carries stencil, not samplable)
    private long depthSampleView = VK_NULL_HANDLE;
    public long getDepthSampleView() {
        if (this.depthSampleView == VK_NULL_HANDLE) {
            this.depthSampleView = createImageView(this.id, this.format, VK_IMAGE_ASPECT_DEPTH_BIT, this.mipLevels);
        }
        return this.depthSampleView;
    }

    public static Builder builder(int width, int height) {
        return new Builder(width, height);
    }

    public static class Builder {
        final int width;
        final int height;

        int format = VulkanImage.DefaultFormat;
        int formatSize;
        byte mipLevels = 1;
        int usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
        // [DELTA] U1 R4: sample count MSAA (1 = camino vanilla).
        int samples = 1;
        // [DELTA v13] MSAA+seleccion: conservar SAMPLED en imagenes multi-sampled (se
        // leen con sampler2DMS + texelFetch en el resolve por SELECCION).
        boolean sampleableMsaa = false;

        byte samplerFlags = 0;

        boolean levelViews = false;

        // [DELTA] S1 atlas disperso: la imagen se crea con residencia dispersa (si el device puede).
        boolean disperso = false;

        public Builder(int width, int height) {
            this.width = width;
            this.height = height;
        }

        /** [DELTA] S1: la imagen del atlas con residencia dispersa (la memoria se ata por paginas). */
        public Builder setDisperso(boolean b) {
            this.disperso = b;
            return this;
        }

        public Builder setFormat(int format) {
            this.format = format;
            return this;
        }

        public Builder setFormat(NativeImage.InternalGlFormat format) {
            this.format = convertFormat(format);
            return this;
        }

        public Builder setMipLevels(int n) {
            this.mipLevels = (byte) n;

            if (n > 1)
                this.samplerFlags |= USE_MIPMAPS_BIT | MIPMAP_LINEAR_FILTERING_BIT;

            return this;
        }

        public Builder setUsage(int usage) {
            this.usage = usage;
            return this;
        }

        // [DELTA] U1 R4: MSAA - samples>1 => imagen multi-sampled (y sin SAMPLED).
        public Builder setSamples(int samples) {
            this.samples = samples;
            return this;
        }

        // [DELTA v13] MSAA+seleccion: permite leer las muestras individuales (sampler2DMS).
        public Builder setSampleableMsaa(boolean b) {
            this.sampleableMsaa = b;
            return this;
        }

        public Builder addUsage(int usage) {
            this.usage |= usage;
            return this;
        }

        public Builder setLinearFiltering(boolean b) {
            this.samplerFlags |= b ? LINEAR_FILTERING_BIT : 0;
            return this;
        }

        public Builder setClamp(boolean b) {
            this.samplerFlags |= b ? CLAMP_BIT : 0;
            return this;
        }

        public Builder setSamplerReductionModeMin() {
            this.samplerFlags = REDUCTION_MIN_BIT | LINEAR_FILTERING_BIT;
            return this;
        }

        public Builder setLevelViews(boolean b) {
            this.levelViews = b;
            return this;
        }

        public VulkanImage createVulkanImage() {
            this.formatSize = formatSize(this.format);

            return VulkanImage.createTextureImage(this);
        }

        private static int convertFormat(NativeImage.InternalGlFormat format) {
            return switch (format) {
                case RGBA -> VK_FORMAT_R8G8B8A8_UNORM;
                case RED -> VK_FORMAT_R8_UNORM;
                default -> throw new IllegalArgumentException(String.format("Unxepcted format: %s", format));
            };
        }

        private static int formatSize(int format) {
            return switch (format) {
                case VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_SRGB,
                     VK_FORMAT_D32_SFLOAT, VK_FORMAT_D24_UNORM_S8_UINT,
                     VK_FORMAT_R8G8B8A8_UINT, VK_FORMAT_R8G8B8A8_SINT -> 4;
                // [DELTA] (2026-11-15) R32_UINT: la tabla de paginas de LUMINA DISPERSA (2 MB).
                // POR QUE HACIA FALTA: este `switch` tiene `default -> 0`, y `uploadSubTextureAsync`
                // hace `stagingBuffer.align(formatSize)` + `copyBuffer(bytes)`. Con 0 el staging no
                // reserva y la copia pisa lo que haya detras: NO es un error de Vulkan, es memoria
                // ajena corrompida. Un formato nuevo en este `switch` es obligatorio, no opcional.
                case VK_FORMAT_R32_UINT -> 4;
                case VK_FORMAT_R8_UNORM -> 1;
                // [DELTA] MEMORIA (2026-12-10): R8_UINT es el albedo de LUMINA en su modo barato
                // (la MARCA del tinte, 1 B por muestra en vez de 4). Sin esta linea el builder
                // calcula 0 bytes y la imagen sale invalida (la misma landmine que R32_UINT).
                case VK_FORMAT_R8_UINT -> 1;
                // [DELTA] CULLING 2.0 F0 (2026-12-20): BGRA8 de la swapchain y RGBA16F del camino
                // offscreen/HDR (Grano/DepthEdgeAA) no estaban: formatSize=0 hacia que el screenshot
                // pidiera un staging buffer de 0 bytes y reventara (VK_ERROR_INITIALIZATION_FAILED). (x_x)
                case VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_B8G8R8A8_SRGB,
                     VK_FORMAT_R8G8B8A8_SNORM, VK_FORMAT_B8G8R8A8_SNORM,
                     VK_FORMAT_R32_SFLOAT, VK_FORMAT_R32_SINT,
                     VK_FORMAT_R16G16_SFLOAT, VK_FORMAT_R16G16_UINT, VK_FORMAT_R16G16_UNORM,
                     VK_FORMAT_A2B10G10R10_UNORM_PACK32, VK_FORMAT_A2R10G10B10_UNORM_PACK32,
                     VK_FORMAT_B10G11R11_UFLOAT_PACK32 -> 4;
                case VK_FORMAT_R16_SFLOAT, VK_FORMAT_R16_UNORM, VK_FORMAT_R16_UINT,
                     VK_FORMAT_R16_SNORM, VK_FORMAT_R8G8_UNORM, VK_FORMAT_R8G8_SNORM,
                     VK_FORMAT_R8G8_UINT, VK_FORMAT_R8G8_SRGB, VK_FORMAT_D16_UNORM -> 2;
                case VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R16G16B16A16_UNORM,
                     VK_FORMAT_R16G16B16A16_SNORM, VK_FORMAT_R16G16B16A16_UINT,
                     VK_FORMAT_R16G16B16A16_SINT, VK_FORMAT_R32G32_SFLOAT,
                     VK_FORMAT_R32G32_UINT, VK_FORMAT_R32G32_SINT,
                     VK_FORMAT_D32_SFLOAT_S8_UINT -> 8;
                case VK_FORMAT_R32G32B32A32_SFLOAT, VK_FORMAT_R32G32B32A32_UINT,
                     VK_FORMAT_R32G32B32A32_SINT -> 16;

                default -> 0;
            };
        }
    }
}
